package com.example.mclightingapp.audio

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.Spinner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AudioMonitorWebViewTest {
    @Test fun generatorReachesAppassetsMonitorAndStops() {
        ActivityScenario.launch(AudioMonitorActivity::class.java).use { scenario ->
            awaitMonitor(scenario, "STOPPED")
            scenario.onActivity { activity ->
                val views = descendants(activity.findViewById(android.R.id.content)).toList()
                views.filterIsInstance<Spinner>().single().setSelection(2)
                views.filterIsInstance<Button>().single { it.text == "Start" }.performClick()
            }
            awaitMonitor(scenario, "1007.81")
            scenario.onActivity { activity ->
                descendants(activity.findViewById(android.R.id.content)).filterIsInstance<Button>()
                    .single { it.text == "Stop" }.performClick()
            }
            awaitMonitor(scenario, "STOPPED")
        }
    }

    private fun awaitMonitor(scenario: ActivityScenario<AudioMonitorActivity>, text: String) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        val expected = org.json.JSONObject.quote(text)
        var found = false
        while (!found && SystemClock.elapsedRealtime() < deadline) {
            val result = CountDownLatch(1)
            scenario.onActivity { activity ->
                descendants(activity.findViewById(android.R.id.content)).filterIsInstance<WebView>().single()
                    .evaluateJavascript("typeof window.startAudioMonitor === 'function' && !!document.querySelector('#stats') && " +
                        "document.querySelector('#stats').textContent.includes($expected)") {
                        found = it == "true"
                        result.countDown()
                    }
            }
            assertTrue("WebView did not return monitor text", result.await(1, TimeUnit.SECONDS))
            if (!found) SystemClock.sleep(50)
        }
        assertTrue("Monitor did not show $text", found)
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
        }
    }
}
