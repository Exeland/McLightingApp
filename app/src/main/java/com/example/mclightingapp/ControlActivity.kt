package com.example.mclightingapp

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.webkit.*
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.mclightingapp.databinding.DialogControllerPasswordBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import com.example.mclightingapp.databinding.ActivityControlBinding
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import java.io.ByteArrayInputStream
import java.util.UUID

class ControlActivity : AppCompatActivity() {
    private lateinit var binding: ActivityControlBinding
    private var webBack: (() -> Unit)? = null
    private val backCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            webBack?.invoke() ?: finish()
        }
    }
    @Volatile private var webView: WebView? = null
    @Volatile private var webCamera: WebCameraDocument? = null
    private var cameraPermissionRequest: ((Boolean) -> Unit)? = null
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = cameraPermissionRequest
        cameraPermissionRequest = null
        request?.invoke(granted)
    }
    private lateinit var network: ControlNetworkController
    private var connection: ControlNetworkController.Connection? = null
    private lateinit var store: DeviceStore
    private lateinit var credentials: ControllerCredentials
    private lateinit var manager: ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val downloadPicker: androidx.activity.result.ActivityResultLauncher<Intent> = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        downloads.pickerResult(it.data?.data?.takeIf { _ -> it.resultCode == Activity.RESULT_OK })
    }
    private val downloads: WebDownloads by lazy {
        WebDownloads(scope, contentResolver, { downloadPicker.launch(it) }) {
            Toast.makeText(this, it, Toast.LENGTH_SHORT).show()
        }
    }
    private var operation: Job? = null
    private var dialog: AlertDialog? = null
    private var currentDevice: DevListItem? = null
    private var health = ConnectionHealth()
    private var diagnosticNetwork: LocalNetwork? = null
    private var attemptedRoute: ControllerRoute? = null
    private var lastFailure: Int? = null
    private val recovery = ReconnectState()
    private var retry: Job? = null
    private var foreground = false
    private var watchingNetwork = false
    private var observedRoute: ControllerRoute? = null
    private var lastSearchAt: Long? = null
    private var sessionCheck: Job? = null
    private var checkedHttpError = false
    private var connectingDevice = false
    private var legacyTransportFailures = 0
    private var recoveryAllowed = true
    @Volatile private var logoutView: WebView? = null
    @Volatile private var otaView: WebView? = null
    private var nativeOta: Job? = null
    private var firmwareCheck: Job? = null
    private var firmwareInfo: InstalledFirmware? = null
    private var firmwareReadFailure: Int? = null
    private var embeddedFirmware: EmbeddedFirmware? = null
    private var embeddedFirmwareDamaged = false
    private val otaInProgress get() = nativeOta?.isActive == true || webView?.let { it === otaView } == true

    private val networkObserver = object : ConnectivityManager.NetworkCallback() {
        private fun changed() = runOnUiThread {
            if (!foreground || !watchingNetwork) return@runOnUiThread
            val route = controllerRoute(manager)
            if (route == observedRoute) return@runOnUiThread
            observedRoute = route
            recovery.networkChanged()
            if (recovery.pending) {
                if (connectingDevice) stopConnection()
                scheduleRecovery(immediate = true)
            }
        }
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = changed()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
    }

    private var devicePickerOpen = false
    private var deviceToRestore: DevListItem? = null
    private val savedList = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        devicePickerOpen = false
        val device = it.data?.getSerializableExtra(SavedDeviceActivity.DEVICE_KEY) as? DevListItem
        val restored = deviceToRestore
        deviceToRestore = null
        if (it.resultCode == RESULT_OK && device != null) {
            openDevice(device, it.data?.getStringExtra(SavedDeviceActivity.AUTH_ACTION))
        } else if (restored != null) {
            openDevice(restored, explicit = false)
        }
    }

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(it.resultCode, it.data))
        fileCallback = null
    }
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DeviceStore(this)
        credentials = ControllerCredentials(this)
        manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        binding = ActivityControlBinding.inflate(layoutInflater)
        setContentView(binding.root)
        onBackPressedDispatcher.addCallback(this, backCallback)
        network = ControlNetworkController(manager) {
            connectionFailed(SessionFailure.ROUTE)
        }
        binding.idConnect.setOnClickListener { reconnect() }
        binding.connectionDetails.setOnClickListener { showDiagnostics() }
        binding.controllerMenu.setOnClickListener { anchor ->
            androidx.appcompat.widget.PopupMenu(this, anchor).apply {
                menu.add(R.string.devices).setOnMenuItemClickListener { openDeviceList(); true }
                menu.add(R.string.music_title).setOnMenuItemClickListener {
                    startActivity(Intent(this@ControlActivity, MusicLightingActivity::class.java))
                    true
                }
                if (currentDevice != null) {
                    menu.add(R.string.firmware_title).setOnMenuItemClickListener { showFirmware(); true }
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    menu.add(R.string.app_language).setOnMenuItemClickListener {
                        startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.parse("package:$packageName")))
                        true
                    }
                }
                menu.add(R.string.about_app).setOnMenuItemClickListener {
                    MaterialAlertDialogBuilder(this@ControlActivity)
                        .setTitle(R.string.about_app)
                        .setMessage(getString(R.string.about_app_details, getString(R.string.app_name), BuildConfig.VERSION_NAME))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    true
                }
                show()
            }
        }
        binding.connectionAction.setOnClickListener {
            if (currentDevice == null) openDeviceList() else reconnect()
        }
        showState(R.string.choose_device, R.string.choose_device_hint)
        devicePickerOpen = savedInstanceState?.getBoolean(DEVICE_PICKER_OPEN) == true
        @Suppress("DEPRECATION")
        val restored = savedInstanceState?.getSerializable(SESSION_DEVICE) as? DevListItem
        when {
            devicePickerOpen -> deviceToRestore = restored
            restored != null -> openDevice(restored, explicit = false)
            savedInstanceState == null -> openDeviceList()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(DEVICE_PICKER_OPEN, devicePickerOpen)
        outState.putSerializable(SESSION_DEVICE, currentDevice ?: deviceToRestore)
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        val route = controllerRoute(manager)
        if (route != observedRoute) recovery.networkChanged()
        observedRoute = route
        val request = controllerNetworkRequest()
        try {
            manager.registerNetworkCallback(request, networkObserver)
            watchingNetwork = true
        } catch (e: RuntimeException) {
            android.util.Log.w(ControlNetworkController.TAG, "Could not observe networks: ${e.javaClass.simpleName}")
        }
        scheduleRecovery(immediate = true)
        if (webView != null) verifyWebSession()
    }

    override fun onStop() {
        foreground = false
        webCamera?.stop(notify = true)
        retry?.cancel()
        retry = null
        sessionCheck?.cancel()
        if (watchingNetwork) {
            watchingNetwork = false
            manager.unregisterNetworkCallback(networkObserver)
        }
        if (connectingDevice || (recovery.pending && webView != null && !otaInProgress)) {
            if (canRecover()) recovery.request(recovery.blocked)
            stopConnection()
        }
        super.onStop()
    }

    private fun activeVpn(): Network? = activeControllerVpn(manager)

    private fun canRecover(): Boolean {
        val device = currentDevice ?: return false
        return recoveryAllowed && !otaInProgress && webView?.let { it === logoutView } != true &&
            (device.deviceId?.let(credentials::signedOut) != true)
    }

    private fun stopRecovery() {
        retry?.cancel()
        retry = null
        recovery.stop()
    }

    private fun scheduleRecovery(immediate: Boolean = false) {
        if (!recovery.pending || !foreground || !canRecover() || connectingDevice) return
        retry?.cancel()
        retry = null
        val route = controllerRoute(manager)
        if (!route.available && !recovery.blocked) {
            showState(R.string.waiting_wifi, state = ConnectionState.WIFI_UNAVAILABLE, terminal = true)
        }
        val wait = recovery.delayMillis(foreground, route.available, immediate) ?: return
        retry = scope.launch {
            delay(wait)
            retry = null
            if (!foreground || !canRecover() || connectingDevice) return@launch
            if (wait > 0) recovery.attempted()
            currentDevice?.let { openDevice(it, explicit = false, recovering = true) }
        }
    }

    private fun connectionFailed(failure: SessionFailure) {
        webCamera?.stop(notify = true)
        if (otaInProgress) {
            if (failure == SessionFailure.ROUTE) stopConnection()
            showFailure(failure)
            return
        }
        val retryable = failure == SessionFailure.NETWORK || failure == SessionFailure.TIMEOUT || failure == SessionFailure.ROUTE ||
            failure == SessionFailure.BUSY || (failure == SessionFailure.IDENTITY && currentDevice?.deviceId != null)
        val recover = retryable && canRecover()
        stopConnection()
        showFailure(failure)
        if (recover) {
            recovery.request()
            scheduleRecovery(immediate = attemptedRoute?.let { it != controllerRoute(manager) } == true)
        } else stopRecovery()
    }

    private fun controllerOrigin(device: DevListItem, route: ControllerRoute): HttpUrl? {
        val address = device.ip.trimStart('/')
        val debugEndpoint = BuildConfig.DEBUG && address == "10.0.2.2:8765"
        val ip = parseIpv4(if (debugEndpoint) "10.0.2.2" else address) ?: return null
        if (!route.allowsAddress(ip)) return null
        if (device.deviceId == null && route.local?.hosts?.contains(ip) != true) return null
        return HttpUrl.Builder().scheme("http").host(formatIpv4(ip))
            .port(if (debugEndpoint) 8765 else 80).build()
    }

    private suspend fun findController(device: DevListItem, route: ControlNetworkController.Connection): DevListItem? {
        val now = SystemClock.elapsedRealtime()
        if (lastSearchAt?.let { now - it < 60_000 } == true || !route.isCurrent()) return null
        lastSearchAt = now
        val local = route.local ?: return null
        val known = device.ip.trimStart('/')
        val preferred = priorityPhases(local.hosts, local.ip, null, store.devices().map { it.ip }, local.gateway)
            .flatten().filterNot { it == known }
        val excluded = preferred.toHashSet().apply { add(known) }
        val remaining = local.hosts.asSequence().filter { it != local.ip }.map(::formatIpv4)
            .filterNot { it in excluded }.take(256 - preferred.size).toList()
        val scanner = ScannerDevice(route.client)
        return try {
            withTimeoutOrNull(55_000) {
                val matches = mutableListOf<DevListItem>()
                scanner.scan(preferred + remaining, discoveryOnly = true) { found ->
                    if (found != null && found.deviceId == device.deviceId) matches.add(found)
                }
                matches.singleOrNull()?.copy(userName = device.userName, mac = device.mac)
            }
        } catch (e: ScannerDevice.ProbeException) {
            if (e.failure == ProbeFailure.BINDING) throw SessionException(SessionFailure.ROUTE)
            throw e
        }
    }

    private fun openDeviceList() {
        if (devicePickerOpen) return
        retry?.cancel()
        retry = null
        if (webView == null) {
            if (connectingDevice && canRecover()) recovery.request()
            stopConnection()
        }
        devicePickerOpen = true
        savedList.launch(Intent(this, SavedDeviceActivity::class.java))
    }

    private fun reconnect() {
        val current = currentDevice
        val updated = store.devices().firstOrNull {
            current?.sameDevice(it) == true ||
                current?.let { old -> old.deviceId == null && old.ip == it.ip } == true
        }
        val device = updated ?: current
        if (device == null) openDeviceList() else openDevice(device)
    }

    private fun openDevice(device: DevListItem, action: String? = null, explicit: Boolean = true,
        recovering: Boolean = false) {
        if (!recovering) {
            stopRecovery()
            lastSearchAt = null
            recoveryAllowed = action != SavedDeviceActivity.SIGN_OUT
        }
        stopConnection()
        health = ConnectionHealth()
        diagnosticNetwork = null
        lastFailure = null
        currentDevice = device
        ControllerUiState.selected.value = device
        binding.controllerName.text = device.userName ?: device.name
        val id = device.deviceId
        if (action == SavedDeviceActivity.SIGN_OUT && id != null) credentials.setSignedOut(id, true)
        if (!explicit && id != null && credentials.signedOut(id)) {
            showState(R.string.signed_out, R.string.signed_out_hint)
            return
        }
        showState(if (recovering) R.string.reconnecting else R.string.connecting, progress = true)
        connectingDevice = true
        runOperation {
            val route = withContext(Dispatchers.IO) { controllerRoute(manager) }
            attemptedRoute = route
            diagnosticNetwork = route.local
            val localConnection = network.connect(route)
            connection = localConnection
            withContext(Dispatchers.IO) { localConnection.verifySockets() }
            var origin = controllerOrigin(device, route)
            if (id == null) {
                showWeb(device, origin ?: throw SessionException(SessionFailure.IDENTITY), "")
                return@runOperation
            }
            fun makeSession(url: HttpUrl) = ControllerSession(url, id, localConnection.client, localConnection::isCurrent) {
                android.util.Log.d(ControlNetworkController.TAG, it)
            }.apply {
                onHttpCode = { code ->
                    runOnUiThread {
                        if (connection === localConnection) health.http(code, System.currentTimeMillis())
                    }
                }
            }
            if (action == SavedDeviceActivity.SIGN_OUT) {
                val url = origin ?: throw SessionException(SessionFailure.IDENTITY)
                withContext(Dispatchers.IO) { makeSession(url).logout() }
                stopWeb()
                releaseNetwork()
                showState(R.string.signed_out, R.string.signed_out_hint)
                return@runOperation
            }
            var selected = device
            var session = origin?.let(::makeSession)
            val active = try {
                val known = session ?: throw SessionException(SessionFailure.IDENTITY)
                withContext(Dispatchers.IO) { known.hasSession() }
            } catch (e: SessionException) {
                val wrongAddress = e.failure == SessionFailure.IDENTITY || e.failure == SessionFailure.REDIRECT
                val shouldSearch = wrongAddress ||
                    (e.failure in setOf(SessionFailure.NETWORK, SessionFailure.TIMEOUT) && recovery.canSearchAfterTimeout)
                if (action != null || !shouldSearch) throw e
                showState(R.string.reconnecting, progress = true)
                val found = findController(device, localConnection)
                    ?: throw if (wrongAddress) SessionException(SessionFailure.IDENTITY) else e
                val foundOrigin = controllerOrigin(found, route) ?: throw e
                val foundSession = makeSession(foundOrigin)
                val hasSession = withContext(Dispatchers.IO) { foundSession.hasSession() }
                selected = found
                currentDevice = found
                ControllerUiState.selected.value = found
                store.save(store.devices().withObservation(found, add = false))
                store.select(found)
                origin = foundOrigin
                session = foundSession
                hasSession
            }
            val verifiedOrigin = requireNotNull(origin)
            val verifiedSession = requireNotNull(session)
            if (!active) lastFailure = R.string.awaiting_auth
            val networkKey = networkKey(route)
            if (action == SavedDeviceActivity.CHANGE_PASSWORD) {
                promptPassword(selected, verifiedOrigin, verifiedSession, networkKey, rememberInitially = true, replacing = true)
            } else if (active) {
                credentials.setSignedOut(id, false)
                showWeb(selected, verifiedOrigin, "index.html", verifiedSession.reportsWebStatus)
            } else {
                val rejected = credentials.rejected(id)
                val saved = if (credentials.enabled(id) && !rejected) withContext(Dispatchers.IO) {
                    try {
                        credentials.read(id)
                    } catch (_: Exception) {
                        null
                    }
                } else null
                if (saved == null) {
                    promptPassword(selected, verifiedOrigin, verifiedSession, networkKey,
                        rememberInitially = rejected, rejected = rejected)
                } else {
                    authenticate(selected, verifiedOrigin, verifiedSession, networkKey, saved.password, remember = false, automatic = true)
                }
            }
        }
    }

    private fun promptPassword(device: DevListItem, origin: HttpUrl, session: ControllerSession,
        networkKey: String, rememberInitially: Boolean = false, rejected: Boolean = false, replacing: Boolean = false) {
        stopRecovery()
        if (rejected) lastFailure = R.string.password_rejected
        showAuthState(rejected)
        val form = DialogControllerPasswordBinding.inflate(layoutInflater)
        val input = form.controllerPassword
        input.transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        if (Build.VERSION.SDK_INT >= 26) input.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        form.passwordLayout.setEndIconContentDescription(R.string.password_visibility)
        form.passwordLayout.findViewById<android.view.View>(com.google.android.material.R.id.text_input_end_icon)
            ?.minimumHeight = resources.getDimensionPixelSize(R.dimen.touch_target)
        form.rememberPassword.isEnabled = Build.VERSION.SDK_INT >= 23
        form.rememberPassword.isChecked = form.rememberPassword.isEnabled && rememberInitially
        form.passwordMessage.setText(if (rejected) R.string.password_rejected else R.string.password_hint)
        if (rejected) form.passwordMessage.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.error))
        dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.authorization)
            .setView(form.root)
            .setNegativeButton(R.string.action_cancel) { _, _ -> cancelSignIn() }
            .setPositiveButton(R.string.sign_in, null)
            .create().apply {
                setOnCancelListener { cancelSignIn() }
                setOnDismissListener {
                    input.text?.clear()
                    if (dialog === this) dialog = null
                }
                show()
                sizeDialogActions(this)
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val password = input.text.toString()
                    if (!validControllerPassword(password)) {
                        form.passwordLayout.error = getString(R.string.password_invalid)
                        return@setOnClickListener
                    }
                    val save = form.rememberPassword.isChecked
                    dismiss()
                    runOperation {
                        authenticate(device, origin, session, networkKey, password, save, automatic = false, replacing = replacing)
                    }
                }
            }
    }

    private fun showAuthState(rejected: Boolean = false) {
        showState(R.string.awaiting_auth, state = if (rejected) ConnectionState.AUTH_FAILED else ConnectionState.AUTH_REQUIRED)
        binding.connectionPanel.isVisible = false
    }

    private fun cancelSignIn() {
        stopConnection()
        showState(R.string.awaiting_auth, state = ConnectionState.AUTH_REQUIRED)
    }

    private suspend fun authenticate(device: DevListItem, origin: HttpUrl, session: ControllerSession,
        networkKey: String, password: String, remember: Boolean, automatic: Boolean, replacing: Boolean = false) {
        connectingDevice = true
        showState(R.string.signing_in, progress = true)
        val id = requireNotNull(device.deviceId)
        try {
            withContext(Dispatchers.IO) { session.login(password) }
        } catch (e: SessionException) {
            if (e.failure != SessionFailure.PASSWORD) throw e
            if (automatic) credentials.setRejected(id, true)
            promptPassword(device, origin, session, networkKey, rememberInitially = automatic || remember,
                rejected = true, replacing = replacing)
            return
        }
        if (remember) {
            val saved = withContext(Dispatchers.IO) {
                try {
                    credentials.save(id, password, networkKey)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (saved) credentials.setRejected(id, false)
            else Toast.makeText(this, R.string.credentials_failed, Toast.LENGTH_LONG).show()
        }
        if (replacing && !remember) credentials.removePassword(id)
        credentials.setSignedOut(id, false)
        showWeb(device, origin, "index.html", session.reportsWebStatus)
    }

    private fun runOperation(block: suspend () -> Unit) {
        operation?.cancel()
        operation = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: SessionException) {
                android.util.Log.w(ControlNetworkController.TAG, "Connection stopped: ${e.failure}")
                connectionFailed(e.failure)
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                android.util.Log.w(ControlNetworkController.TAG, "Could not open controller: ${e.javaClass.simpleName}")
                connectionFailed(SessionFailure.ROUTE)
            } finally {
                if (operation === coroutineContext.job) connectingDevice = false
            }
        }
        operation?.start()
    }

    private fun networkKey(route: ControllerRoute): String {
        val boot = if (Build.VERSION.SDK_INT >= 24) Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) else -1
        val attachment = if (boot >= 0) boot.toString() else processToken
        val local = route.local ?: return "$attachment:vpn:${route.vpn}"
        return "$attachment:${local.network}:${local.gateway}:${local.prefix}"
    }

    private fun showWeb(device: DevListItem, origin: HttpUrl, path: String, reportsStatus: Boolean = false) {
        val route = connection ?: throw SessionException(SessionFailure.ROUTE)
        if (!route.isCurrent()) throw SessionException(SessionFailure.ROUTE)
        stopWeb()
        showState(if (recovery.pending) R.string.reconnecting else R.string.connecting, progress = true)
        val view = WebView(this)
        webView = view
        configureWebView(view, device, origin, route, reportsStatus)
        binding.webContainer.addView(view, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        android.util.Log.i(ControlNetworkController.TAG, "WebView created after binding to ${route.route.socketNetwork}")
        view.loadUrl(origin.newBuilder().addPathSegment(path).build().toString())
    }

    private fun stopWeb() {
        firmwareCheck?.cancel()
        firmwareCheck = null
        firmwareInfo = null
        firmwareReadFailure = null
        webBack = null
        downloads.reset()
        closeWebCamera()
        sessionCheck?.cancel()
        sessionCheck = null
        legacyTransportFailures = 0
        checkedHttpError = false
        val view = webView ?: return
        webView = null
        otaView = null
        logoutView = null
        ControllerUiState.connected.value = null
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        view.stopLoading()
        binding.webContainer.removeView(view)
        view.destroy()
    }

    private fun releaseNetwork() {
        connection = null
        network.close()
    }

    private fun stopConnection() {
        connectingDevice = false
        operation?.cancel()
        operation = null
        dialog?.dismiss()
        dialog = null
        stopWeb()
        releaseNetwork()
    }

    private fun configureWebView(browser: WebView, device: DevListItem, origin: HttpUrl,
        route: ControlNetworkController.Connection, reportsStatus: Boolean) {
        fun allowed(url: String?): Boolean {
            if (webView !== browser || !route.isBound()) return false
            val actual = HttpUrl.parse(url.orEmpty()) ?: return false
            return actual.scheme() == origin.scheme() && actual.host() == origin.host() &&
                actual.port() == origin.port() && actual.username().isEmpty() && actual.password().isEmpty()
        }

        val backScript = assets.open("web_back.js").bufferedReader().use { it.readText() }
        var backPending = false
        var navigationRevision = 0
        fun goBackInHistory() {
            val history = browser.copyBackForwardList()
            val offset = if (browser.canGoBack()) {
                controllerBackOffset(history.currentIndex, { history.getItemAtIndex(it)?.url }, { allowed(it) })
            } else null
            when (offset) {
                null -> finish()
                -1 -> browser.goBack()
                else -> browser.goBackOrForward(offset)
            }
        }
        webBack = back@{
            if (backPending || webView !== browser) return@back
            val url = browser.url
            if (url == null || !allowed(url)) {
                finish()
                return@back
            }
            val revision = navigationRevision
            val index = browser.copyBackForwardList().currentIndex
            backPending = true
            val expected = org.json.JSONObject.quote(url)
            browser.evaluateJavascript("($backScript)($expected)") { handled ->
                backPending = false
                if (handled == "false" && foreground && webView === browser && allowed(url) &&
                    revision == navigationRevision && browser.url == url &&
                    browser.copyBackForwardList().currentIndex == index
                ) goBackInHistory()
            }
        }

        var firmwareChecked = false
        var documentToken: String? = null
        var downloadToken: String? = null
        var attachmentNavigation: Pair<String, Long>? = null
        fun receiveDownload(message: String, token: String) {
            downloads.receive(message, token, { allowed(it) },
                { downloadToken == token && allowed(browser.url) && route.isCurrent() },
                route.client, browser.settings.userAgentString)
        }
        browser.setDownloadListener { url, _, _, _, _ ->
            val navigation = attachmentNavigation
            attachmentNavigation = null
            val token = downloadToken
            if (token != null && url != null && navigation?.first == url &&
                SystemClock.elapsedRealtime() - navigation.second <= 10000) {
                receiveDownload(org.json.JSONObject().put("token", token).put("url", url).toString(), token)
            }
        }
        val hasListener = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val nativeStatus = hasListener && reportsStatus
        val cameraSupported = hasListener && device.deviceId != null
        if (hasListener) {
            val originRule = "${origin.scheme()}://${origin.host()}:${origin.port()}"
            WebViewCompat.addWebMessageListener(browser, "McLightingDownload", setOf(originRule)) {
                view, message, sourceOrigin, mainFrame, _ ->
                if (!mainFrame || view !== browser || !allowed(sourceOrigin.toString())) return@addWebMessageListener
                val token = downloadToken ?: return@addWebMessageListener
                receiveDownload(message.data.orEmpty(), token)
            }
            WebViewCompat.addWebMessageListener(browser, "McLightingConnection", setOf(originRule)) {
                view, message, sourceOrigin, mainFrame, _ ->
                if (!mainFrame || view !== webView || !allowed(sourceOrigin.toString())) return@addWebMessageListener
                val token = documentToken ?: return@addWebMessageListener
                val event = WebConnectionEvent.parse(message.data.orEmpty(), token) ?: return@addWebMessageListener
                acceptWebEvent(event)
            }
            if (cameraSupported) {
                WebViewCompat.addWebMessageListener(browser, "McLightingCamera", setOf(originRule)) {
                    view, message, sourceOrigin, mainFrame, reply ->
                    if (!mainFrame || view !== webView || !allowed(sourceOrigin.toString()) ||
                        HttpUrl.parse(view.url.orEmpty())?.encodedPath() != "/ledmap.html"
                    ) return@addWebMessageListener
                    val camera = webCamera ?: return@addWebMessageListener
                    val command = CameraCommand.parse(message.data.orEmpty(), camera.token) ?: return@addWebMessageListener
                    camera.receive(command, reply)
                }
            }
        }
        val legacyObserver = if (hasListener && !nativeStatus)
            assets.open("legacy_connection_status.js").bufferedReader().use { it.readText() } else ""
        browser.settings.apply {
            userAgentString = controllerUserAgent(
                WebSettings.getDefaultUserAgent(this@ControlActivity),
                nativeLogout = device.deviceId != null,
                nativeStatus = nativeStatus
            )
            javaScriptEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        browser.webViewClient = object : WebViewClient() {
            private var sessionError = false

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String?): Boolean = !allowed(url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (!allowed(url)) return true
                if (request.isForMainFrame) {
                    attachmentNavigation = if (request.hasGesture() && request.method == "GET")
                        url to SystemClock.elapsedRealtime() else null
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (!route.isCurrent()) return cameraResponse(403)
                val url = request.url
                if (url.host?.trimEnd('.').equals(CAMERA_ASSET_HOST, ignoreCase = true)) {
                    if (view !== webView || !route.isBound()) return cameraResponse(403)
                    return webCamera?.intercept(request) ?: cameraResponse(403)
                }
                if (!allowed(url.toString())) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }
                val resource = when {
                    request.isForMainFrame -> "document"
                    url.path?.endsWith(".js") == true -> "script"
                    else -> "subresource"
                }
                android.util.Log.d(ControlNetworkController.TAG, "WebView $resource ${request.method} on ${route.route.socketNetwork}")
                if (request.method == "POST" && url.path == "/run" && url.getQueryParameter("cmd") == "logout" &&
                    view === webView) {
                    logoutView = view
                    runOnUiThread {
                        if (view !== webView) return@runOnUiThread
                        recoveryAllowed = false
                        device.deviceId?.let { credentials.setSignedOut(it, true) }
                        stopRecovery()
                    }
                }
                if (request.method == "POST" && url.path == "/run" && url.getQueryParameter("cmd") == "ota" &&
                    view === webView) otaView = view
                return null
            }

            @Suppress("DEPRECATION")
            override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? =
                if (!route.isCurrent() || Uri.parse(url).host?.trimEnd('.').equals(CAMERA_ASSET_HOST, ignoreCase = true))
                    cameraResponse(403) else super.shouldInterceptRequest(view, url)

            override fun onPageStarted(view: WebView, url: String?, icon: android.graphics.Bitmap?) {
                if (view !== webView) return
                navigationRevision++
                downloadToken = null
                attachmentNavigation = null
                downloads.reset()
                closeWebCamera()
                if (otaView === view && !route.isBound()) return
                if (otaView === view && HttpUrl.parse(url.orEmpty())?.encodedPath() != "/upgrade.html") otaView = null
                documentToken = null
                if (!allowed(url)) {
                    stopRecovery()
                    stopConnection()
                    showFailure(SessionFailure.REDIRECT)
                } else {
                    sessionError = false
                    health.nativeState(ConnectionState.CONNECTING)
                    renderHealth()
                }
            }

            @Suppress("DEPRECATION")
            override fun onReceivedError(view: WebView, code: Int, description: String?, url: String?) {
                if (view !== webView) return
                sessionError = true
                connectionFailed(if (code == ERROR_TIMEOUT) SessionFailure.TIMEOUT else SessionFailure.NETWORK)
                android.util.Log.w(ControlNetworkController.TAG, "WebView main frame network error $code")
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (view !== webView) return
                if (request.isForMainFrame) {
                    sessionError = true
                    connectionFailed(if (error.errorCode == ERROR_TIMEOUT) SessionFailure.TIMEOUT else SessionFailure.NETWORK)
                }
                android.util.Log.w(ControlNetworkController.TAG,
                    "WebView network error ${error.errorCode}, mainFrame=${request.isForMainFrame}")
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (view !== webView) return
                if (request.isForMainFrame) {
                    sessionError = true
                    health.http(response.statusCode, System.currentTimeMillis())
                    if (response.statusCode in listOf(401, 403)) {
                        lastFailure = R.string.awaiting_auth
                        showState(R.string.awaiting_auth, state = ConnectionState.AUTH_REQUIRED, terminal = true)
                        verifyWebSession()
                    } else if (response.statusCode in 500..599) {
                        connectionFailed(SessionFailure.NETWORK)
                    } else showFailure(SessionFailure.PROTOCOL)
                }
                android.util.Log.w(ControlNetworkController.TAG,
                    "WebView HTTP ${response.statusCode}, mainFrame=${request.isForMainFrame}")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!sessionError && documentToken == null && view.url == url && allowed(url)) {
                    android.util.Log.i(ControlNetworkController.TAG, "WebView document loaded on ${route.route.socketNetwork}")
                    store.select(store.devices().firstOrNull { it.sameDevice(device) } ?: device)
                    val page = HttpUrl.parse(url.orEmpty())?.encodedPath()
                    if (page == "/login.html" && device.deviceId != null && canRecover()) {
                        showState(R.string.awaiting_auth, state = ConnectionState.AUTH_REQUIRED, terminal = true)
                        verifyWebSession()
                        return
                    }
                    stopRecovery()
                    health.nativeState(if (page == "/login.html") ConnectionState.AUTH_REQUIRED else ConnectionState.CONNECTED)
                    renderHealth()
                    binding.connectionPanel.isVisible = false
                    if (page != "/login.html" && !firmwareChecked && device.deviceId != null) {
                        firmwareChecked = true
                        firmwareCheck = scope.launch { refreshFirmware(device, route, origin) }
                    }
                    if (page != "/login.html" && downloadToken == null) {
                        val token = UUID.randomUUID().toString()
                        downloadToken = token
                        if (hasListener) {
                            val script = assets.open("web_download.js").bufferedReader().use { it.readText() }
                            val expected = org.json.JSONObject.quote(url)
                            view.evaluateJavascript("if (location.href === $expected) ($script)('$token', ${WebDownloads.MAX_BYTES})", null)
                        }
                    }
                    if (cameraSupported && page == "/ledmap.html" && webCamera == null) {
                        val camera = WebCameraDocument(
                            this@ControlActivity, origin.toString().removeSuffix("/"), UUID.randomUUID().toString(),
                            rotation = { view.display?.rotation },
                            eligible = { foreground && view === webView && route.isCurrent() },
                            requestPermission = ::requestCameraPermission
                        )
                        webCamera = camera
                        val script = assets.open("native_camera_adapter.js").bufferedReader().use { it.readText() }
                        view.evaluateJavascript("($script)('${camera.token}')", null)
                    }
                    if (hasListener && page != "/login.html" && (nativeStatus || page == "/modes.html")) {
                        val token = UUID.randomUUID().toString()
                        documentToken = token
                        view.evaluateJavascript(
                            "window.McLightingConnectionToken = '$token';" +
                                if (nativeStatus) "window.dispatchEvent(new Event('mclighting-native-status-ready'));"
                                else legacyObserver, null
                        )
                    }
                }
            }
        }

        browser.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams): Boolean {
                if (view !== webView || !route.isBound()) return false
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                filePicker.launch(Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                })
                return true
            }
        }
    }

    private fun closeWebCamera() {
        val camera = webCamera
        webCamera = null
        camera?.close()
    }

    private fun requestCameraPermission(result: (Boolean) -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            result(true)
        } else if (cameraPermissionRequest != null) {
            result(false)
        } else {
            cameraPermissionRequest = result
            try {
                cameraPermission.launch(Manifest.permission.CAMERA)
            } catch (_: IllegalStateException) {
                cameraPermissionRequest = null
                result(false)
            }
        }
    }

    private fun showState(title: Int, hint: Int? = null, progress: Boolean = false,
        state: ConnectionState = if (progress) ConnectionState.CONNECTING else ConnectionState.DISCONNECTED,
        terminal: Boolean = false) {
        health.nativeState(state, terminal)
        renderHealth()
        binding.connectionTitle.isVisible = true
        binding.connectionTitle.setText(title)
        binding.connectionHint.isVisible = hint != null
        hint?.let(binding.connectionHint::setText)
        binding.connectionProgress.isVisible = progress
        binding.connectionAction.isVisible = !progress
        binding.connectionAction.setText(if (currentDevice == null) R.string.devices else R.string.connect)
        binding.connectionPanel.isVisible = true
    }

    private fun showFailure(failure: SessionFailure) {
        val (title, hint) = when (failure) {
            SessionFailure.NETWORK -> R.string.issue_network to
                if (activeVpn() != null) R.string.issue_vpn_hint else R.string.issue_network_hint
            SessionFailure.TIMEOUT -> R.string.issue_timeout to
                if (activeVpn() != null) R.string.issue_vpn_hint else R.string.issue_network_hint
            SessionFailure.ROUTE -> {
                val vpn = activeVpn() != null
                if (vpn) R.string.issue_network to R.string.issue_vpn_hint
                else R.string.issue_route to R.string.issue_route_hint
            }
            SessionFailure.IDENTITY -> R.string.issue_identity to R.string.issue_identity_hint
            SessionFailure.REDIRECT -> R.string.issue_redirect to R.string.issue_redirect_hint
            SessionFailure.BUSY -> R.string.issue_busy to R.string.issue_busy_hint
            SessionFailure.PROTOCOL -> R.string.issue_protocol to R.string.issue_protocol_hint
            SessionFailure.PASSWORD -> R.string.auth_error to R.string.password_rejected
        }
        val state = when (failure) {
            SessionFailure.ROUTE -> if (diagnosticNetwork == null && activeVpn() == null)
                ConnectionState.WIFI_UNAVAILABLE else ConnectionState.NETWORK_BLOCKED
            SessionFailure.NETWORK, SessionFailure.TIMEOUT -> ConnectionState.DEVICE_UNREACHABLE
            SessionFailure.PASSWORD -> ConnectionState.AUTH_FAILED
            SessionFailure.REDIRECT, SessionFailure.IDENTITY, SessionFailure.BUSY, SessionFailure.PROTOCOL ->
                ConnectionState.DEVICE_ERROR
        }
        lastFailure = title
        showState(title, hint, state = state, terminal = true)
    }

    private fun acceptWebEvent(event: WebConnectionEvent) {
        if (!health.web(event, System.currentTimeMillis())) return
        if (event.outcome == WebConnectionOutcome.COMMAND_FAILED) {
            Toast.makeText(this, R.string.connection_command_failed, Toast.LENGTH_SHORT).show()
            return
        }
        if (event.outcome == WebConnectionOutcome.OK) {
            legacyTransportFailures = 0
            checkedHttpError = false
        } else {
            if (event.outcome != WebConnectionOutcome.TRANSPORT) legacyTransportFailures = 0
            lastFailure = statusLabel(health.state)
        }
        renderHealth()
        when (event.outcome) {
            WebConnectionOutcome.TRANSPORT -> {
                if (currentDevice?.deviceId != null) verifyWebSession()
                else if (++legacyTransportFailures >= 2) connectionFailed(SessionFailure.NETWORK)
            }
            WebConnectionOutcome.AUTH_REQUIRED, WebConnectionOutcome.AUTH_FAILED -> verifyWebSession()
            WebConnectionOutcome.HTTP_ERROR -> {
                if (event.httpCode in listOf(401, 403, 404) && !checkedHttpError && foreground && canRecover()) {
                    checkedHttpError = true
                    verifyWebSession()
                }
            }
            else -> Unit
        }
    }

    private fun verifyWebSession() {
        val device = currentDevice ?: return
        val id = device.deviceId ?: return
        val view = webView ?: return
        val route = connection ?: return
        val origin = controllerOrigin(device, route.route) ?: return
        if (!foreground || !canRecover() || sessionCheck?.isActive == true) return
        sessionCheck = scope.launch {
            val hasSession = try {
                val session = ControllerSession(origin, id, route.client, route::isCurrent)
                withContext(Dispatchers.IO) { session.hasSession() }
            } catch (e: SessionException) {
                if (webView === view && foreground && canRecover()) {
                    connectionFailed(if (e.failure == SessionFailure.REDIRECT) SessionFailure.IDENTITY else e.failure)
                }
                return@launch
            }
            if (!hasSession && webView === view && foreground && canRecover()) {
                stopConnection()
                lastFailure = R.string.awaiting_auth
                showState(R.string.awaiting_auth, state = ConnectionState.AUTH_REQUIRED, terminal = true)
                recovery.request()
                scheduleRecovery()
            }
        }
    }

    private fun statusLabel(state: ConnectionState): Int = when (state) {
        ConnectionState.DISCONNECTED -> R.string.state_disconnected
        ConnectionState.CONNECTING -> R.string.connecting
        ConnectionState.CONNECTED -> R.string.connected
        ConnectionState.WIFI_UNAVAILABLE -> R.string.state_wifi_unavailable
        ConnectionState.NETWORK_BLOCKED -> R.string.state_network_blocked
        ConnectionState.DEVICE_UNREACHABLE -> R.string.state_device_unreachable
        ConnectionState.AUTH_REQUIRED -> R.string.awaiting_auth
        ConnectionState.AUTH_FAILED -> R.string.auth_error
        ConnectionState.DEGRADED -> R.string.state_degraded
        ConnectionState.DEVICE_ERROR -> R.string.state_device_error
    }

    private fun renderHealth() {
        val state = health.state
        ControllerUiState.connected.value = currentDevice.takeIf { state == ConnectionState.CONNECTED }
        val colorRes = when (state) {
            ConnectionState.CONNECTED -> R.color.accent
            ConnectionState.DISCONNECTED, ConnectionState.CONNECTING -> R.color.muted
            ConnectionState.DEGRADED, ConnectionState.AUTH_REQUIRED -> R.color.connection_warning
            else -> R.color.error
        }
        val color = androidx.core.content.ContextCompat.getColor(this, colorRes)
        val iconRes = when (state) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING -> R.drawable.exeland_status_dot
            ConnectionState.DISCONNECTED -> R.drawable.connection_status_idle
            else -> R.drawable.connection_status_warning
        }
        val icon = androidx.core.content.ContextCompat.getDrawable(this, iconRes)?.mutate()
        icon?.setTint(color)
        binding.connectionStatus.setText(statusLabel(state))
        binding.connectionStatus.setTextColor(color)
        binding.connectionStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        binding.connectionStatus.compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.gap_small)
    }

    private fun firmwareSession(
        device: DevListItem, route: ControlNetworkController.Connection, origin: HttpUrl
    ) = ControllerSession(origin, checkNotNull(device.deviceId), route.client, route::isCurrent)

    private suspend fun loadEmbeddedFirmware() = withContext(Dispatchers.IO) {
        try {
            EmbeddedFirmware.read(assets::open)?.also { it.verifiedImage(assets::open) } to false
        } catch (_: Exception) {
            null to true
        }
    }

    private suspend fun refreshFirmware(
        device: DevListItem, route: ControlNetworkController.Connection, origin: HttpUrl
    ) {
        val embedded = loadEmbeddedFirmware()
        var failure: Int? = null
        val installed = try {
            if (device.deviceId == null) {
                failure = R.string.firmware_device_unknown
                null
            } else firmwareSession(device, route, origin).firmwareInfo()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SessionException) {
            failure = when (error.failure) {
                SessionFailure.PASSWORD -> R.string.firmware_sign_in
                SessionFailure.IDENTITY, SessionFailure.REDIRECT -> R.string.firmware_identity_unverified
                SessionFailure.NETWORK, SessionFailure.TIMEOUT, SessionFailure.ROUTE -> R.string.firmware_connection_unavailable
                SessionFailure.BUSY -> R.string.firmware_controller_busy
                else -> R.string.firmware_info_invalid
            }
            null
        } catch (_: RuntimeException) {
            failure = R.string.firmware_info_invalid
            null
        }
        if (connection !== route || currentDevice?.sameDevice(device) != true) return
        embeddedFirmware = embedded.first
        embeddedFirmwareDamaged = embedded.second
        firmwareInfo = installed
        firmwareReadFailure = failure
    }

    private fun showFirmware() {
        val device = currentDevice
        val route = connection
        val origin = if (device != null && route != null) controllerOrigin(device, route.route) else null
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.firmware_title)
            .setMessage(R.string.firmware_checking)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.firmware_update, null)
            .show()
        val update = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        update.isVisible = false
        scope.launch {
            if (device != null && route != null && origin != null) {
                refreshFirmware(device, route, origin)
            } else {
                val embedded = loadEmbeddedFirmware()
                embeddedFirmware = embedded.first
                embeddedFirmwareDamaged = embedded.second
            }
            if (!dialog.isShowing) return@launch
            val firmware = embeddedFirmware
            val installed = firmwareInfo
            val status = firmware?.status(installed)
            val summary = when {
                embeddedFirmwareDamaged -> R.string.firmware_damaged
                firmware == null -> R.string.firmware_missing
                status == FirmwareStatus.CURRENT -> R.string.firmware_current
                status == FirmwareStatus.NEWER -> R.string.firmware_newer
                status == FirmwareStatus.INCOMPATIBLE -> R.string.firmware_incompatible
                status == FirmwareStatus.DIFFERENT_BUILD -> R.string.firmware_different_build
                firmwareReadFailure != null -> checkNotNull(firmwareReadFailure)
                route == null -> R.string.firmware_connection_unavailable
                status == FirmwareStatus.UPDATE -> R.string.firmware_available
                status == FirmwareStatus.LEGACY_CONFIRM -> R.string.firmware_legacy_available
                status == FirmwareStatus.HARDWARE_UNKNOWN -> R.string.firmware_hardware_unknown
                status == FirmwareStatus.API_UNSUPPORTED -> R.string.firmware_api_unsupported
                status == FirmwareStatus.SDK_UNSUPPORTED -> R.string.firmware_sdk_unsupported
                else -> R.string.firmware_unknown
            }
            val updateAvailable = status == FirmwareStatus.UPDATE || status == FirmwareStatus.LEGACY_CONFIRM
            val ready = device != null && route != null && origin != null && firmware != null &&
                updateAvailable && canStartFirmware(device, route)
            dialog.setMessage(listOf(
                getString(R.string.firmware_installed, firmwareInfo?.version ?: getString(R.string.firmware_undefined)),
                getString(R.string.firmware_bundled, firmware?.version ?: getString(R.string.firmware_undefined)),
                getString(summary),
                if (updateAvailable && !ready) getString(R.string.firmware_open_home) else null
            ).filterNotNull().joinToString("\n"))
            if (!ready) return@launch
            update.isVisible = true
            update.setOnClickListener {
                dialog.dismiss()
                confirmFirmware(device!!, route!!, origin!!, firmware!!,
                    installed.takeIf { status == FirmwareStatus.LEGACY_CONFIRM })
            }
        }
    }

    private fun confirmFirmware(
        device: DevListItem, route: ControlNetworkController.Connection, origin: HttpUrl,
        firmware: EmbeddedFirmware, legacy: InstalledFirmware?
    ) {
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val inset = resources.getDimensionPixelSize(R.dimen.screen_padding)
            setPadding(inset, inset, inset, 0)
            addView(android.widget.TextView(context).apply {
                text = getString(R.string.firmware_confirm_device, firmware.version,
                    device.userName ?: device.name, device.deviceId)
            })
        }
        val checked = if (legacy == null) null else
            com.google.android.material.checkbox.MaterialCheckBox(this).apply {
                setText(R.string.firmware_legacy_confirm)
                content.addView(this)
            }
        val confirmation = MaterialAlertDialogBuilder(this).setTitle(R.string.firmware_title)
            .setView(android.widget.ScrollView(this).apply { addView(content) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.firmware_update) { _, _ ->
                if (checked?.isChecked != false) startFirmware(device, route, origin, firmware, legacy)
            }.show()
        if (checked != null) {
            val button = confirmation.getButton(AlertDialog.BUTTON_POSITIVE)
            button.isEnabled = false
            checked.setOnCheckedChangeListener { _, selected -> button.isEnabled = selected }
        }
    }

    private fun canStartFirmware(device: DevListItem, route: ControlNetworkController.Connection): Boolean {
        val page = HttpUrl.parse(webView?.url.orEmpty())?.encodedPath()
        return foreground && !otaInProgress && !connectingDevice && operation?.isActive != true &&
            !recovery.pending && connection === route && route.isCurrent() &&
            currentDevice?.sameDevice(device) == true && device.deviceId != null &&
            page == "/modes.html" && logoutView == null
    }

    private fun startFirmware(
        device: DevListItem, route: ControlNetworkController.Connection, origin: HttpUrl,
        firmware: EmbeddedFirmware, legacy: InstalledFirmware?
    ) {
        if (!canStartFirmware(device, route)) {
            Toast.makeText(this, R.string.firmware_open_home, Toast.LENGTH_LONG).show()
            return
        }
        val browser = checkNotNull(webView)
        val progress = MaterialAlertDialogBuilder(this).setTitle(R.string.firmware_title)
            .setMessage(R.string.firmware_checking).setCancelable(false).show()
        nativeOta = scope.launch(start = CoroutineStart.LAZY) {
            val session = firmwareSession(device, route, origin)
            val image = firmwareProbe { withContext(Dispatchers.IO) { firmware.verifiedImage(assets::open) } }
            if (image == null) {
                progress.dismiss()
                if (foreground) showFirmwareResult(R.string.firmware_damaged)
                return@launch
            }
            var sending = true
            val reply = firmwareProbe {
                session.uploadFirmware(firmware, image, canSend = {
                    val permitted = foreground && webView === browser && otaView !== browser && logoutView !== browser &&
                        HttpUrl.parse(browser.url.orEmpty())?.encodedPath() == "/modes.html" && route.isCurrent()
                    if (permitted) {
                        stopRecovery()
                        sessionCheck?.cancel()
                        progress.setMessage(getString(R.string.firmware_sending, 0))
                    }
                    permitted
                }, legacyConsent = legacy) { percent ->
                    runOnUiThread {
                        if (sending && progress.isShowing) progress.setMessage(
                            if (percent == 100) getString(R.string.firmware_validating)
                            else getString(R.string.firmware_sending, percent)
                        )
                    }
                }
            }
            if (reply == ControllerSession.OtaReply.BLOCKED) {
                progress.dismiss()
                if (foreground) showFirmwareResult(R.string.firmware_preflight_failed)
                return@launch
            }
            sending = false
            progress.setMessage(getString(when (reply) {
                ControllerSession.OtaReply.REBOOTING -> R.string.firmware_rebooting
                ControllerSession.OtaReply.MANUAL_REBOOT -> R.string.firmware_manual_reboot
                else -> R.string.firmware_transfer_unknown
            }))
            var target = device
            var scanned = false
            val began = SystemClock.elapsedRealtime()
            val confirmed = awaitFirmwareBoot(firmware, read = read@{
                val live = firmwareRecoveryRoute(route.local) ?: return@read null
                val endpoint = controllerOrigin(target, live.route) ?: return@read null
                val found = firmwareProbe { firmwareSession(target, live, endpoint).discoveryFirmware() }
                if (found != null || scanned || SystemClock.elapsedRealtime() - began < 20_000)
                    return@read found
                scanned = true
                val relocated = findController(device, live) ?: return@read null
                val address = controllerOrigin(relocated, live.route) ?: return@read null
                target = relocated
                firmwareSession(relocated, live, address).discoveryFirmware()
            })
            progress.dismiss()
            nativeOta = null
            if (foreground) {
                openDevice(target, explicit = false)
                showFirmwareResult(if (confirmed) R.string.firmware_verified else R.string.firmware_unconfirmed)
            } else {
                stopConnection()
                recovery.request()
            }
        }.also { it.start() }
    }

    private fun firmwareRecoveryRoute(previous: LocalNetwork?): ControlNetworkController.Connection? {
        connection?.takeIf { it.isCurrent() }?.let { return it }
        val route = controllerRoute(manager)
        val selected = route.local
        if (!route.available || selected?.hosts != previous?.hosts ||
            selected?.gateway != previous?.gateway || selected?.label != previous?.label) return null
        releaseNetwork()
        return network.connect(route).also { connection = it }
    }

    private fun showFirmwareResult(message: Int) {
        MaterialAlertDialogBuilder(this).setTitle(R.string.firmware_title).setMessage(message)
            .setPositiveButton(R.string.action_ok, null).show()
    }

    private fun showDiagnostics() {
        val none = getString(R.string.diagnostic_unavailable)
        val address = currentDevice?.ip?.trimStart('/')?.substringBefore(':')
            ?.let(::parseIpv4)?.let(::formatIpv4) ?: none
        val selected = diagnosticNetwork?.let {
            getString(R.string.diagnostic_network_value,
                getString(if (it.label == "Wi-Fi") R.string.network_wifi else R.string.network_ethernet),
                formatIpv4(it.ip), it.prefix)
        } ?: none
        val bound = getString(if (connection?.isBound() == true) R.string.diagnostic_bound else R.string.diagnostic_unbound)
        val locale = androidx.core.os.ConfigurationCompat.getLocales(resources.configuration)[0]
            ?: java.util.Locale.getDefault()
        val dateFormat = java.text.DateFormat.getDateTimeInstance(
            java.text.DateFormat.DEFAULT, java.text.DateFormat.DEFAULT, locale
        )
        val success = health.lastSuccessAt?.let { dateFormat.format(java.util.Date(it)) } ?: none
        val commandFailure = health.lastCommandFailureAt?.let {
            getString(R.string.diagnostic_command_failure, dateFormat.format(java.util.Date(it)))
        }
        val cameraDetails = webCamera?.diagnostics()?.let {
            listOf(
                getString(R.string.diagnostic_camera_clock, getString(if (it.realtime) R.string.diagnostic_clock_realtime else R.string.diagnostic_clock_unknown)),
                getString(R.string.diagnostic_camera_fresh,
                    getString(if (it.supportsFresh) R.string.diagnostic_camera_supported else R.string.diagnostic_unavailable)),
                getString(R.string.diagnostic_camera_stream, it.streamId ?: none),
                getString(R.string.diagnostic_camera_frame, it.frameId?.toString() ?: none)
            )
        }.orEmpty()
        val firmwareDetails = listOfNotNull(
            firmwareInfo?.sdk?.let { getString(R.string.diagnostic_firmware_sdk, it) },
            firmwareInfo?.revision?.let { getString(R.string.diagnostic_firmware_revision, it) },
            firmwareInfo?.build?.let { getString(R.string.diagnostic_firmware_device_build, it) },
            embeddedFirmware?.build?.let { getString(R.string.diagnostic_firmware_apk_build, it) },
            embeddedFirmware?.sha256?.let { getString(R.string.diagnostic_firmware_sha, it) }
        )
        val details = listOf(
            getString(R.string.diagnostic_state, getString(statusLabel(health.state))),
            getString(R.string.diagnostic_address, address),
            getString(R.string.diagnostic_network, selected),
            getString(R.string.diagnostic_binding, bound),
            getString(R.string.diagnostic_http, health.lastHttpCode?.toString() ?: none),
            getString(R.string.diagnostic_failure, lastFailure?.let(::getString) ?: none),
            getString(R.string.diagnostic_success, success),
            commandFailure
        ).filterNotNull().plus(cameraDetails).plus(firmwareDetails).joinToString("\n")
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.connection_diagnostics)
            .setMessage(details)
            .setNegativeButton(R.string.action_cancel, null)
            .setNeutralButton(R.string.disconnect_action) { _, _ ->
                recoveryAllowed = false
                stopRecovery()
                stopConnection()
                showState(R.string.state_disconnected)
            }
            .setPositiveButton(R.string.diagnostic_copy) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(getString(R.string.connection_diagnostics), details))
            }.show()
        sizeDialogActions(dialog)
    }

    private fun sizeDialogActions(dialog: AlertDialog) {
        val touchTarget = resources.getDimensionPixelSize(R.dimen.touch_target)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.minimumHeight = touchTarget
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.minimumHeight = touchTarget
    }

    override fun onDestroy() {
        stopConnection()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val DEVICE_PICKER_OPEN = "devicePickerOpen"
        private const val SESSION_DEVICE = "sessionDevice"
        private val processToken = UUID.randomUUID().toString()
    }
}
