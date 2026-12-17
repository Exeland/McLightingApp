"use strict";

const http = require("node:http");
const fs = require("node:fs");
const path = require("node:path");
const crypto = require("node:crypto");

const token = crypto.randomUUID();
const session = crypto.randomBytes(16);
const started = process.hrtime.bigint();
const assets = path.join(__dirname, "../app/src/debug/assets/audio");
const frequency = Number(process.argv[2] ?? 1000);
if (![0, 100, 1000, 5000].includes(frequency)) throw new Error("Choose 0, 100, 1000 or 5000 Hz");
let next = 0;
let dropped = 0;
let delivered = 0;
let revision = 0;

const server = http.createServer((request, response) => {
    response.setHeader("Cache-Control", "no-store");
    if (request.method === "GET" && ["/assets/audio/index.html", "/assets/audio/monitor.js"].includes(request.url)) {
        const name = path.basename(request.url);
        response.setHeader("Content-Type", name.endsWith(".js") ? "text/javascript" : "text/html; charset=utf-8");
        response.end(fs.readFileSync(path.join(assets, name)));
        return;
    }
    if (request.method !== "GET" || request.url !== "/audio/v1/frames" ||
        request.headers["x-audio-token"] !== token) {
        response.writeHead(403).end();
        return;
    }
    const available = Number((process.hrtime.bigint() - started) / 20000000n);
    const first = Math.max(next, available - 4);
    dropped += first - next;
    const batch = Buffer.alloc((available - first) * 1960);
    for (let sequence = first; sequence < available; sequence++) {
        const offset = (sequence - first) * 1960;
        batch.write("MCAU", offset);
        batch.set([1, 0, 0, 0], offset + 4);
        session.copy(batch, offset + 8);
        batch.writeUInt32LE(sequence, offset + 24);
        batch.writeBigUInt64LE(BigInt(sequence) * 960n, offset + 28);
        batch.writeUInt16LE(48000, offset + 36);
        batch.set([1, 1], offset + 38);
        for (let index = 0; index < 960; index++) {
            const t = (sequence * 960 + index) / 48000;
            batch.writeInt16LE(Math.trunc(24000 * Math.sin(2 * Math.PI * frequency * t)), offset + 40 + index * 2);
        }
    }
    delivered += available - first;
    next = available;
    response.writeHead(200, {
        "Content-Type": "application/octet-stream",
        "X-Audio-Version": "1",
        "X-Audio-State": "RUNNING",
        "X-Audio-Session": session.toString("hex"),
        "X-Audio-Revision": ++revision,
        "X-Audio-Capture-Loss": "none",
        "X-Audio-Source": "0",
        "X-Audio-Dropped": dropped,
        "X-Audio-Delivered": delivered,
        "X-Audio-Detail": "Desktop mock"
    }).end(batch);
});
server.listen(0, "127.0.0.1", () => {
    console.log("http://127.0.0.1:" + server.address().port + "/assets/audio/index.html#token=" + token);
});

