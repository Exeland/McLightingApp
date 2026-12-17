package com.example.mclightingapp

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class App005UiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun screensUseLocalizedNativeViewsAndKeepWebContent() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("app005Screenshots") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 33 && Build.MODEL.contains("sdk_gphone"))
        val locale = context.getSystemService(LocaleManager::class.java)
        val before = locale.applicationLocales
        val preferences = context.getSharedPreferences(WiFiConstants.SAVED_DEVICE_PREFERENCES, Context.MODE_PRIVATE)
        val originalList = preferences.getString("devices_v2", null)
        val originalLast = preferences.getString(WiFiConstants.LAST_DEVICE, null)
        val store = DeviceStore(context)
        val controller = DevListItem("esp_1964", "10.0.2.2", "", "mclighting-ab12cd34ef56",
            userName = "Гирлянда в гостиной с очень длинным пользовательским именем", firmwareVersion = "0.2.0")
        try {
            locale.applicationLocales = LocaleList.forLanguageTags("en")
            store.save(emptyList(), removed = store.last())
            ActivityScenario.launch(SavedDeviceActivity::class.java).use { scenario ->
                await("English empty list") {
                    read(scenario) {
                        it.findViewById<View>(R.id.emptyDevices).visibility == View.VISIBLE &&
                            it.getString(R.string.no_devices) == "No saved devices"
                    }
                }
                capture("01-empty-en")
            }

            val extras = (1..24).map {
                DevListItem("Подсветка книжной полки $it", "192.0.2.$it", "",
                    "mclighting-${it.toString(16).padStart(12, '0')}", firmwareVersion = "0.2.0")
            }
            locale.applicationLocales = LocaleList.forLanguageTags("ru")
            store.save(listOf(controller) + extras)
            store.select(controller)
            ActivityScenario.launch(SavedDeviceActivity::class.java).use { scenario ->
                await("Russian saved devices") {
                    read(scenario) {
                        val item = it.findViewById<TextView>(R.id.txtName)
                        item?.text == controller.userName && item.maxLines == 2 &&
                            it.getString(R.string.devices) == "Устройства"
                    }
                }
                capture("02-devices-ru")
            }

            ActivityScenario.launch(ScanDevicesActivity::class.java).use { scenario ->
                await("Live scan result") {
                    read(scenario) { it.findViewById<TextView>(R.id.txtName)?.text == controller.name }
                }
                capture("03-scan-ru")
                scenario.onActivity { it.findViewById<View>(R.id.stopScan).performClick() }
                await("Scan stopped") {
                    read(scenario) {
                        it.findViewById<TextView>(R.id.scanStatus).text == it.getString(R.string.scan_stopped)
                    }
                }
                scenario.onActivity {
                    it.findViewById<View>(R.id.manualToggle).performClick()
                    it.findViewById<android.widget.EditText>(R.id.addressRange).setText("10.0.2.2:8765")
                    it.findViewById<View>(R.id.scanRange).performClick()
                }
                await("Manual address with explicit save") {
                    read(scenario) {
                        it.findViewById<TextView>(R.id.txtName)?.text == "esp_5820" &&
                            it.findViewById<View>(R.id.deviceAction)?.visibility == View.VISIBLE
                    }
                }
                capture("04-manual-ru")
            }

            ActivityScenario.launch(ControlActivity::class.java).use { scenario ->
                instrumentation.selectSavedDevice(checkNotNull(controller.userName))
                await("Protected WEB page with live native status") {
                    read(scenario) {
                        val browser = it.findViewById<android.view.ViewGroup>(R.id.webContainer).getChildAt(0) as? WebView
                        browser?.url?.endsWith("/modes.html") == true && browser.progress == 100 &&
                            it.findViewById<TextView>(R.id.connectionStatus).text == it.getString(R.string.connected)
                    }
                }
                SystemClock.sleep(1200)
                capture("05-control-ru")
            }
            val protected = DevListItem("esp_5820", "10.0.2.2:8765", "", "mclighting-ab12cd34ef57")
            store.save(listOf(protected))
            ActivityScenario.launch(ControlActivity::class.java).use {
                instrumentation.selectSavedDevice(protected.name)
                await("Blank native authorization form") {
                    val root = instrumentation.uiAutomation.rootInActiveWindow
                    root?.findAccessibilityNodeInfosByText("Запомнить пароль").orEmpty().isNotEmpty()
                }
                capture("06-auth-ru")
            }

            store.save(listOf(controller.copy(ip = "192.0.2.250")))
            ActivityScenario.launch(ControlActivity::class.java).use { scenario ->
                instrumentation.selectSavedDevice(checkNotNull(controller.userName))
                await("Recovery for an address outside the current subnet") {
                    read(scenario) {
                        val title = it.findViewById<TextView>(R.id.connectionTitle).text
                        (title == it.getString(R.string.reconnecting) || title == it.getString(R.string.issue_identity)) &&
                            it.findViewById<View>(R.id.controllerMenu).isEnabled
                    }
                }
                capture("07-connection-ru")
            }
        } finally {
            locale.applicationLocales = before
            preferences.edit().apply {
                if (originalList == null) remove("devices_v2") else putString("devices_v2", originalList)
                if (originalLast == null) remove(WiFiConstants.LAST_DEVICE)
                else putString(WiFiConstants.LAST_DEVICE, originalLast)
            }.commit()
            ControllerUiState.selected.value = null
            ControllerUiState.connected.value = null
        }
    }

    private fun <A : android.app.Activity> read(scenario: ActivityScenario<A>, predicate: (A) -> Boolean): Boolean {
        var result = false
        scenario.onActivity { result = predicate(it) }
        return result
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 35000
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= deadline) fail(description)
            SystemClock.sleep(250)
        }
    }

    private fun capture(name: String) {
        instrumentation.waitForIdleSync()
        val image = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        val folder = File(requireNotNull(context.getExternalFilesDir(null)), "app005").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }
}

internal fun android.app.Instrumentation.selectSavedDevice(name: String) {
    val deadline = SystemClock.elapsedRealtime() + 35000
    val automation = uiAutomation
    val original = automation.serviceInfo
    automation.serviceInfo = automation.serviceInfo.apply {
        flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    }
    try {
        while (SystemClock.elapsedRealtime() < deadline) {
            val list = automation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByViewId("${targetContext.packageName}:id/rcViewSavedDev")
                ?.firstOrNull()
            var row = list?.findAccessibilityNodeInfosByText(name)?.firstOrNull()
            while (row != null && !row.isClickable) row = row.parent
            if (row?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) return
            SystemClock.sleep(250)
        }
        fail("Saved device picker did not open $name")
    } finally {
        automation.serviceInfo = original
    }
}
