#!/usr/bin/env python3
"""Four-path real codec acceptance for safe synthetic fixtures. No network/service startup."""
import argparse
import hashlib
import json
import math
import shutil
from pathlib import Path
import subprocess
from threading import Thread
import time

from fixture import FPS, FRAME_BYTES, FRAMES, HEIGHT, WIDTH, ROWS, LocalTrack, detect, render

FFMPEG = shutil.which('ffmpeg')
FFPROBE = shutil.which('ffprobe')
ENCODE = ['-map','0:v','-c:v','libx264','-threads','1','-preset','ultrafast','-tune','zerolatency',
          '-pix_fmt','yuv420p','-g',str(FPS),'-bf','0']
RAW_INPUT = ['-f','rawvideo','-pixel_format','rgb24','-video_size',f'{WIDTH}x{HEIGHT}',
             '-framerate',str(FPS),'-i','pipe:0']
DECODE = ['-map','0:v','-threads','1','-pix_fmt','rgb24','-f','rawvideo','pipe:1']
EXPECTED = set(range(14,34)) | set(range(36,41))
SEEK_FRAME = 23


def sha(data):
    return hashlib.sha256(data).hexdigest()


def clock_ns():
    return time.monotonic_ns()


def records(stream, detector):
    track = LocalTrack()
    frames = []
    while data := stream.read(FRAME_BYTES):
        if len(data) != FRAME_BYTES:
            raise AssertionError('partial decode frame')
        arrived = clock_ns()
        box = detect(data,detector)
        found = clock_ns()
        frame_index = len(frames)
        frames.append({
            'frameIndex':frame_index, 'arrivalMonoNs':arrived, 'observationMonoNs':found,
            'sha256':sha(data),'box':box,'localTrack':track.observe(box),
        })
    return frames


def run(cmd, **kw):
    return subprocess.run(cmd, check=True, timeout=30, **kw)


def offline(out, detector):
    clip = out/'archive.mp4'
    raw = b''.join(render(detector,index) for index in range(FRAMES))
    result = run([FFMPEG,'-hide_banner','-loglevel','error','-y',*RAW_INPUT,*ENCODE,'-movflags','+faststart',str(clip)],
                 input=raw, capture_output=True)
    assert not result.stdout
    with (out/'decoder.log').open('wb') as log:
        with subprocess.Popen([FFMPEG,'-hide_banner','-loglevel','error','-i',str(clip),*DECODE],
                              stdout=subprocess.PIPE,stderr=log) as process:
            observations = records(process.stdout,detector)
            if process.wait(timeout=15):
                raise RuntimeError('offline decoder failed')
    return clip, observations, None


