package com.example.mclightingapp

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ControllerCredentialsTest {
    @Test fun credentialsAreEncryptedScopedAndRemovable() {
        assumeTrue(Build.VERSION.SDK_INT >= 23)
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences("app003_test_$name", mode)
        }
        val preferences = context.getSharedPreferences("controller_credentials", Context.MODE_PRIVATE)
        val first = "mclighting-aabbccddeeff"
        val second = "mclighting-010203040506"
        val firstPassword = "sample test password"
        val secondPassword = "other test password"
        try {
            val store = ControllerCredentials(context)
            assertNull(store.read(first))
            store.save(first, firstPassword, "first network")
            store.save(second, secondPassword, "second network")
            assertFalse(preferences.all.values.any { it.toString().contains(firstPassword) })
            assertFalse(preferences.all.values.any { it.toString().contains(secondPassword) })
            val reopened = ControllerCredentials(context)
            assertEquals(ControllerCredentials.Remembered(firstPassword, "first network"), reopened.read(first))
            assertEquals(secondPassword, reopened.read(second)?.password)
            reopened.setSignedOut(first, true)
            assertTrue(ControllerCredentials(context).signedOut(first))
            assertFalse(reopened.signedOut(second))
            val ciphertext = preferences.getString("password:$first", null)
            preferences.edit().putString("password:$second", ciphertext).commit()
            try {
                reopened.read(second)
                fail("A credential copied to another device ID must fail authentication")
            } catch (_: java.security.GeneralSecurityException) {
                // Authenticated encryption binds the record to the device.
            }
            reopened.removePassword(first)
            assertNull(reopened.read(first))
        } finally {
            preferences.edit().clear().commit()
        }
    }
}
