"""Render redaction-safe benchmark results as a standalone SVG."""
import argparse
import json
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("http_json", type=Path)
    parser.add_argument("rtc_json", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    http = json.loads(args.http_json.read_text())["stages"]
    rtc = json.loads(args.rtc_json.read_text())["stages"]
    rows = [(s["attempted"], s["peak_simultaneously_decoding"], s["ttff_ms"]["p95"] if s["ttff_ms"] else None)
            for s in http]
    rtc_rows = [(s["attempted"], s["peak_simultaneously_decoding"], s["first_frame_p95_ms"]) for s in rtc]
    width, height = 980, 128 + max(len(rows), len(rtc_rows)) * 47
    pieces = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}" role="img" aria-labelledby="title details">',
              '<title id="title">Voglander media fan-out acceptance</title>',
              '<desc id="details">Concurrent attempts, measured simultaneous decoding and first frame p95 per stage.</desc>',
              '<rect width="100%" height="100%" rx="18" fill="#0d1725"/>',
              '<g font-family="system-ui,sans-serif" fill="#e4edf8">',
              '<text x="28" y="40" font-size="23" font-weight="700">Voglander: real media fan-out</text>',
              '<text x="28" y="64" fill="#a0b2c9" font-size="14">Loopback · 4 simulated ONVIF cameras · H.264 320×180 at 15 FPS</text>']
    for data, x, label in ((rows, 28, "Authenticated HTTP-FLV"), (rtc_rows, 509, "Chromium WebRTC (WHEP)")):
        pieces += [f'<text x="{x}" y="100" font-size="17" font-weight="700">{label}</text>']
        for offset, (requested, measured, ttff) in enumerate(data):
            y = 123 + 47 * offset
            pieces.append(f'<rect x="{x+61}" y="{y}" width="{requested*8}" height="22" rx="4" fill="#22364e"/>')
            pieces.append(f'<rect x="{x+61}" y="{y}" width="{measured*8}" height="22" rx="4" fill="#4cc8bd"/>')
            pieces.append(f'<text x="{x}" y="{y+16}" font-size="13">{measured}/{requested}</text>')
            p95 = "n/a" if ttff is None else f"{ttff:.0f} ms"
            pieces.append(f'<text x="{x+328}" y="{y+16}" font-size="13" fill="#a0b2c9">p95 {p95}</text>')
    pieces += ['</g>', '</svg>']
    args.output.write_text('\n'.join(pieces)+'\n')


if __name__ == "__main__":
    main()