def online(out, detector):
    clip = out/'archive.mp4'
    timestamps, producer_failure = [], []
    tee = f'[f=mpegts]pipe:1|[f=mp4:movflags=+faststart]{clip}'
    # One real encode fans out to the live transport stream and the recording. Detector does not read the MP4.
    with (out/'encoder.log').open('wb') as encoder_log, (out/'decoder.log').open('wb') as decoder_log:
        with subprocess.Popen([FFMPEG,'-hide_banner','-loglevel','error','-y',*RAW_INPUT,*ENCODE,'-f','tee',tee],
                              stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=encoder_log) as encode:
            with subprocess.Popen([FFMPEG,'-hide_banner','-loglevel','error','-probesize','32768','-analyzeduration','100000',
                                   '-flags','low_delay','-i','pipe:0',*DECODE],
                                  stdin=encode.stdout,stdout=subprocess.PIPE,stderr=decoder_log) as decode:
                encode.stdout.close()
                def produce():
                    try:
                        start=clock_ns()
                        for index in range(FRAMES):
                            remaining=start+index*(1_000_000_000//FPS)-clock_ns()
                            if remaining>0:
                                time.sleep(remaining/1e9)
                            data=render(detector,index)
                            timestamps.append(clock_ns())
                            encode.stdin.write(data)
                        encode.stdin.flush()
                    except Exception as exc:
                        producer_failure.append(exc)
                    finally:
                        encode.stdin.close()
                writer=Thread(target=produce,daemon=True)
                writer.start()
                observations=records(decode.stdout,detector)
                writer.join(10)
                if writer.is_alive() or producer_failure or decode.wait(timeout=10) or encode.wait(timeout=10):
                    raise RuntimeError(f'live transport failed; see logs: {len(producer_failure)} producer errors')
    return clip,observations,timestamps


def verify(out, detector, mode, clip, observations, timestamps):
    if len(observations)!=FRAMES:
        raise AssertionError(f'{mode}/{detector}: decoded {len(observations)} of {FRAMES}')
    positives={f['frameIndex'] for f in observations if f['box'] is not None}
    if positives!=EXPECTED:
        raise AssertionError(f'{mode}/{detector}: false positives={sorted(positives-EXPECTED)} misses={sorted(EXPECTED-positives)}')
    first,last,again = [observations[i] for i in (14,33,36)]
    if first['localTrack']!=last['localTrack'] or last['box'][0]-first['box'][0]<60 or first['localTrack']==again['localTrack']:
        raise AssertionError('anonymous local tracking continuity/reset failure')
    media_info=json.loads(run([FFPROBE,'-v','error','-show_entries',
                               'stream=codec_name,width,height,avg_frame_rate,duration,start_time',
                               '-of','json',str(clip)],capture_output=True).stdout)['streams'][0]
    if (media_info['codec_name'] != 'h264' or media_info['avg_frame_rate'] != f'{FPS}/1'
        or float(media_info['start_time']) != 0.0 or abs(float(media_info['duration'])-FRAMES/FPS) > .001):
        raise AssertionError('unexpected presentation timeline')
    offset_ms=SEEK_FRAME*1000//FPS
    target=observations[SEEK_FRAME]
    data=run([FFMPEG,'-hide_banner','-loglevel','error','-ss',str(offset_ms/1000),'-i',str(clip),
              '-frames:v','1',*DECODE],capture_output=True).stdout
    if len(data)!=FRAME_BYTES or sha(data)!=target['sha256']:
        raise AssertionError('archive seek did not return the exact decoded detection frame')
    neg=run([FFMPEG,'-hide_banner','-loglevel','error','-ss','0.9','-i',str(clip),
             '-frames:v','1',*DECODE],capture_output=True).stdout
    if len(neg)!=FRAME_BYTES or detect(neg,detector) is not None:
        raise AssertionError('archive seek did not return a negative decoy frame')
    screenshot=out/'hit.png'
    run([FFMPEG,'-hide_banner','-loglevel','error','-y','-ss',str(offset_ms/1000),'-i',str(clip),
         '-frames:v','1','-threads','1',str(screenshot)],capture_output=True)
    result={
        'input':mode, 'detector':detector, 'decodedFrames':len(observations),
        'positiveFrames':len(positives),'negativeFrames':len(observations)-len(positives),
        'falsePositives':0,'misses':0,'localBoxStart':first['box'],'localBoxEnd':last['box'],
        'localTrackReacquisition':again['localTrack'],'mediaInfo':media_info,
        'evidence':{
            'contract':'voglander.synthetic-evidence.v1','origin':'PROGRAM_GENERATED_NON_IDENTITY',
            'fixtureId':'safe.synthetic/1.0.0','archiveSha256':sha(clip.read_bytes()), 'timebase':'presentation-start',
            'frameIndex':SEEK_FRAME,'frameOffsetMs':offset_ms,'decodedRgbSha256':target['sha256'],
            'snapshotSha256':sha(screenshot.read_bytes()),'localTrack':target['localTrack'], 'pixelBounds':target['box'],
        },
    }
    if timestamps is not None:
        elapsed=(timestamps[-1]-timestamps[0])/1e9
        if len(timestamps)!=FRAMES or elapsed<(FRAMES-1)/FPS-0.15:
            raise AssertionError('the input did not run at real-time pace')
        if observations[SEEK_FRAME]['observationMonoNs']>=timestamps[-1]:
            raise AssertionError('detector only observed hit after the entire live input ended')
        delays=sorted((obs['observationMonoNs']-ts)/1e6 for obs,ts in zip(observations,timestamps))
        if delays[0]<0:
            raise AssertionError('frame timing misalignment')
        result['onlineTiming']={
            'captureSpanMs':round(elapsed*1000,2),
            'captureToDetectionHitMs':round((target['observationMonoNs']-timestamps[SEEK_FRAME])/1e6,2),
            'captureToClassifyAllFramesP95Ms':round(delays[math.ceil(.95*len(delays))-1],2),
            'hitClassifiedBeforeLastInputFrame':True,
        }
    return result


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--out',required=True,type=Path)
    args=parser.parse_args()
    if not FFMPEG or not FFPROBE:
        parser.error('FFmpeg and ffprobe are required on PATH')
    dest=args.out.resolve()
    # The generated workspace is intended for safe portable paths. In particular never pass a tee filter
    # expression or protocol target from user input to FFmpeg.
    if not dest.is_absolute() or any(c not in 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_./-' for c in str(dest)):
        parser.error('output directory must be a local path with simple slug components')
    dest.mkdir(parents=True,exist_ok=False)
    report={'format':'synthetic-input-and-replay-smoke-v1','scope':'geometry fixture only, no general model or sandbox',
            'ffmpeg':run([FFMPEG,'-version'],capture_output=True,text=True).stdout.splitlines()[0],'matrix':[]}
    for detector in ROWS:
        for mode, process in (('online-paced-mpegts',online),('offline-mp4',offline)):
            out=dest/(detector+'_'+mode)
            out.mkdir()
            item=verify(out,detector,mode,*process(out,detector))
            report['matrix'].append(item)
            (out/'evidence.json').write_text(json.dumps(item,indent=2)+'\n',encoding='utf-8')
            print(f'{mode} {detector}: {item["positiveFrames"]} positives, {item["negativeFrames"]} negatives, exact archive seek')
    (dest/'acceptance.json').write_text(json.dumps(report,indent=2)+'\n',encoding='utf-8')
    print('4/4 geometry fixture/input/replay rows PASS; production detector/container/runtime is not tested')


if __name__=='__main__':
    main()
