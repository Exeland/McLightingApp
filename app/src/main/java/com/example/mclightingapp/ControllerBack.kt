package com.example.mclightingapp

import okhttp3.HttpUrl

/** The controller's root and index are redirect pages, not browser back destinations. */
internal fun controllerBackOffset(index: Int, urlAt: (Int) -> String?, allowed: (String) -> Boolean): Int? {
    for (previous in index - 1 downTo 0) {
        val url = urlAt(previous) ?: continue
        if (!allowed(url)) continue
        val path = HttpUrl.parse(url)?.pathSegments() ?: continue
        if (path.size == 1 && path[0] in listOf("", "index.html", "login.html")) continue
        return previous - index
    }
    return null
}
