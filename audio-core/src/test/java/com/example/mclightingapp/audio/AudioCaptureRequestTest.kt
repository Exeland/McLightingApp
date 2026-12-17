package com.example.mclightingapp.audio

import android.app.Activity
import org.junit.Assert.*
import org.junit.Test

class AudioCaptureRequestTest {
    @Test fun onlySuccessfulPlaybackConsentCarriesAGrant() {
        val grant = Any()
        with(AudioCaptureRequest) {
            assertSame(grant, authorizedProjection(PLAYBACK, Activity.RESULT_OK, grant))
            assertNull(authorizedProjection(PLAYBACK, Activity.RESULT_CANCELED, grant))
            assertNull(authorizedProjection<Any>(PLAYBACK, Activity.RESULT_OK, null))
            assertNull(authorizedProjection(MICROPHONE, Activity.RESULT_OK, grant))
            assertNull(authorizedProjection(TONE, Activity.RESULT_OK, grant))
        }
    }
}
