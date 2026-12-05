#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
pkg=io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk
javac --release 17 -d "$tmp" "voglander-integration/src/main/java/${pkg//./\/}/GbTalkRtp.java" scripts/gb-talk/RtpToneProbe.java
java -cp "$tmp" "$pkg.RtpToneProbe" "$tmp/audio.alaw"
ffmpeg -nostdin -v error -f alaw -ar 8000 -ac 1 -i "$tmp/audio.alaw" -f s16le "$tmp/audio.pcm"
python3 - "$tmp/audio.pcm" <<'PY'
import json, math, struct, sys
raw = open(sys.argv[1], 'rb').read()
assert len(raw) == 16000, len(raw)
decoded = struct.unpack('<8000h', raw)
reference = [12000 * math.sin(math.pi * i / 4) for i in range(8000)]
error = math.sqrt(sum((a-b)**2 for a,b in zip(decoded, reference)) / len(decoded))
assert error < 250, error
print(json.dumps(dict(decoded_samples=len(decoded), udp_rtp_packets=50, pcm_hz=8000, tone_hz=1000,
                      rms_error=round(error, 2), wrong_peer_codec_direction_rejected=True)))
PY
