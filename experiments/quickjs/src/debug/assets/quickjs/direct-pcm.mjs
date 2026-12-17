import { AudioModulator } from './direct/audio_modulator.mjs';
import { directSnapshot } from './direct/audio_direct_stream.mjs';
import { encodeAtagV2 } from './direct/audio_direct_atag.mjs';

let modulator, mask, token;
globalThis.directStart = (options, tokenHex) => {
    modulator = new AudioModulator(options);
    mask = options.mask;
    token = Uint8Array.from(tokenHex.match(/../g), byte => parseInt(byte, 16));
};

setPcmModulation((result, [session, , readyMs], timeMs) => {
    if (!result) {
        modulator.reset();
        directClear();
        return;
    }
    directFftReady();
    const snapshot = modulator.update(result, {session, timeMs, nowMs: realtimeNow()});
    if (snapshot.fresh) {
        // The sender replaces the placeholder sequence in its private buffer.
        directPublish(readyMs, ...encodeAtagV2(token, 1, directSnapshot(snapshot, mask), mask));
    }
});

globalThis.udpPcm = () => { processPcm(); };
globalThis.udpStop = () => directClear();
