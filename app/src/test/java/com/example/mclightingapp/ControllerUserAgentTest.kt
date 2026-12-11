package com.example.mclightingapp

import org.junit.Assert.assertEquals
import org.junit.Test

class ControllerUserAgentTest {
    @Test
    fun preservesStandardUserAgentAndAppendsTokenOnce() {
        val standard = "Mozilla/5.0 (Linux; Android 17; wv) AppleWebKit/537.36"
        val tagged = controllerUserAgent(standard, nativeLogout = false)

        assertEquals("$standard McLightingApp/1", tagged)
        assertEquals(tagged, controllerUserAgent(tagged, nativeLogout = false))
    }

    @Test
    fun matchesTheCompleteProductToken() {
        assertEquals(
            "OtherApp McLightingApp/10 McLightingApp/1",
            controllerUserAgent("OtherApp McLightingApp/10", nativeLogout = false)
        )
        assertEquals(
            "OtherApp\tMcLightingApp/1",
            controllerUserAgent("OtherApp\tMcLightingApp/1", nativeLogout = false)
        )
        assertEquals("McLightingApp/1", controllerUserAgent("", nativeLogout = false))
    }

    @Test
    fun advertisesNativeLogoutOnlyForTheCurrentController() {
        val standard = "Mozilla/5.0"
        val tagged = controllerUserAgent(standard, nativeLogout = true)

        assertEquals("$standard McLightingApp/1 McLightingNativeLogout/1", tagged)
        assertEquals(tagged, controllerUserAgent(tagged, nativeLogout = true))
        assertEquals("$standard McLightingApp/1", controllerUserAgent(standard, nativeLogout = false))
    }

    @Test
    fun nativeStatusIsOptInAndCanBeCombinedWithNativeLogout() {
        val standard = "Mozilla/5.0"
        val tagged = controllerUserAgent(standard, nativeLogout = true, nativeStatus = true)
        assertEquals("$standard McLightingApp/1 McLightingNativeLogout/1 McLightingNativeStatus/1", tagged)
        assertEquals(tagged, controllerUserAgent(tagged, nativeLogout = true, nativeStatus = true))
        assertEquals("$standard McLightingApp/1", controllerUserAgent(standard, nativeLogout = false))
    }
}
