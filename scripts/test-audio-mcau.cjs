"use strict";

const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const { pathToFileURL } = require("node:url");

const fixtures = path.resolve(__dirname, "../app/src/testDebug/resources/audio-mcau");
const firmware = process.env.MCLIGHTING_IDF || path.resolve(__dirname, "../../../McLightingIDF");
const pcm = [-32768, -1, 0, 32767, ...Array(956).fill(0)];

const responses = fs.readFileSync(path.join(fixtures, "manifest.tsv"), "utf8").trimEnd().split(/\r?\n/)
    .slice(1).map(line => {
        const [name, revision, state, session, source, dropped, delivered, detail, captureLoss, accepted, gaps, frames] =
            line.split("\t");
        const bytes = fs.readFileSync(path.join(fixtures, name + ".bin"));
        const headers = new Headers({
            "X-Audio-Version": "1",
            "X-Audio-Revision": revision,
            "X-Audio-State": state,
            "X-Audio-Session": session === "-" ? "" : session,
            "X-Audio-Source": source,
            "X-Audio-Dropped": dropped,
            "X-Audio-Delivered": delivered,
            "X-Audio-Detail": detail === "-" ? "" : detail,
            "X-Audio-Capture-Loss": captureLoss,
            "Cache-Control": "no-store"
        });
        return {
            name, headers, accepted: accepted === "true", gaps: Number(gaps),
            body: bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
            frames: frames === "-" ? [] : frames.split(",").map(frame => frame.split(":").map(Number))
        };
    });

test("AUDIO-001B original decoder accepts the shared Android MCAU bodies", async () => {
    const protocol = path.join(firmware, "tests/audio/audio_protocol.mjs");
    const { decode, FRAME } = await import(pathToFileURL(protocol));
    for (const { name, headers, body, frames } of responses) {
        assert.equal(body.byteLength, frames.length * FRAME, name);
        for (const [index, [sequence, position, flag]] of frames.entries()) {
            const block = decode(body.slice(index * FRAME, (index + 1) * FRAME));
            assert.equal(block.session, headers.get("X-Audio-Session"), name);
            assert.equal(block.source, ["test", "microphone", "playback"][Number(headers.get("X-Audio-Source"))], name);
            assert.equal(block.state, "running", name);
            assert.equal(block.sequence, sequence, name);
            assert.equal(block.position, BigInt(position), name);
            assert.equal(block.discontinuity, Boolean(flag), name);
            assert.deepEqual(block.samples, Float32Array.from(pcm, sample => sample / 32768), name);
        }
    }
});

test("appassets receiver handles lifecycle, queue gaps and a delayed response", () => {
    const { createBatchReceiver } = require("../app/src/debug/assets/audio/monitor.js");
    const acceptedBatches = [];
    const receive = createBatchReceiver((metadata, frames) => acceptedBatches.push({ metadata, frames }));
    for (const response of responses) {
        const { name, headers, body, accepted, gaps } = response;
        const before = acceptedBatches.length;
        assert.equal(receive(headers, body), accepted, name);
        assert.equal(acceptedBatches.length, before + Number(accepted), name);
        const { metadata, frames } = acceptedBatches.at(-1);
        assert.equal(metadata.gaps, gaps, name);
        if (!accepted) {
            assert.notEqual(metadata.session, headers.get("X-Audio-Session"), name);
            continue;
        }
        assert.equal(metadata.state, headers.get("X-Audio-State"), name);
        assert.equal(metadata.session, headers.get("X-Audio-Session"), name);
        assert.equal(metadata.detail, headers.get("X-Audio-Detail"), name);
        assert.equal(metadata.captureLoss, headers.get("X-Audio-Capture-Loss"), name);
        assert.equal(metadata.dropped, Number(headers.get("X-Audio-Dropped")), name);
        assert.equal(metadata.delivered, Number(headers.get("X-Audio-Delivered")), name);
        assert.deepEqual(frames.map(block => [block.sequence, block.position, Number(block.discontinuity)]), response.frames, name);
        for (const block of frames) assert.deepEqual(block.pcm, Int16Array.from(pcm), name);
    }
});
