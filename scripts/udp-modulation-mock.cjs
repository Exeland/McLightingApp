const dgram = require('node:dgram');

const port = Number(process.argv[2] ?? 4210);
const address = process.argv[3] ?? '127.0.0.1';
if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error('Expected a UDP port from 1 to 65535');
}
const receiver = dgram.createSocket('udp4');
receiver.on('error', error => {
    console.error(error.message);
    receiver.close();
    process.exitCode = 1;
});
receiver.on('message', (payload, peer) => {
    let kind = 'unrecognized';
    let sequence;
    if (payload.length <= 512) {
        try {
            const packet = JSON.parse(payload.toString('utf8'));
            if (packet?.version === 1 && Number.isInteger(packet.sequence)) {
                sequence = packet.sequence;
                if (packet.keepalive === true) kind = 'keepalive';
                else if (packet.mod?.type === 'pulse') kind = 'pulse';
            }
        } catch {
            // Diagnostics do not include raw payloads or credentials.
        }
    }
    console.log(JSON.stringify({
        time: new Date().toISOString(),
        address: peer.address,
        port: peer.port,
        bytes: payload.length,
        kind,
        sequence
    }));
});
receiver.bind(port, address, () => console.log(`Listening on ${address}:${port}`));
