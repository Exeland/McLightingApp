package com.example.mclightingapp

// The product version identifies the WEB integration contract, not the APK.
private const val CONTROLLER_USER_AGENT_TOKEN = "McLightingApp/1"
private const val NATIVE_LOGOUT_TOKEN = "McLightingNativeLogout/1"
private const val NATIVE_STATUS_TOKEN = "McLightingNativeStatus/1"

internal fun controllerUserAgent(standard: String, nativeLogout: Boolean, nativeStatus: Boolean = false): String {
    var userAgent = standard.withProductToken(CONTROLLER_USER_AGENT_TOKEN)
    if (nativeLogout) userAgent = userAgent.withProductToken(NATIVE_LOGOUT_TOKEN)
    if (nativeStatus) userAgent = userAgent.withProductToken(NATIVE_STATUS_TOKEN)
    return userAgent
}

private fun String.withProductToken(token: String): String {
    if (token in split(' ', '\t')) return this
    val separator = if (isEmpty() || last().isWhitespace()) "" else " "
    return this + separator + token
}
