import { AudioAnalyzer, SIZE } from './audio_analyzer.mjs';

const analyzer = new AudioAnalyzer();
let modulation = null;
let previousReady = null;
globalThis.setPcmModulation = callback => { modulation = callback; };
const samples = new Float32Array(960);
let windows = 0;

globalThis.processPcm = () => {
    const bytes = nextPcm();
    const meta = nextFrame();
    if (modulation && realtimeNow() - meta[2] >= 250) {
        analyzer.reset();
        previousReady = null;
        modulation(null, meta);
        return null;
    }
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    for (let i = 0; i < samples.length; i++) samples[i] = view.getInt16(2 * i, true) / 32768;

    const adjacent = analyzer.previous?.session === meta[0] &&
        analyzer.previous.sequence + 1 === meta[1];
    const timedGap = modulation && previousReady !== null && meta[2] - previousReady >= 250;
    previousReady = meta[2];
    if (timedGap) analyzer.reset();
    const needed = SIZE - (adjacent && !timedGap ? analyzer.length : 0);
    const newWindow = needed <= samples.length;
    if (modulation && (!adjacent || timedGap)) modulation(null, meta);
    analyzer.accept({session: meta[0], sequence: meta[1], samples, state: 'running'});
    if (!newWindow || !analyzer.result) return null;
    const result = analyzer.result;
    if (modulation) modulation(result, meta, meta[2] - (samples.length - needed) / 48);
    return [++windows, result.rmsDbfs, result.peakDbfs, result.dominantHz,
        Array.from(result.spectrum)];
};
