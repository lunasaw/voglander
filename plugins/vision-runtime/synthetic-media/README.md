# Synthetic media input and evidence fixture

This directory is a reproducible acceptance fixture, not an installed vision plugin. It generates every pixel procedurally. It does not use actual people, facial identity, embeddings, databases of faces, biometric matching, external streams, cameras, or cross-camera association. Its geometric detectors do not measure general person or face detector quality. The example catalog is a default **for this test**, not a deployment, publication or registry admission.

## Run

Requires Python 3.10+ and FFmpeg/ffprobe with libx264 on PATH. The generated JSON records the FFmpeg build.

    cd plugins/vision-runtime/synthetic-media
    PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=. python3 -m unittest discover -s tests -v
    OUT="$(mktemp -d)/result"
    PYTHONDONTWRITEBYTECODE=1 python3 acceptance.py --out "$OUT"
    cat "$OUT/acceptance.json"

Optional isolated playback smoke, using locally provisioned Chromium with H.264 and Playwright core. This only serves four allow-listed generated archives on an ephemeral loopback port; no application process or authentication is used:

    CHROMIUM_PATH=/path/to/chromium PLAYWRIGHT_CORE_PATH=/path/to/playwright-core/index.mjs node browser-check.mjs "$OUT"

| Mode | Input | A result requires |
|---|---|---|
| Online × person shape | Real-time paced renderer → real H.264/MPEG-TS → streaming decoder | Pixel-based hits before frame production ends, negative decoys, moving local boxes |
| Online × face shape | Independently generated geometric avatar and decoys through the same transport | Same, without face identity or matching |
| Offline × person shape | Separately encoded MP4 read and decoded from disk | Independent positive/negative pixel assertions, no use of online results |
| Offline × face shape | Separately encoded independent avatar MP4 | Independent positive/negative pixel assertions, no use of online results |

Each row uses 44 frames at 10 fps (4.4 s). Frames 0–13, 34–35, and 41–43 are negative; 7–11 contain a similar-color decoy. Frames 14–33 contain moving shapes, 36–40 a new occurrence after a no-detection gap. The detector receives pixels, never frame index or expected outcome. Track IDs are scoped to one run/input and may repeat in other runs; they are not identities.

The online encoder tees the same encoded packets into live MPEG-TS and a seekable MP4, and only decoded MPEG-TS pixels feed online detection. Offline detection opens a separate MP4. The runner seeks each archive to +2.3 s and checks an exact decoded RGB digest match to its detection frame; +0.9 s must return a similar-color negative. It saves a matching PNG. Optional Chromium independently verifies range playback seeks to +2.3 s, a close color match to the PNG, and playback advances again. Timing is local capture → decoded pixel classification, measured with a monotonic clock, not a production SLA or network/UI latency.

## Evidence locator

Evidence is emitted only for a positive hit with a verified archive-frame match. Each evidence.json includes:

- **contract**, **origin**, **fixtureId**: fixed contract version, program-generated non-identity origin, and exact fixture/version.
- **archiveSha256**: immutable archive bytes, never an address, path or public playback URL. A future authorized platform must bind its own immutable archive object ID and digest to the site/task/execution/recording. A digest is not authorization.
- **timebase**, **frameOffsetMs**, **frameIndex**: zero-based presentation timeline from the first presented video frame, not camera time or guessed GOP boundary. At 10 fps, one frame is 100 ms. For variable-rate sources, use authoritative presentation timestamps instead of multiplying ordinals.
- **decodedRgbSha256**, **snapshotSha256**, **pixelBounds**, **localTrack**: observed pixels and matching still digest, frame-local box and run-local track. They are not world coordinates or an identity.

A product resolver must first authorize the site/task/execution viewer, then validate its recording association, digest and seek interval. Missing, modified, out-of-scope and out-of-range evidence must fail closed. Never trust a URL, path, authorization or device identity supplied by a plugin. This fixture does not implement product evidence URLs, file retention, a worker, a deployment or SSE changes.

## Remaining acceptance

Use externally vetted, explicitly authorized and sandboxed CPU person-shape and non-identity face-presence models, with suitable authorized synthetic positive and negative data. Re-run all four categories against those actual model versions. Production ZLM/GB/ONVIF input, durable ingest, scoped authorized evidence storage/seek API, the production UI, and official container profiles are **not** validated by this smoke.
