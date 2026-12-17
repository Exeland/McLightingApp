package com.example.mclightingapp

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.URLUtil
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException


internal class WebDownloads(
    private val scope: CoroutineScope,
    private val resolver: ContentResolver,
    private val launchPicker: (Intent) -> Unit,
    private val report: (Int) -> Unit
) {
    private data class File(val name: String, val mime: String, val bytes: ByteArray)

    private var pending: File? = null
    private var pickerOpen = false
    private var operation: Job? = null
    private var call: Call? = null
    private var eligible: (() -> Boolean)? = null

    fun reset() {
        call?.cancel()
        call = null
        operation?.cancel()
        operation = null
        pending = null
        eligible = null
    }

    fun receive(
        message: String, token: String, allowed: (String) -> Boolean,
        current: () -> Boolean, client: OkHttpClient, userAgent: String
    ) {
        if (pickerOpen || operation?.isActive == true || !current() ||
            message.length > MAX_BASE64 + 8192) return
        val data = runCatching { JSONObject(message) }.getOrNull() ?: return
        if (data.optString("token") != token) return
        val url = data.optString("url")
        if (url.isNotEmpty() && (url.length > 8192 || !allowed(url))) return
        eligible = current
        operation = scope.launch {
            try {
                if (data.optBoolean("error")) throw IOException("Web export failed")
                val name = data.optString("name")
                val file = if (url.isNotEmpty()) {
                    fetch(client, url, name, userAgent)
                } else {
                    val encoded = data.getString("bytes")
                    val mime = mimeType(data.optString("mime"))
                    val bytes = withContext(Dispatchers.IO) {
                        require(encoded.length <= MAX_BASE64)
                        Base64.decode(encoded, Base64.NO_WRAP).also { require(it.size <= MAX_BYTES) }
                    }
                    File(fileName(name, URLUtil.guessFileName("", null, mime)), mime, bytes)
                }
                if (!current()) return@launch
                pending = file
                pickerOpen = true
                launchPicker(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = file.mime
                    putExtra(Intent.EXTRA_TITLE, file.name)
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                pickerOpen = false
                pending = null
                if (current()) report(R.string.download_failed)
            }
        }
    }

    private suspend fun fetch(client: OkHttpClient, url: String, name: String, userAgent: String): File {
        val request = Request.Builder().url(url).header("User-Agent", userAgent).apply {
            CookieManager.getInstance().getCookie(url)?.let { header("Cookie", it) }
        }.build()
        val download = client.newBuilder().followRedirects(false).followSslRedirects(false)
            .build().newCall(request)
        call = download
        try {
            return withTimeoutOrNull(30000) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { download.cancel() }
                    download.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            continuation.resumeWith(Result.failure(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            continuation.resumeWith(runCatching {
                                response.use {
                                    val body = it.body() ?: throw IOException("Missing response body")
                                    if (!it.isSuccessful || it.code() == 206 || body.contentLength() > MAX_BYTES)
                                        throw IOException("Invalid download response")
                                    val source = body.source()
                                    if (source.request(MAX_BYTES + 1L)) throw IOException("Download too large")
                                    val mime = mimeType(it.header("Content-Type").orEmpty())
                                    val suggestion = URLUtil.guessFileName(url, it.header("Content-Disposition"), mime)
                                    File(fileName(name, suggestion), mime, source.readByteArray())
                                }
                            })
                        }
                    })
                }
            } ?: throw IOException("Download timed out")
        } finally {
            if (call === download) call = null
        }
    }

    fun pickerResult(uri: Uri?) {
        pickerOpen = false
        val file = pending
        pending = null
        val current = eligible
        if (uri?.scheme != ContentResolver.SCHEME_CONTENT || file == null || current?.invoke() != true) return
        operation = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    var written = false
                    try {
                        val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Missing output")
                        output.use {
                            for (offset in file.bytes.indices step 65536) {
                                ensureActive()
                                it.write(file.bytes, offset, minOf(65536, file.bytes.size - offset))
                            }
                        }
                        ensureActive()
                        written = true
                    } finally {
                        if (!written) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                    }
                }
                if (current()) report(R.string.download_saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (current()) report(R.string.download_failed)
            }
        }
    }

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        private const val MAX_BASE64 = ((MAX_BYTES + 2) / 3) * 4
        private val validMime = Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")
        private val invalidName = Regex("[\\p{Cntrl}\\p{Cf}/\\\\:*?\"<>|]")

        private fun mimeType(value: String): String =
            value.substringBefore(';').trim().takeIf { it.length <= 127 && validMime.matches(it) }
                ?: "application/octet-stream"

        private fun fileName(name: String, suggestion: String): String {
            fun clean(value: String) = value.replace(invalidName, "_").trim { it == '.' || it.isWhitespace() }
            val safe = clean(name).ifEmpty { clean(suggestion).ifEmpty { "download" } }
            val extension = safe.substringAfterLast('.', "")
            return if (safe.length <= 120) safe else if (extension.length in 1..24)
                safe.substringBeforeLast('.').take(120 - extension.length - 1) + "." + extension
            else safe.take(120)
        }
    }
}
