# Isolated media fan-out benchmark

This fixture uses only loopback synthetic traffic against a new disposable Voglander instance.
It does not accept a remote target and does not read production credentials or configurations.
Do not run it concurrently with another fixture using its fixed test ports.

## Reproduce

Prerequisites: Linux with procfs, Java 17, Python 3.10+, FFmpeg with libx264, curl, OpenSSL,
and a pinned ZLMediaKit binary. The optional WebRTC stage requires Node, Chromium with H.264 support,
and a locally installed Playwright package. The ONVIF Server can be obtained from Maven Central as
`io.github.lunasaw:onvif-server:0.1.2` (jar sha256
`df7ca14226c71e1f47d6b5e86a950cdf86228f053800d426cf125e1a3b47bad1`).
Use the ZLMediaKit revision pinned in [lab-e2e/compose.yml](../lab-e2e/compose.yml).

```bash
mvn -B -pl voglander-web -am package -DskipTests
export VOG_JAR="$PWD/voglander-web/target/voglander.jar"
export ZLM_BIN=/absolute/path/to/MediaServer
export REDIS_BIN=/absolute/path/to/redis-server
export ONVIF_SIM_JAR=/absolute/path/to/onvif-server-0.1.2.jar
export MEDIA_BENCH_PLAYWRIGHT=/absolute/path/to/node_modules/playwright/index.mjs
export MEDIA_BENCH_CHROME=/absolute/path/to/chromium
scripts/media-bench/run-local.sh --hold 10 --levels 1 4 8 16 24 32 16 \
  --rtc-levels 4 16 24 32
```

Without Chromium, omit the entire `--rtc-levels` option. The script emits `media-result.json` and
optionally `webrtc-result.json` in the printed evidence directory. Only those JSON results, not
runtime logs or the temporary database, are suitable for sharing. Everything is sourced from video
test patterns and two synthesized audio tones, never real camera or audio footage.

## Measurements and acceptance

- Four independent synthetic publishers and ONVIF camera simulator processes produce H.264,
  320×180 at 15 fps, one-second GOP, without background audio. Every viewer starts through the
  authenticated Voglander ONVIF device preview endpoint with its own ZLM proxy lease.
- HTTP-FLV feeds the exact authenticated media response into an FFmpeg raw-frame decoder. Time to
  first frame includes the preview creation call. Chromium WebRTC negotiates through the same
  authenticated preview endpoint and verifies actual `requestVideoFrameCallback` presentations and
  inbound decode stats; no count is based solely on an API or ICE connection status.
- A stage must prove overlapping decoders, not sequentially successful starts. The existing
  ceilings are 16 HTTP-FLV servlet links and 24 ONVIF preview leases. Above them the expected
  outcomes are explicit overload responses, not timeouts, stream errors or impact to the control probe.
- In the final FLV stage, start recording and play back a previously finalized MP4 while the live
  viewers are decoding; connect a real GB28181 simulator and verify both synthetic audio directions,
  followed by SIP BYE. Then decode the newly recorded MP4. This is one concurrent recording, one
  archive reader and one talk session, not a capacity measurement for those features.
- Sample Voglander, Redis and ZLM RSS/FD/thread counts four times per second. For the authenticated
  ONVIF control probe and first-frame latency, p95 is the nearest-rank percentile for the measured
  sample. Verify all preview proxies close before progressing to the next stage. The capacity observed
  here is a fixture-level software admission limit, not a production hardware SLA.
