package com.example.mclightingapp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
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
    @Volatile private var webView: WebView? = null
    private lateinit var network: ControlNetworkController
    private var connection: ControlNetworkController.Connection? = null
    private lateinit var store: DeviceStore
    private lateinit var credentials: ControllerCredentials
    private lateinit var manager: ConnectivityManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var operation: Job? = null
    private var dialog: AlertDialog? = null
    private var currentDevice: DevListItem? = null
    private var health = ConnectionHealth()
    private var diagnosticNetwork: LocalNetwork? = null
    private var lastFailure: Int? = null
    private var freshness: Job? = null

    private val savedList = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val device = it.data?.getSerializableExtra(SavedDeviceActivity.DEVICE_KEY) as? DevListItem
        if (it.resultCode == RESULT_OK && device != null) {
            openDevice(device, it.data?.getStringExtra(SavedDeviceActivity.AUTH_ACTION))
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
        network = ControlNetworkController(manager) {
            val lost = connection?.local
            stopConnection()
            val state = if (lost != null && manager.getNetworkCapabilities(lost.network) == null)
                ConnectionState.WIFI_UNAVAILABLE else ConnectionState.NETWORK_BLOCKED
            lastFailure = R.string.issue_changed
            showState(R.string.issue_changed, R.string.issue_changed_hint, state = state, terminal = true)
        }
        binding.idConnect.setOnClickListener { reconnect() }
        binding.idList.setOnClickListener { openDeviceList() }
        binding.connectionDetails.setOnClickListener { showDiagnostics() }
        binding.connectionAction.setOnClickListener {
            if (currentDevice == null) openDeviceList() else reconnect()
        }
        store.last()?.let { openDevice(it, explicit = false) } ?: showState(R.string.choose_device, R.string.choose_device_hint)
    }

    private fun openDeviceList() {
        if (webView == null) stopConnection()
        savedList.launch(Intent(this, SavedDeviceActivity::class.java))
    }

    private fun reconnect() {
        val current = currentDevice
        val updated = store.devices().firstOrNull {
            current?.sameDevice(it) == true ||
                current?.let { old -> old.deviceId == null && old.ip == it.ip } == true
        }
        val device = updated ?: current ?: store.last()
        if (device == null) openDeviceList() else openDevice(device)
    }

    private fun openDevice(device: DevListItem, action: String? = null, explicit: Boolean = true) {
        stopConnection()
        health = ConnectionHealth()
        diagnosticNetwork = null
        lastFailure = null
        currentDevice = device
        ControllerUiState.selected.value = device
        binding.controllerName.text = device.userName ?: device.name
        val id = device.deviceId
        if (!explicit && id != null && credentials.signedOut(id)) {
            showState(R.string.signed_out, R.string.signed_out_hint)
            return
        }
        showState(R.string.connecting, progress = true)
        runOperation {
            val address = device.ip.trimStart('/')
            val local = withContext(Dispatchers.IO) { selectLocalNetwork(manager) }
                ?: throw SessionException(SessionFailure.ROUTE)
            diagnosticNetwork = local
            val debugEndpoint = BuildConfig.DEBUG && address == "10.0.2.2:8765"
            val ip = parseIpv4(if (debugEndpoint) "10.0.2.2" else address)
                ?: throw SessionException(SessionFailure.ROUTE)
            if (ip !in local.hosts || ip == local.ip) throw SessionException(SessionFailure.ROUTE)
            val origin = HttpUrl.Builder().scheme("http").host(formatIpv4(ip))
                .port(if (debugEndpoint) 8765 else 80).build()
            val localConnection = network.connect(local)
            connection = localConnection
            withContext(Dispatchers.IO) { localConnection.verifySockets() }
            if (id == null) {
                showWeb(device, origin, "")
                return@runOperation
            }
            val session = ControllerSession(origin, id, localConnection.client, localConnection::isCurrent) {
                android.util.Log.d(ControlNetworkController.TAG, it)
            }.apply {
                onHttpCode = { code ->
                    runOnUiThread {
                        if (connection === localConnection) health.http(code, System.currentTimeMillis())
                    }
                }
            }
            if (action == SavedDeviceActivity.SIGN_OUT) {
                credentials.setSignedOut(id, true)
                withContext(Dispatchers.IO) { session.logout() }
                stopWeb()
                releaseNetwork()
                showState(R.string.signed_out, R.string.signed_out_hint)
                return@runOperation
            }
            val active = withContext(Dispatchers.IO) { session.hasSession() }
            if (!active) lastFailure = R.string.awaiting_auth
            val networkKey = networkKey(local)
            if (action == SavedDeviceActivity.CHANGE_PASSWORD) {
                promptPassword(device, origin, session, networkKey, rememberInitially = true, replacing = true)
            } else if (active) {
                credentials.setSignedOut(id, false)
                showWeb(device, origin, "index.html", session.reportsWebStatus)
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
                    promptPassword(device, origin, session, networkKey,
                        rememberInitially = rejected, rejected = rejected)
                } else {
                    authenticate(device, origin, session, networkKey, saved.password, remember = false, automatic = true)
                }
            }
        }
    }

    private fun promptPassword(device: DevListItem, origin: HttpUrl, session: ControllerSession,
        networkKey: String, rememberInitially: Boolean = false, rejected: Boolean = false, replacing: Boolean = false) {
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
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelSignIn() }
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
        operation = scope.launch {
            try {
                block()
            } catch (e: SessionException) {
                android.util.Log.w(ControlNetworkController.TAG, "Connection stopped: ${e.failure}")
                stopWeb()
                releaseNetwork()
                showFailure(e.failure)
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                android.util.Log.w(ControlNetworkController.TAG, "Could not open controller: ${e.javaClass.simpleName}")
                stopWeb()
                releaseNetwork()
                showFailure(SessionFailure.ROUTE)
            }
        }
    }

    private fun networkKey(local: LocalNetwork): String {
        val boot = if (Build.VERSION.SDK_INT >= 24) Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) else -1
        val attachment = if (boot >= 0) boot.toString() else processToken
        return "$attachment:${local.network}:${local.gateway}:${local.prefix}"
    }

    private fun showWeb(device: DevListItem, origin: HttpUrl, path: String, reportsStatus: Boolean = false) {
        val route = connection ?: throw SessionException(SessionFailure.ROUTE)
        if (!route.isCurrent()) throw SessionException(SessionFailure.ROUTE)
        stopWeb()
        showState(R.string.connecting, progress = true)
        val view = WebView(this)
        webView = view
        configureWebView(view, device, origin, route, reportsStatus)
        binding.webContainer.addView(view, android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT))
        android.util.Log.i(ControlNetworkController.TAG, "WebView created after binding to ${route.local.network}")
        view.loadUrl(origin.newBuilder().addPathSegment(path).build().toString())
    }

    private fun stopWeb() {
        freshness?.cancel()
        val view = webView ?: return
        webView = null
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

        var documentToken: String? = null
        val hasListener = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        val nativeStatus = hasListener && reportsStatus
        if (hasListener) {
            val originRule = "${origin.scheme()}://${origin.host()}:${origin.port()}"
            WebViewCompat.addWebMessageListener(browser, "McLightingConnection", setOf(originRule)) {
                view, message, sourceOrigin, mainFrame, _ ->
                if (!mainFrame || view !== webView || !allowed(sourceOrigin.toString())) return@addWebMessageListener
                val token = documentToken ?: return@addWebMessageListener
                val event = WebConnectionEvent.parse(message.data.orEmpty(), token) ?: return@addWebMessageListener
                acceptWebEvent(event)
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

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !allowed(request.url.toString())

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (!allowed(url.toString())) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }
                val resource = when {
                    request.isForMainFrame -> "document"
                    url.path?.endsWith(".js") == true -> "script"
                    else -> "subresource"
                }
                android.util.Log.d(ControlNetworkController.TAG, "WebView $resource ${request.method} on ${route.local.network}")
                if (request.method == "POST" && url.path == "/run" && url.getQueryParameter("cmd") == "logout") {
                    device.deviceId?.let { credentials.setSignedOut(it, true) }
                }
                return null
            }

            override fun onPageStarted(view: WebView, url: String?, icon: android.graphics.Bitmap?) {
                if (view !== webView) return
                documentToken = null
                freshness?.cancel()
                if (!allowed(url)) {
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
                showFailure(SessionFailure.NETWORK)
                android.util.Log.w(ControlNetworkController.TAG, "WebView main frame network error $code")
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (view !== webView) return
                if (request.isForMainFrame) {
                    sessionError = true
                    showFailure(SessionFailure.NETWORK)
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
                    } else showFailure(SessionFailure.PROTOCOL)
                }
                android.util.Log.w(ControlNetworkController.TAG,
                    "WebView HTTP ${response.statusCode}, mainFrame=${request.isForMainFrame}")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (!sessionError && documentToken == null && view.url == url && allowed(url)) {
                    android.util.Log.i(ControlNetworkController.TAG, "WebView document loaded on ${route.local.network}")
                    store.select(store.devices().firstOrNull { it.sameDevice(device) } ?: device)
                    val page = HttpUrl.parse(url.orEmpty())?.encodedPath()
                    health.nativeState(if (page == "/login.html") ConnectionState.AUTH_REQUIRED else ConnectionState.UNKNOWN)
                    renderHealth()
                    binding.connectionPanel.isVisible = false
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

    private fun showState(title: Int, hint: Int? = null, progress: Boolean = false,
        state: ConnectionState = if (progress) ConnectionState.CONNECTING else ConnectionState.DISCONNECTED,
        terminal: Boolean = false) {
        health.nativeState(state, terminal)
        renderHealth()
        binding.connectionTitle.isVisible = !progress
        binding.connectionTitle.setText(title)
        binding.connectionHint.isVisible = hint != null
        hint?.let(binding.connectionHint::setText)
        binding.connectionProgress.isVisible = progress
        binding.connectionAction.isVisible = !progress
        binding.connectionAction.setText(if (currentDevice == null) R.string.devices else R.string.connect)
        binding.connectionPanel.isVisible = true
    }

    private fun activeVpn(): Network? = activeControllerVpn(manager)

    private fun showFailure(failure: SessionFailure) {
        val (title, hint) = when (failure) {
            SessionFailure.NETWORK -> R.string.issue_network to R.string.issue_network_hint
            SessionFailure.TIMEOUT -> R.string.issue_timeout to
                if (activeVpn() != null) R.string.issue_vpn_hint else R.string.issue_network_hint
            SessionFailure.ROUTE -> {
                val vpn = Build.VERSION.SDK_INT >= 23 &&
                    manager.getNetworkCapabilities(manager.activeNetwork)
                        ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
                if (vpn) R.string.issue_vpn to R.string.issue_vpn_hint
                else R.string.issue_route to R.string.issue_route_hint
            }
            SessionFailure.IDENTITY -> R.string.issue_identity to R.string.issue_identity_hint
            SessionFailure.REDIRECT -> R.string.issue_redirect to R.string.issue_redirect_hint
            SessionFailure.BUSY -> R.string.issue_busy to R.string.issue_busy_hint
            SessionFailure.PROTOCOL -> R.string.issue_protocol to R.string.issue_protocol_hint
            SessionFailure.PASSWORD -> R.string.auth_error to R.string.password_rejected
        }
        val state = when (failure) {
            SessionFailure.ROUTE -> if (diagnosticNetwork == null && title != R.string.issue_vpn)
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
        freshness?.cancel()
        if (event.outcome == WebConnectionOutcome.OK) {
            freshness = scope.launch {
                delay(20_000)
                health.expire()
                renderHealth()
            }
        } else {
            lastFailure = statusLabel(health.state)
        }
        renderHealth()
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
        ConnectionState.UNKNOWN -> R.string.unknown
    }

    private fun renderHealth() {
        val state = health.state
        ControllerUiState.connected.value = currentDevice.takeIf { state == ConnectionState.CONNECTED }
        val colorRes = when (state) {
            ConnectionState.CONNECTED -> R.color.accent
            ConnectionState.DISCONNECTED, ConnectionState.CONNECTING, ConnectionState.UNKNOWN -> R.color.muted
            ConnectionState.DEGRADED, ConnectionState.AUTH_REQUIRED -> R.color.connection_warning
            else -> R.color.error
        }
        val color = androidx.core.content.ContextCompat.getColor(this, colorRes)
        val iconRes = when (state) {
            ConnectionState.CONNECTED, ConnectionState.CONNECTING -> R.drawable.exeland_status_dot
            ConnectionState.UNKNOWN, ConnectionState.DISCONNECTED -> R.drawable.connection_status_idle
            else -> R.drawable.connection_status_warning
        }
        val icon = androidx.core.content.ContextCompat.getDrawable(this, iconRes)?.mutate()
        icon?.setTint(color)
        binding.connectionStatus.setText(statusLabel(state))
        binding.connectionStatus.setTextColor(color)
        binding.connectionStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        binding.connectionStatus.compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.gap_small)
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
        val dateFormat = java.text.DateFormat.getDateTimeInstance()
        val success = health.lastSuccessAt?.let { dateFormat.format(java.util.Date(it)) } ?: none
        val commandFailure = health.lastCommandFailureAt?.let {
            getString(R.string.diagnostic_command_failure, dateFormat.format(java.util.Date(it)))
        }
        val details = listOf(
            getString(R.string.diagnostic_state, getString(statusLabel(health.state))),
            getString(R.string.diagnostic_address, address),
            getString(R.string.diagnostic_network, selected),
            getString(R.string.diagnostic_binding, bound),
            getString(R.string.diagnostic_http, health.lastHttpCode?.toString() ?: none),
            getString(R.string.diagnostic_failure, lastFailure?.let(::getString) ?: none),
            getString(R.string.diagnostic_success, success),
            commandFailure
        ).filterNotNull().joinToString("\n")
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.connection_diagnostics)
            .setMessage(details)
            .setNegativeButton(android.R.string.cancel, null)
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
        private val processToken = UUID.randomUUID().toString()
    }
}
