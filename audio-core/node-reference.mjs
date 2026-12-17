import { pathToFileURL } from 'node:url';
import { resolve } from 'node:path';
const { AudioAnalyzer } = await import(pathToFileURL(resolve(process.argv[3], 'audio_analyzer.mjs')));
import { writeFileSync } from 'node:fs';

const analyzer = new AudioAnalyzer();
const pcm = Buffer.alloc(960 * 2);
const scenarios = [0, 100, 1000, 5000, 'mix', 'variable', 'bounds'];
let output = '';
for (const [session, mode] of scenarios.entries()) {
  for (const sequence of [0, 1, 2, 3, 5, 6, 7, 8]) {
    const samples = new Float32Array(960);
    for (let i = 0; i < samples.length; i++) {
      const t = (sequence * 960 + i) / 48000;
      const sine = hz => Math.sin(2 * Math.PI * hz * t);
      const n = mode === 'bounds' ? (i % 2 ? 32767 : -32768) :
        Math.trunc(24000 * (mode === 'mix' ? (sine(100) + sine(1000) + sine(5000)) / 3 :
          mode === 'variable' ? sine(1000) * (1 + sine(5)) / 2 : sine(mode)));
      pcm.writeInt16LE(n, i * 2);
      samples[i] = n / 32768;
    }
    const previous = analyzer.result;
    analyzer.accept({samples, session: String(session), sequence, state: 'running'});
    const r = analyzer.result;
    const spectrum = r && r !== previous
      ? [r.rmsDbfs, r.peakDbfs, r.dominantHz, ...r.spectrum].map(x => String(x)).join(',')
      : '-';
    output += [session, sequence, pcm.toString('hex'), spectrum].join('\t') + '\n';
  }
}
writeFileSync(process.argv[2], output);

