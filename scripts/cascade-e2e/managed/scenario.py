"""Exercise candidate entry points in isolated applications, real ZLM nodes and simulated cameras."""
import hashlib
import json
import signal
import time
from concurrent.futures import ThreadPoolExecutor

from runtime import BASE, CHILD, JAR, MANAGED, ORDINARY, PARENT, PASSWORD, RUN, UNPREPARED
from runtime import Site, certificates, execute, ready, spawn, wire
from checks import node, peer_checks, pinned, read_pair, released
from two_voglander import db, emit, media, until, wait_media

ROOT = '/api/v1/media-orchestration'
LIVE = '/api/v1/live'
PLAY = '/api/v1/playback'
CAMERAS = (MANAGED, ORDINARY, UNPREPARED)


def fixtures():
    lower = RUN / 'lower'
    for name, color in [('a', 'red'), ('b', 'blue'), ('seek', 'lime')]:
        execute('ffmpeg', '-nostdin', '-loglevel', 'error', '-f', 'lavfi', '-i', f'color={color}:s=160x96:r=10',
                '-frames:v', '1', '-threads', '1', '-c:v', 'libx264', '-tune', 'zerolatency', '-profile:v', 'baseline',
                '-g', '1', '-f', 'h264', lower / (name + '.h264'))
    fixture = spawn(lower, 'profile-g', ['python3', BASE / 'profile-g/fixture-rtsp.py'],
                    PROFILE_G_CLIP_A=str(lower / 'a.h264'), PROFILE_G_CLIP_B=str(lower / 'b.h264'),
                    PROFILE_G_CLIP_SEEK=str(lower / 'seek.h264'), PROFILE_G_FRAMES='75')
    ready(fixture, 38554)
    spawn(lower, 'synthetic', ['ffmpeg', '-nostdin', '-v', 'error', '-re', '-f', 'lavfi', '-i',
          'testsrc2=size=320x180:rate=15', '-c:v', 'libx264', '-threads', '1', '-g', '15', '-bf', '0',
          '-profile:v', 'baseline', '-pix_fmt', 'yuv420p', '-tune', 'zerolatency', '-f', 'flv',
          'rtmp://127.0.0.1:11935/live/onvif-fixture'])
    source = 'rtsp://127.0.0.1:18554/live/onvif-fixture'
    for i, alias in enumerate(CAMERAS):
        camera = spawn(lower, 'camera-' + alias, [
            'java', '-Xmx64m', '-jar', '/opt/onvif-server.jar', '--bind', '127.0.0.1', '--http-port', str(38093 + i),
            '--discovery-port', '0', '--name', 'Cascade ' + alias, '--main-rtsp', source, '--sub-rtsp', source,
            '--replay-rtsp', 'rtsp://127.0.0.1:38554/archive/', '--archive-start', '2026-06-01T08:00:00Z',
            '--archive-end', '2026-06-01T08:10:00Z'])
        ready(camera, 38093 + i)
    wait_media(18082, 'live', 'onvif-fixture', True, 'no synthetic frames', 20)


def decode(name, port, app, stream):
    raw = execute('ffmpeg', '-v', 'error', '-nostdin', '-rtsp_transport', 'tcp', '-timeout', '5000000',
                  '-probesize', '2048', '-analyzeduration', '250000', '-i', f'rtsp://127.0.0.1:{port}/{app}/{stream}',
                  '-map', '0:v:0', '-frames:v', '10', '-f', 'framemd5', '-').decode()
    hashes = [line.split(',')[-1] for line in raw.splitlines() if line and not line.startswith('#')]
    assert len(hashes) == 10 and len(set(hashes)) > 1 and '320x180' in raw
    emit('decoded', source=name, frames=len(hashes), unique=len(set(hashes)), size='320x180')


