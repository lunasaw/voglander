import { execFileSync } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(new URL('.', import.meta.url));
const fixture = JSON.parse(readFileSync(resolve(here, '../../docs/contracts/tianyan/v1/fixtures/paired-lab-v1.json'), 'utf8'));
const out = resolve(process.argv[2] ?? '/tmp/tianyan-v11-media');
mkdirSync(out, { recursive: true });

// Every frame is synthetic, deliberately machine-readable at (20,20).
// Footer text is presentation-only and not a dependency for the pixel assertion.
for (const m of fixture.media) {
  const capture = new Date(Date.parse(fixture.clock) + m.captureOffsetSeconds * 1000).toISOString();
  const rgb = m.rgb.map(x => x.toString(16).padStart(2, '0')).join('');
  const footer = capture.replaceAll(':', '\\:');
  const vf = `drawbox=x=0:y=132:w=320:h=48:color=0x101010:t=fill,drawtext=x=8:y=145:fontsize=14:fontcolor=white:text='${m.cameraId} UTC ${footer} +%{pts}'`;
  const ff = (args) => execFileSync(process.env.FFMPEG ?? 'ffmpeg', ['-nostdin', '-v', 'error', '-y', '-f', 'lavfi', '-i', `color=c=0x${rgb}:s=320x180:r=10`, '-vf', vf, ...args], { stdio: ['ignore', 'ignore', 'pipe'] });
  ff(['-frames:v','1','-c:v','png','-threads','1',join(out, m.id + '.png')]);
  ff(['-t','3','-an','-c:v','libx264','-pix_fmt','yuv420p','-movflags','+faststart',join(out, m.id + '.mp4')]);
}
writeFileSync(join(out, 'index.json'), JSON.stringify(fixture.media.map(m => ({ ...m, captureAt: new Date(Date.parse(fixture.clock) + m.captureOffsetSeconds * 1000).toISOString(), image: m.id + '.png', recording: m.id + '.mp4' })), null, 2) + '\n');
console.log('synthetic assets:', fixture.media.length, 'images and recordings');
