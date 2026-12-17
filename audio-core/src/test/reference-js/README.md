# AUDIO-KOTLIN-001 JavaScript reference

The .mjs sources listed in SHA256SUMS were copied byte-for-byte from the Android
runtime assets before the Kotlin edits, from the working tree at f476fe9.
The snapshot includes both Direct color modes and the Lab bridges.

Regenerate the Direct packet fixture with Node.js 24:

    node --experimental-vm-modules audio-core/src/test/reference-js/generate-direct.mjs

Compare stdout with audio-core/src/test/fixtures/kotlin-parity/direct.json.
The fixture stores little-endian PCM16, the frame clock, and the complete server
packet before the sender substitutes its transmission sequence. The fixed token
is test data. Golden packets cover both color modes, PCM16 extremes, silence,
dropped blocks, a clock gap, stale PCM and a new session.

The existing QuickJS HOST suites exercise Direct HTTP and Local generators
HTTP/UDP while those modes continue to use QuickJS. They are not Kotlin parity
results for those modes.
