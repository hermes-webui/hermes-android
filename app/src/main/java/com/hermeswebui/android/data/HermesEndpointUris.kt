package com.hermeswebui.android.data

import java.net.URI

/** The configured app's landing page, in directory form for relative API paths. */
internal fun hermesBaseUri(baseUrl: String): URI {
    val base = URI(baseUrl.trim())
    require(base.isAbsolute && !base.isOpaque && base.rawAuthority != null) {
        "Hermes server URL must be an absolute hierarchical URI"
    }
    // Use the raw path to preserve escapes, and don't carry over a query or fragment.
    val path = base.rawPath.orEmpty().trimEnd('/')
    return URI("${base.scheme}://${base.rawAuthority}$path/")
}

/** Only for app-owned endpoints, not server-provided redirects or routes. */
internal fun resolveHermesEndpoint(baseUrl: String, endpoint: String): URI =
    hermesBaseUri(baseUrl).resolve(endpoint.trimStart('/'))