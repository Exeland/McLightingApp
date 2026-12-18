import { AudioModulator } from './audio_modulator.mjs';

const modulator = new AudioModulator();
globalThis.configureRealtimePcm = options => modulator.configure(JSON.parse(options));
globalThis.resetRealtimePcm = () => {
    modulator.reset();
    withdrawRealtimeSnapshot();
};

setPcmModulation((result, [session], timeMs) => {
    if (!result) {
        resetRealtimePcm();
        return;
    }
    const nowMs = realtimeNow();
    const snapshot = modulator.update(result, {session, timeMs, nowMs});
    if (snapshot.fresh && snapshot.mask) {
        const {mask, speed, brightness, r, g, b} = snapshot;
        publishRealtimeSnapshot(mask, speed, brightness, r, g, b, true);
    } else {
        withdrawRealtimeSnapshot();
    }
});
