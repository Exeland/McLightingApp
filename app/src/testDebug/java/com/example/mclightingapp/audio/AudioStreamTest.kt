package com.example.mclightingapp.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class AudioStreamTest {
    private val samples = ShortArray(960).apply {
        this[0] = Short.MIN_VALUE
        this[1] = -1
        this[3] = Short.MAX_VALUE
    }

    private fun fixture(name: String) =
        checkNotNull(javaClass.getResourceAsStream("/audio-mcau/$name.bin")).use { it.readBytes() }

    @Test fun pollingMatchesSharedBodiesAndHeaders() {
        val manifest = checkNotNull(javaClass.getResourceAsStream("/audio-mcau/manifest.tsv"))
            .bufferedReader().use { it.readLines().drop(1) }.associate { it.substringBefore('\t') to it.split('\t') }
        var previousRevision = -1L
        fun verify(name: String) {
            val row = manifest.getValue(name)
            val (headers, body) = AudioStream.poll()
            assertArrayEquals(name, fixture(name), body)
            val expected = mapOf(
                "State" to row[2], "Session" to row[3], "Source" to row[4],
                "Dropped" to row[5], "Delivered" to row[6], "Detail" to row[7], "Capture-Loss" to row[8]
            )
            expected.forEach { (key, value) ->
                assertEquals("$name $key", value.takeUnless { it == "-" } ?: "", headers["X-Audio-$key"])
            }
            assertEquals("no-store", headers["Cache-Control"])
            val revision = headers.getValue("X-Audio-Revision").toLong()
            assertTrue(revision > previousRevision)
            previousRevision = revision
        }

        AudioStream.begin(0, UUID.fromString("00010203-0405-0607-0809-0a0b0c0d0e0f"))
        try {
            verify("starting")
            AudioStream.update(AudioStream.State.RUNNING)
            AudioStream.publish(samples)
            verify("ordinary")
            repeat(4) { AudioStream.publish(samples) }
            verify("batch")
            // Frames 5..8 fit. Frame 9 evicts 5. Verify the four remaining frames.
            repeat(5) { AudioStream.publish(samples, discontinuity = it == 2) }
            val (headers, body) = AudioStream.poll()
            assertEquals("1", headers["X-Audio-Dropped"])
            assertEquals("9", headers["X-Audio-Delivered"])
            assertEquals(4 * AudioStream.FRAME_BYTES, body.size)
            assertArrayEquals(fixture("gap"), body.copyOfRange(0, AudioStream.FRAME_BYTES))
            assertArrayEquals(fixture("discontinuity"),
                body.copyOfRange(AudioStream.FRAME_BYTES, 2 * AudioStream.FRAME_BYTES))
            assertArrayEquals(fixture("stale-response"),
                body.copyOfRange(2 * AudioStream.FRAME_BYTES, 3 * AudioStream.FRAME_BYTES))
            assertTrue(AudioStream.poll().second.isEmpty())

            AudioStream.publish(samples)
            AudioStream.update(AudioStream.State.STOPPING)
            val (stopping, stoppedBody) = AudioStream.poll()
            assertEquals("STOPPING", stopping["X-Audio-State"])
            assertArrayEquals(fixture("stopping"), stoppedBody)
            AudioStream.update(AudioStream.State.STOPPED)
            assertEquals("STOPPED", AudioStream.poll().first["X-Audio-State"])

            val session = UUID.fromString("10111213-1415-1617-1819-1a1b1c1d1e1f")
            AudioStream.begin(1, session)
            AudioStream.update(AudioStream.State.RUNNING)
            repeat(6) { AudioStream.publish(samples) }
            val (fresh, pcm) = AudioStream.poll()
            assertEquals("unknown", fresh["X-Audio-Capture-Loss"])
            assertEquals("2", fresh["X-Audio-Dropped"])
            assertArrayEquals(fixture("new-session"), pcm.copyOfRange(0, AudioStream.FRAME_BYTES))
            AudioStream.update(AudioStream.State.ERROR, "AudioRecord stall")
            val (error, empty) = AudioStream.poll()
            assertEquals("ERROR", error["X-Audio-State"])
            assertEquals("AudioRecord stall", error["X-Audio-Detail"])
            assertArrayEquals(fixture("error"), empty)
        } finally {
            AudioStream.update(AudioStream.State.STOPPED)
        }
    }

    @Test fun maximumSequenceAndDiscontinuitySurviveUnsignedEncodingAndQueueEviction() {
        val last = AudioStream.encode(samples, ByteArray(16), 0, 0xffffffffL, true)
        val frame = ByteBuffer.wrap(last).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-1, frame.getInt(24))
        assertEquals(0xffffffffL * 960, frame.getLong(28))
        assertEquals(1.toByte(), last[7])

        AudioStream.begin(0)
        AudioStream.update(AudioStream.State.RUNNING)
        try {
            AudioStream.publish(samples, discontinuity = true)
            repeat(5) { AudioStream.publish(samples) }
            val (_, bytes) = AudioStream.poll()
            assertEquals(1.toByte(), bytes[7])
            assertEquals(2, ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(24))
        } finally {
            AudioStream.update(AudioStream.State.STOPPED)
        }
    }

    @Test fun generatorProducesSilenceAndExpectedThousandHertzPhase() {
        val tone = ShortArray(960)
        AudioStream.tone(tone, 0, 0)
        assertTrue(tone.all { it == 0.toShort() })
        AudioStream.tone(tone, 0, 2)
        assertEquals(24000, tone[12].toInt())
        assertEquals(-24000, tone[36].toInt())
        assertEquals(tone[12], tone[60])
    }
}