def provision(upper, lower):
    upper.connect()
    lower.connect()
    for site in [upper, lower]:
        wire.add_node(site, site.node, site.media)
        site.api(f'/api/v1/mediaNode/updateStatus/{site.node}?status=1', 'PUT')
    path = '/api/v1/cascade/platform'
    row = lower.api(path, 'POST', dict(platformId=PARENT, platformIp='127.0.0.1', platformDomain='127.0.0.1',
                    platformPort=25060, username=CHILD, password=PASSWORD, localClientId=CHILD,
                    localIp='127.0.0.1', localPort=5061, keepaliveInterval=4, registerExpires=3600,
                    transport='UDP', charset='UTF-8'))
    cameras = {}
    regions = {}
    for i, alias in enumerate(CAMERAS):
        camera = lower.api('/api/v1/onvif/devices', 'POST', dict(name='Test ' + alias, node='zlm-lab',
                           address=f'http://127.0.0.1:{38093 + i}/onvif/device_service'))
        cameras[alias] = camera
        asset = 'onvif-' + camera['id']
        regions[asset] = 'beijing'
        wire.provision_synthetic_camera_trust(camera)
        lower.api('/api/v1/cascade/channel', 'POST', dict(platformId=PARENT, localDeviceId=asset,
                  localChannelId=asset, cascadeChannelId=alias, cascadeName='Camera ' + alias))
    lower.api(f'{path}/{row}/enable', 'POST')
    until(lambda: db('upper', 'SELECT 1 FROM tb_device WHERE device_id=?', CHILD), 'REGISTER missing')
    until(lambda: db('lower', 'SELECT 1 FROM tb_cascade_platform WHERE platform_id=? AND register_status=1', PARENT),
          'REGISTER not confirmed')
    upper.api('/api/v1/device-cmd/query-catalog', 'POST', dict(deviceId=CHILD))
    until(lambda: set(CAMERAS) <= {r[0] for r in db('upper', 'SELECT channel_id FROM tb_device_channel WHERE device_id=?',
          CHILD)}, 'mapped catalog missing')
    topology = lower.api(ROOT + '/topology')
    topology.update(dispatchEnabled=True, deviceRegions=regions, nodes={
        'zlm-lab': dict(region='beijing', capacity=12, draining=False, operations=['GB_RECEIVE', 'GB_SEND', 'ONVIF_PULL'])})
    saved = lower.api(ROOT + '/topology', 'PUT', topology)
    assert lower.api(ROOT + '/topology') == saved
    asset = 'onvif-' + cameras[MANAGED]['id']
    until(lambda: lower.api(ROOT + f'/plan?deviceId={asset}')['decision']['nodeId'] == 'zlm-lab', 'no regional node')
    emit('registered', catalog=len(cameras), regional=saved['dispatchEnabled'])
    return cameras


def preview(lower, camera):
    path = f"/api/v1/onvif/devices/{camera['id']}/preview"
    local = lower.api(path, 'POST', dict(profile='main'))
    stream = local['stream']
    try:
        wait_media(18082, 'onvif-preview', stream, True, 'preview not ready', 15)
        decode('ordinary preview', 18554, 'onvif-preview', stream)
    finally:
        lower.api(path + '/' + stream, 'DELETE')
    wait_media(18082, 'onvif-preview', stream, False, 'preview retained', 15)
    assert not lower.api(ROOT + '/allocations')


def live(upper, channel):
    result = upper.api(LIVE + '/start', 'POST', dict(deviceId=CHILD, channelId=channel, streamMode='UDP'))
    stream = result['streamId']
    wait_media(19082, 'rtp', stream, True, 'receiver did not get media', 15)
    return stream


def reject_unprepared(upper, lower):
    before = lower.api(ROOT + '/allocations')
    try:
        live(upper, UNPREPARED)
    except RuntimeError:
        pass
    else:
        raise AssertionError('ordinary upper admitted into a managed-only channel without a ticket')
    until(lambda: 'Managed cascade INVITE rejected: 403' in lower.messages(), 'missing 403 evidence', 4)
    response = (upper.path / 'home/logs/voglander/voglander-sip.log').read_text()
    denied = response.split('\nSIP/2.0 403 Forbidden\n')[1:]
    assert any(f'To: <sip:{UNPREPARED}@' in text.split('\n\n')[0]
               and ' INVITE\n' in text.split('\n\n')[0] for text in denied), 'missing SIP 403 for this INVITE'
    assert lower.api(ROOT + '/allocations') == before
    assert not media(18082, 'managed') and not media(18082, 'onvif-preview')
    assert not db('lower', 'SELECT 1 FROM tb_cascade_attempt_fence WHERE leg=?', 'LOWER')
    assert not db('lower', 'SELECT 1 FROM tb_cascade_invite_ticket')
    emit('no_ticket', status=403, allocations=0)


