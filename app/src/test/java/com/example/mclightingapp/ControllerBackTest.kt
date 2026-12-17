package com.example.mclightingapp

import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ControllerBackTest {
    private val origin = "http://192.168.4.1"

    private fun offset(vararg urls: String): Int? {
        val history = urls.map { if (it.startsWith("/")) origin + it else it }
        return controllerBackOffset(history.lastIndex, history::getOrNull) {
            HttpUrl.parse(it)?.host() == "192.168.4.1"
        }
    }

    @Test fun previousControllerPagesStayInBrowserHistory() {
        assertEquals(-1, offset("/index.html", "/modes.html", "/settings.html"))
        assertEquals(-1, offset("/modes.html", "/settings.html", "/ledmap.html"))
        assertEquals(-1, offset("/ledmap.html", "/ledmap.html#section"))
    }

    @Test fun skipsLoginRedirectsAndUntrustedEntries() {
        assertEquals(-4, offset("/modes.html", "/login.html", "/index.html",
            "http://other.example/settings.html", "/ledmap.html"))
        assertNull(offset("/login.html?reason=expired", "/", "/index.html", "/modes.html"))
        assertNull(offset("/modes.html"))
    }
}
