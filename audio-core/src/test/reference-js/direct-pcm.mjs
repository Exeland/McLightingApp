import { AudioModulator } from './direct/audio_modulator.mjs';
import { directSnapshot } from './direct/audio_direct_stream.mjs';
import { encodeAtagV2 } from './direct/audio_direct_atag.mjs';
import { BandColor } from './direct/band-color.mjs';

let modulator, bandColor, mask, token;
globalThis.directStart = ({ colorMode, ...options }, tokenHex) => {
    modulator = new AudioModulator(options);
    mask = options.mask;
    bandColor = colorMode === 'bands' && (mask & 4) ? new BandColor(options) : null;
    token = Uint8Array.from(tokenHex.match(/../g), byte => parseInt(byte, 16));
};

setPcmModulation((result, [session, , readyMs], timeMs) => {
    if (!result) {
        modulator.reset();
        bandColor?.reset();
        directClear();
        return;
    }
    directFftReady();
    const snapshot = modulator.update(result, {session, timeMs, nowMs: realtimeNow()});
    if (snapshot.fresh) {
        if (bandColor) Object.assign(snapshot, bandColor.update(result, session, timeMs));
        // The sender replaces the placeholder sequence in its private buffer.
        directPublish(readyMs, ...encodeAtagV2(token, 1, directSnapshot(snapshot, mask), mask));
    }
});

globalThis.udpPcm = () => { processPcm(); };
globalThis.udpStop = () => directClear();