def pixel(url):
    return execute('ffmpeg', '-v', 'error', '-probesize', '2048', '-analyzeduration', '250000',
                   '-rw_timeout', '3000000', '-i', url, '-frames:v', '1', '-vf', 'scale=1:1',
                   '-pix_fmt', 'rgb24', '-f', 'rawvideo', '-')


def playback(upper, lower, alias, minute='01'):
    body = dict(deviceId=CHILD, channelId=alias, startTime=f'2026-06-01T08:{minute}:00',
                endTime=f'2026-06-01T08:{minute}:05')
    records = upper.api(PLAY + '/records', 'POST', body)
    assert len(records) == 1 and records[0]['deviceId'] == alias
    assert all(records[0][key] == body[key] for key in ('startTime', 'endTime'))
    response = upper.api(PLAY + '/start', 'POST', dict(**body, streamMode='UDP'))
    stream = response['streamId']
    wait_media(19082, 'rtp', stream, True, 'archive did not reach receiver', 12)
    pair = read_pair(stream) if alias == MANAGED else None
    if pair:
        pinned(lower, pair)
        assert pair['invite']['callId'] == response['callId']
        source = 'managed/' + pair['lower']['stream']
    else:
        streams = {r['stream'] for r in media(18082, 'onvif-cascade-archive')}
        assert len(streams) == 1
        source = 'onvif-cascade-archive/' + streams.pop()
    urls = [f'http://127.0.0.1:18082/{source}.live.flv', f'http://127.0.0.1:19082/rtp/{stream}.live.flv']
    with ThreadPoolExecutor(max_workers=2) as pool:
        colors = list(pool.map(pixel, urls))
    primary = 0 if minute == '01' else 2
    for rgb in colors:
        assert len(rgb) == 3 and rgb[primary] > 180 and all(v < 60 for i, v in enumerate(rgb) if i != primary)
    events = [json.loads(line) for line in (lower.path / 'profile-g.log').read_text().splitlines() if line.startswith('{')]
    last = [row for row in events if row['method'] == 'PLAY'][-1]
    assert last['utcWindow'] == f'clock=20260601T08{minute}00Z-20260601T08{minute}05Z' and last['requireReplay']
    emit('archive', managed=bool(pair), lower=list(colors[0]), upper=list(colors[1]), window=last['utcWindow'])
    return stream, pair


def stop(upper, endpoint, stream):
    upper.api(endpoint + '/stop', 'POST', dict(streamId=stream))


def ordinary(upper, lower):
    stream = live(upper, ORDINARY)
    decode('ordinary cascade', 19554, 'rtp', stream)
    stop(upper, LIVE, stream)
    archive, _ = playback(upper, lower, ORDINARY, '06')
    stop(upper, PLAY, archive)
    wait_media(19082, 'rtp', archive, False, 'ordinary playback retained', 20)
    wait_media(18082, 'onvif-cascade-archive', None, False, 'ordinary sender retained', 20)
    assert not db('lower', 'SELECT 1 FROM tb_cascade_media_pair WHERE mapped_channel=?', ORDINARY)
    return stream


