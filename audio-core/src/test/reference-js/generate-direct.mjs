import { readFileSync } from 'node:fs';
import { SourceTextModule, createContext } from 'node:vm';
import { fileURLToPath } from 'node:url';

const root = new URL('./', import.meta.url);

async function direct(colorMode, input) {
    const context = createContext();
    const modules = new Map();
    function load(url) {
        if (!modules.has(url.href)) {
            const source = url.pathname.endsWith('/direct/audio_modulator.mjs')
                ? new URL('v1/audio_modulator.mjs', root) : url;
            modules.set(url.href, new SourceTextModule(readFileSync(fileURLToPath(source), 'utf8'),
                { context, identifier: url.href }));
        }
        return modules.get(url.href);
    }
    const link = (specifier, parent) => load(new URL(specifier, parent.identifier));
    for (const name of ['pcm-bridge.mjs', 'direct-pcm.mjs']) {
        const module = load(new URL(name, root));
        await module.link(link);
        await module.evaluate();
    }
    const output = [];
    let frame;
    let packet;
    Object.assign(context, {
        nextPcm: () => frame.bytes, nextFrame: () => frame.meta,
        realtimeNow: () => frame.now, directFftReady: () => {},
        directClear: () => { packet = null; },
        directPublish: (_, ...bytes) => { packet = Buffer.from(bytes).toString('hex'); }
    });
    context.directStart({ mask: 7, colorMode }, '00112233445566778899aabbccddeeff');
    for (const sample of input) {
        frame = sample;
        context.udpPcm();
        output.push(packet ?? null);
    }
    return output;
}

const input = Array.from({ length: 28 }, (_, block) => {
    const sequence = block < 14 ? block : block + 1;
    const ready = 100 + sequence * 20 + (block >= 18 ? 260 : 0);
    const bytes = new Uint8Array(1920);
    const view = new DataView(bytes.buffer);
    for (let i = 0; i < 960; i++) {
        const t = (block * 960 + i) / 48000;
        const value = block === 0 ? (i % 2 ? 32767 : -32768)
            : block >= 9 && block < 14 ? 0
            : Math.round(13000 * Math.sin(2 * Math.PI * [140.625, 1007.8125, 4007.8125][Math.floor(block / 3) % 3] * t));
        view.setInt16(i * 2, value, true);
    }
    return { bytes, meta: [block >= 23 ? 'b' : 'a', sequence, ready],
        now: ready + (block === 21 ? 250 : 0) };
});
const result = {
    frames: input.map(({ bytes, meta, now }) => ({ pcm: Buffer.from(bytes).toString('base64'), meta, now })),
    frequency: await direct('frequency', input),
    bands: await direct('bands', input)
};
process.stdout.write(JSON.stringify(result) + '\n');
