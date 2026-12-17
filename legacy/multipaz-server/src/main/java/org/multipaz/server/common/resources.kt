package org.multipaz.server.common

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import kotlinx.io.bytestring.ByteString
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.rpc.backend.Configuration
import org.multipaz.rpc.cache

/**
 * Serves static resources from `www` resource folder.
 *
 * The following extensions are served using their appropriate content types: `html`, `js`,
 * `css`, `jpg`, `jpeg`, `png`.
 *
 * Additionally "/" is mapped to `www/index.html`.
 *
 * HTML pages have the `custom_head_html` setting (see [Configuration.customHeadHtml]) injected
 * into their `<head>` and the `custom_footer_html` setting (see [Configuration.customFooterHtml])
 * injected before their closing `</body>`, which lets a deployment restyle pages or add a footer
 * without forking their markup.
 */
fun Routing.serveResources() {
    get("/") { fetchResource(call, "index.html") }
    get("/{path...}") { fetchResource(call, call.parameters.getAll("path")!!.joinToString("/")) }
}

/**
 * Serves HTTP request by fetching a resource.
 *
 * Resources are cached in-memory, so they are not expected to be very large.
 */
private suspend fun fetchResource(call: ApplicationCall, path: String) {
    try {
        val resource = BackendEnvironment.cache(ResourceBytes::class, path) { configuration, resources ->
            val bytes = resources.getRawResource("www/$path")
                ?: throw ResourceNotFoundException()
            ResourceBytes(
                if (path.endsWith(".html", ignoreCase = true)) {
                    injectCustomHtml(bytes, configuration)
                } else {
                    bytes
                }
            )
        }
        call.respondBytes(
            contentType = when (path.substring(path.lastIndexOf('.') + 1)) {
                "html" -> ContentType.Text.Html
                "js" -> ContentType.Application.JavaScript
                "css" -> ContentType.Text.CSS
                "jpeg", "jpg" -> ContentType.Image.JPEG
                "png" -> ContentType.Image.PNG
		        "webp" -> ContentType.Image.WEBP
                else -> ContentType.Application.OctetStream
            },
            provider = { resource.bytes.toByteArray() }
        )
    } catch (_: ResourceNotFoundException) {
        call.respondText(
            text = "Resource not found: $path",
            contentType = ContentType.Text.Plain,
            status = HttpStatusCode.NotFound
        )
    }
}

/**
 * Returns [content] with `custom_head_html` (before the first `</head>`) and
 * `custom_footer_html` (before the last `</body>`) from [configuration] injected.
 */
fun injectCustomHtml(content: ByteString, configuration: Configuration): ByteString =
    injectCustomFooterHtml(
        injectCustomHeadHtml(content, configuration.customHeadHtml),
        configuration.customFooterHtml
    )

/**
 * Returns [html] with `custom_head_html` (before the first `</head>`) and
 * `custom_footer_html` (before the last `</body>`) from [configuration] injected.
 */
fun injectCustomHtml(html: String, configuration: Configuration): String {
    if (configuration.customHeadHtml.isNullOrBlank() &&
        configuration.customFooterHtml.isNullOrBlank()
    ) {
        return html
    }
    return injectCustomHtml(ByteString(html.encodeToByteArray()), configuration)
        .toByteArray()
        .decodeToString()
}

/**
 * Returns [html] with [footerHtml] inserted immediately before its last `</body>` tag.
 *
 * [html] is returned unchanged when [footerHtml] is `null` or blank, or when [html] has
 * no `</body>` tag to insert before.
 */
fun injectCustomFooterHtml(html: String, footerHtml: String?): String {
    if (footerHtml.isNullOrBlank()) {
        return html
    }
    return injectCustomFooterHtml(ByteString(html.encodeToByteArray()), footerHtml)
        .toByteArray()
        .decodeToString()
}

/**
 * Returns [content] with [headHtml] inserted immediately before its first `</head>` tag.
 *
 * [content] is returned unchanged when [headHtml] is `null` or blank, and when the content has
 * no `</head>` tag to insert before. The tag is located by a case-insensitive ASCII scan of the
 * raw bytes rather than by decoding the content, so pages in any encoding pass through
 * unharmed.
 */
internal fun injectCustomHeadHtml(content: ByteString, headHtml: String?): ByteString =
    injectBeforeTag(content, headHtml, HEAD_CLOSE_TAG, last = false)

/**
 * Returns [content] with [footerHtml] inserted immediately before its last `</body>` tag.
 *
 * [content] is returned unchanged when [footerHtml] is `null` or blank, and when the content has
 * no `</body>` tag to insert before. The tag is located by a case-insensitive ASCII scan of the
 * raw bytes rather than by decoding the content, so pages in any encoding pass through
 * unharmed.
 */
internal fun injectCustomFooterHtml(content: ByteString, footerHtml: String?): ByteString =
    injectBeforeTag(content, footerHtml, BODY_CLOSE_TAG, last = true)

private fun injectBeforeTag(
    content: ByteString,
    snippet: String?,
    lowerCaseTag: ByteArray,
    last: Boolean
): ByteString {
    if (snippet.isNullOrBlank()) {
        return content
    }
    val bytes = content.toByteArray()
    val index = indexOfTag(bytes, lowerCaseTag, last)
    if (index < 0) {
        return content
    }
    val insert = snippet.encodeToByteArray()
    val result = ByteArray(bytes.size + insert.size)
    bytes.copyInto(result, destinationOffset = 0, startIndex = 0, endIndex = index)
    insert.copyInto(result, destinationOffset = index)
    bytes.copyInto(result, destinationOffset = index + insert.size, startIndex = index)
    return ByteString(result)
}

/**
 * Index of the first (or last, when [last] is `true`) case-insensitive occurrence of
 * [lowerCaseTag] in [bytes], or -1 if there is none.
 */
private fun indexOfTag(bytes: ByteArray, lowerCaseTag: ByteArray, last: Boolean): Int {
    val maxStart = bytes.size - lowerCaseTag.size
    if (maxStart < 0) {
        return -1
    }
    val range = if (last) maxStart downTo 0 else 0..maxStart
    for (start in range) {
        var matched = true
        for (offset in lowerCaseTag.indices) {
            if (bytes[start + offset].asciiLowercase() != lowerCaseTag[offset]) {
                matched = false
                break
            }
        }
        if (matched) {
            return start
        }
    }
    return -1
}

/** Lowercases an ASCII letter, leaving every other byte (including UTF-8 continuations) alone. */
private fun Byte.asciiLowercase(): Byte {
    val value = toInt()
    return if (value >= 'A'.code && value <= 'Z'.code) {
        (value + ('a'.code - 'A'.code)).toByte()
    } else {
        this
    }
}

private val HEAD_CLOSE_TAG = "</head>".encodeToByteArray()
private val BODY_CLOSE_TAG = "</body>".encodeToByteArray()

/** Wrapper for cached static resource content, used as a cache key type by [serveResources]. */
data class ResourceBytes(val bytes: ByteString)

private class ResourceNotFoundException : Exception()