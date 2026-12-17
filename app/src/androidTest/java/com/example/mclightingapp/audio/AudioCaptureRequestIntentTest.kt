package com.example.mclightingapp.audio

import android.app.Activity
import android.content.Intent
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioCaptureRequestIntentTest {
    @Test fun playbackGrantSurvivesTransferToService() {
        val request = Intent().putExtra(AudioCaptureRequest.SOURCE, AudioCaptureRequest.PLAYBACK)
            .putExtra(AudioCaptureRequest.RATE, 25)
        val grant = Intent("test.projection.GRANT")
        assertNull(AudioCaptureRequest.withProjection(request, Activity.RESULT_CANCELED, grant))
        assertNull(AudioCaptureRequest.projectionGrant(request))
        assertSame(request, AudioCaptureRequest.withProjection(request, Activity.RESULT_OK, grant))
        val parcel = Parcel.obtain()
        try {
            request.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val received = Intent.CREATOR.createFromParcel(parcel)
            assertEquals(grant.action, AudioCaptureRequest.projectionGrant(received)?.action)
            assertEquals(25, received.getIntExtra(AudioCaptureRequest.RATE, 0))
            received.putExtra(AudioCaptureRequest.SOURCE, AudioCaptureRequest.MICROPHONE)
            assertNull(AudioCaptureRequest.projectionGrant(received))
        } finally {
            parcel.recycle()
        }
    }
}
