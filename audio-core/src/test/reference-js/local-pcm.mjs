import { AudioAnalyzer } from './v1/audio_analyzer.mjs';
import { MusicAnalysis } from './v1/audio_music_analysis.mjs';
import { ModulationController } from './v1/audio_local_controller.mjs';

const analyzer = new AudioAnalyzer();
const music = new MusicAnalysis();
const controller = new ModulationController();
let previous;
let anchor;
let blocks = 0, windows = 0, accents = 0;
let pulseInFlight;
const delivery = { speed: { rejected: 0, lost: 0 }, brightness: { rejected: 0, lost: 0 } };

globalThis.localStart = (now, color) => controller.start(now, {color});
globalThis.localConfigure = options => controller.configure(options);
globalThis.localPcm = () => {
    const bytes = nextPcm();
    const [session, sequence, ready, position, captureEnd = ready] = nextFrame();
    const now = localNow();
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

globalThis.localNext = now => {
    const packet = controller.next(now, {keepalive: true});
    if (packet?.close) return JSON.stringify(packet);
    if (!packet || !controller.sent(packet, localNow())) return null;
    pulseInFlight = packet.event && { id: packet.id, channel: packet.event.channel };
    return JSON.stringify(packet);
};
globalThis.localSettle = (id, outcome, now) => {
    if (controller.settle(id, outcome, now) && pulseInFlight?.id === id) {
        const counts = delivery[pulseInFlight.channel];
        if (outcome === 'rejected') counts.rejected++;
        if (outcome === 'session-lost') counts.lost++;
        pulseInFlight = null;
    }
};
globalThis.localStop = reason => controller.stop(reason);
globalThis.localMetrics = () => {
    const {state, reason, stats} = controller.snapshot();
    if (stats) {
        for (const channel of Object.keys(delivery)) Object.assign(stats[channel], delivery[channel]);
    }
    return JSON.stringify({state, reason, blocks, windows, accents, stats});
};