def concurrent(upper, lower):
    with ThreadPoolExecutor(max_workers=2) as pool:
        streams = list(pool.map(lambda _: live(upper, MANAGED), range(2)))
    assert streams[0] != streams[1]
    pairs = [read_pair(stream) for stream in streams]
    for pair in pairs:
        pinned(lower, pair)
        for site in [upper, lower]:
            assert pair[site.lane]['generation'] == site.epoch
    assert pairs[0]['lower']['lease'] != pairs[1]['lower']['lease']
    assert len(lower.api(ROOT + '/allocations')) == 2
    emit('concurrent', distinctStreams=2, distinctLeases=2)
    peer_checks(upper, lower, pairs[0])
    decode('lower managed', 18554, 'managed', pairs[0]['lower']['stream'])
    decode('upper managed', 19554, 'rtp', streams[0])
    stop(upper, LIVE, streams[0])
    archive, recorded = playback(upper, lower, MANAGED)
    started = time.monotonic()
    stop(upper, PLAY, archive)
    released(upper, lower, recorded)
    assert time.monotonic() - started >= 1
    normal = ordinary(upper, lower)
    wait_media(19082, 'rtp', streams[0], False, 'live GC did not retire receiver', 90)
    released(upper, lower, pairs[0])
    pinned(lower, pairs[1])
    decode('surviving managed', 19554, 'rtp', streams[1])
    wait_media(19082, 'rtp', normal, False, 'ordinary live GC missing', 90)
    return pairs[1]


def unreachable_supervisor(upper, lower):
    stream, pair = playback(upper, lower, MANAGED)
    upper.supervisor.send_signal(signal.SIGSTOP)
    try:
        stop(upper, PLAY, stream)
        # A timeout can persist a stop intent, but cannot itself retire a receiver.
        assert db('upper', """SELECT phase FROM tb_cascade_media_lifecycle
                              WHERE attempt_id=? AND leg='UPPER'""",
                  pair['upper']['attempt']) == [('EVIDENCE_PENDING',)]
        pinned(lower, pair)
        emit('supervisor_unavailable', retained=True)
    finally:
        upper.supervisor.send_signal(signal.SIGCONT)
    released(upper, lower, pair)
    assert node(upper)['generation'] == upper.epoch
    emit('supervisor_resumed', sameGeneration=True, released=True)


def recover(upper, lower):
    # Crash the owner after both legs started. Its supervisor and the committed database survive.
    stream, pair = playback(upper, lower, MANAGED)
    lower.app.kill()
    lower.app.wait(timeout=8)
    stop(upper, PLAY, stream)
    until(lambda: node(upper, 'proof', pair['upper'])['status'] == 'TERMINAL_ABSENT',
          'receiver still active', 12)
    # The returning lower owner cannot reach the upper evidence endpoint during this interval.
    upper.app.send_signal(signal.SIGSTOP)
    try:
        lower.launch_web()
        lower.connect()
        assert node(lower)['generation'] == lower.epoch
        pinned(lower, pair)
        time.sleep(7)
        pinned(lower, pair)
        emit('owner_restart', upperTerminal=True, upperUnavailable=True, retained=True)
    finally:
        upper.app.send_signal(signal.SIGCONT)
    released(upper, lower, pair)


def change_generation(upper, lower, survivor):
    pinned(lower, survivor)
    upper.supervisor.terminate()
    upper.supervisor.wait(timeout=12)
    upper.launch_node()
    assert node(upper)['generation'] != upper.epoch
    node(upper, 'proof', survivor['upper'], 409)
    node(upper, 'open', survivor['upper'], 409)
    assert not media(upper.media, 'rtp', survivor['upper']['stream'])
    time.sleep(6)
    pinned(lower, survivor)
    assert len(lower.api(ROOT + '/allocations')) == 1
    emit('new_generation', rejectedProof=409, rejectedOldOpen=409, retainedLeases=1)


def main():
    if not __debug__:
        raise RuntimeError('assertions must be enabled')
    with JAR.open('rb') as candidate:
        emit('artifact', sha256=hashlib.file_digest(candidate, 'sha256').hexdigest())
    pins = certificates()
    upper, lower = Site('upper', pins), Site('lower', pins)
    fixtures()
    cameras = provision(upper, lower)
    for site in [upper, lower]:
        site.epoch = node(site)['generation']
    decode('ONVIF source', 18554, 'live', 'onvif-fixture')
    preview(lower, cameras[MANAGED])
    reject_unprepared(upper, lower)
    survivor = concurrent(upper, lower)
    unreachable_supervisor(upper, lower)
    recover(upper, lower)
    change_generation(upper, lower, survivor)
    emit('complete', result='PASS')


if __name__ == '__main__':
    main()
