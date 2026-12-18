import { AudioAnalyzer } from './v1/audio_analyzer.mjs';
import { MusicAnalysis } from './v1/audio_music_analysis.mjs';
import { UdpModulationController } from './v1/audio_udp_controller.mjs';

const analyzer = new AudioAnalyzer();
const music = new MusicAnalysis();
let controller;
let previous;
let anchor;
let blocks = 0, windows = 0, accents = 0;

globalThis.udpConfigure = (options, hz) => { controller = new UdpModulationController(options, hz); };
globalThis.udpStart = receipt => controller.start(udpNow(), receipt);
globalThis.udpPcm = () => {
    const bytes = nextPcm();
    const [session, sequence, ready, position, captureEnd = ready] = nextFrame();
    const now = udpNow();
    if (!bytes.length || now - ready >= 250 ||
        (previous && session === previous.session && sequence <= previous.sequence)) return;
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const samples = Float32Array.from({length: bytes.length / 2}, (_, i) => view.getInt16(i * 2, true) / 32768);
    const discontinuity = !previous || previous.session !== session ||
        previous.sequence + 1 !== sequence || previous.end !== position || ready - previous.ready >= 250;
    if (discontinuity) {
        music.reset();
        controller.discontinuity();
        anchor = captureEnd - (position + samples.length) / 48;
    }
    previous = {session, sequence, ready, end: position + samples.length};
    blocks++;
    controller.pcm(now);
    analyzer.accept({session, sequence, position, state: 'running', samples, discontinuity}, (fft, end) => {
        windows++;
        const frame = music.update(fft, Math.min(now, anchor + Number(end) / 48), controller.config);
        if (frame) {
            if (frame.accentStrength) accents++;
            controller.ingest(frame, now);
        }
    });
};

globalThis.udpTick = () => controller.tick(udpNow(), (json, port, event) =>
    udpSubmit(json, port, event?.expiresAtMs ?? null))?.close ?? null;
globalThis.udpStop = () => controller.stop();
globalThis.udpMetrics = () => JSON.stringify({blocks, windows, accents, ...controller.snapshot()});
