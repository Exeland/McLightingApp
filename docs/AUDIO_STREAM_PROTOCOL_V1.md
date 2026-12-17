# AUDIO_STREAM_PROTOCOL_V1

AUDIO-001A and AUDIO-001B use the same MCAU frame from McLightingIDF.
A frame has a 40-byte header followed by 960 signed 16-bit little-endian
mono samples at 48000 Hz. It is 1960 bytes and represents 20 ms of PCM.
Multibyte numeric fields are little endian. There are no timestamps.

| Offset | Bytes | Value |
|---:|---:|---|
| 0 | 4 | ASCII MCAU |
| 4 | 1 | Version 1 |
| 5 | 1 | Source 0 generator, 1 microphone, 2 playback |
| 6 | 1 | Frame state 0 running, 1 suspended, 2 ended |
| 7 | 1 | Bit 0 marks a known capture discontinuity before this frame |
| 8 | 16 | Opaque session bytes, displayed as 32 lowercase hex digits in byte order |
| 24 | 4 | Unsigned frame sequence |
| 28 | 8 | Unsigned position of first sample, sequence times 960 |
| 36 | 2 | Sample rate 48000 |
| 38 | 1 | Channel count 1 |
| 39 | 1 | Encoding 1 for PCM s16le |
| 40 | 1920 | PCM |

A new capture or source starts at sequence zero with a fresh session ID.
After sequence 0xffffffff, the next frame starts a fresh session at zero.
Queue evictions consume their sequence numbers. The receiver counts a
first sequence N as N missing frames, and later gaps as current minus
previous minus one. The discontinuity flag is independent of sequence gaps.
A known discontinuity survives native queue eviction until the next available
frame. Current AudioRecord failures end capture with ERROR. Android cannot
quantify losses inside AudioRecord reliably.

## Android appassets transport

The debug document at https://appassets.androidplatform.net makes one
outstanding GET to /audio/v1/frames with X-Audio-Token. The token belongs to
the dedicated WebView document. Android rejects wrong tokens, foreign Origin
when supplied, top-level requests and methods other than GET with 403.
The renderer uses same-origin fetch. Responses grant no CORS access,
include Cache-Control: no-store, and never reach a TCP listener.

HTTP 200 returns zero to four complete MCAU frames, immediately, in sequence
order as application/octet-stream. Headers and bytes are one atomic snapshot
of a single session. Polling consumes the returned frames. Android only
emits running frames. Lifecycle is represented by headers even with an empty
body. The AUDIO-001B desktop WebSocket mock continues to send one frame per
message.

| Response header | Value |
|---|---|
| X-Audio-Version | 1 |
| X-Audio-Revision | Positive decimal response ordinal increasing within the server instance across sessions |
| X-Audio-State | STARTING, RUNNING, STOPPING, STOPPED or ERROR |
| X-Audio-Source | 0, 1, 2 or none before the first session |
| X-Audio-Session | Session hex, empty before the first session |
| X-Audio-Dropped | Native queue evictions within this session |
| X-Audio-Delivered | Frames returned to the poller within this session |
| X-Audio-Capture-Loss | unknown for AudioRecord, none for the generator or before first start |
| X-Audio-Detail | ASCII diagnostic, including the reason on ERROR |

Apply only responses with a revision greater than the last accepted response,
including empty responses. Reset that comparison when connecting to a new
server instance. Cancel callbacks from previous connections. On a new session
clear analysis history and start sequence accounting at zero. Reset analysis
on a capture discontinuity, sequence gap or transition out of RUNNING.
Sequence gaps may include frames consumed by a response the client never
received. Keep the queue eviction and unknown capture loss diagnostics separate.

Common fixtures are in app/src/testDebug/resources/audio-mcau.
