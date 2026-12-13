package com.interstellar.proxy.data.subscription

import java.net.URLDecoder

/**
 * Routes a scanned QR payload to the matching add-subscription path. Airport
 * QR codes come in three shapes: a bare subscription URL, a client deep link
 * wrapping the payload (`clash://install-config?url=…&name=…`,
 * `sing-box://import-remote-profile?url=…#name`, `hiddify://import/<url>`),
 * or node share links / config text the text importer already understands.
 */
object SubscriptionQr {

    sealed class Draft {
        /** Subscription URL to download; [name] is a suggested display name. */
        data class Url(val url: String, val name: String?) : Draft()

        /** Share links / config body, handed to the text importer verbatim. */
        data class Text(val text: String) : Draft()
    }

    /** null for blank payloads. */
    fun classify(raw: String): Draft? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // a lone http(s) link is a subscription URL — unless it parses as a node,
        // which needs userinfo@host:port
        if ('\n' !in text && '\r' !in text && startsWithHttp(text) && UriParser.parseUriLine(text) == null) {
            return Draft.Url(text, null)
        }
        return deepLink(text) ?: Draft.Text(text)
    }

    /**
     * Client deep link carrying its payload in a `url=` parameter. The scheme
     * is deliberately not matched — Clash, sing-box, Stash, Surge and Hiddify
     * all spell the path differently but nest the same payload: an http(s)
     * value is a subscription URL, anything else (a share link, config text)
     * is unwrapped for the text importer.
     */
    private fun deepLink(text: String): Draft? {
        val schemeEnd = text.indexOf("://")
        if (schemeEnd <= 0 || !text.substring(0, schemeEnd).all { it.isLetterOrDigit() || it in "+-." }) {
            return null
        }
        val rest = text.substring(schemeEnd + 3)
        val hashAt = rest.indexOf('#')
        val beforeFragment = if (hashAt >= 0) rest.substring(0, hashAt) else rest
        val fragment = if (hashAt >= 0) rest.substring(hashAt + 1) else ""
        val queryAt = beforeFragment.indexOf('?')
        val path = if (queryAt >= 0) beforeFragment.substring(0, queryAt) else beforeFragment
        val query = if (queryAt >= 0) beforeFragment.substring(queryAt + 1) else ""
        val name = displayName(rawParam(query, "name"), fragment)

        val rawUrl = rawParam(query, "url")
        if (rawUrl != null) {
            if (startsWithHttp(rawUrl)) {
                // pasted in unencoded: its own &params run on to the end of the
                // query, so only a trailing `&name=` group is tellable as the name
                val tail = rawTail(query, "url")!!
                val nameAt = tail.lastIndexOf("&name=")
                val url = (if (nameAt >= 0) tail.substring(0, nameAt) else tail).trim()
                val resolved = if (nameAt >= 0) displayName(tail.substring(nameAt + 6), fragment) else name
                return Draft.Url(url, resolved)
            }
            val payload = deepDecode(rawUrl)
            return when {
                startsWithHttp(payload) -> Draft.Url(payload, name)
                // pasted in raw, the `#name` is the share link's own, not the
                // deep link's — it only belongs to the outer link once encoded
                payload.isNotEmpty() -> Draft.Text(
                    if (payload == rawUrl && fragment.isNotEmpty()) "$payload#$fragment" else payload,
                )
                else -> null
            }
        }
        // hiddify://import/<url> — the subscription URL rides in the path
        val embedded = deepDecode(path.trimStart('/').dropPrefixIgnoreCase("import/"), ::decodeFragment)
        return if (startsWithHttp(embedded)) Draft.Url(embedded, name) else null
    }

    /** `&name=` wins over the sing-box `#name` fragment; both blank → null. */
    private fun displayName(nameParam: String?, fragment: String): String? =
        nameParam?.let { deepDecode(percentDecode(it)) }?.takeIf { it.isNotEmpty() }
            ?: fragment.takeIf { it.isNotEmpty() }?.let(::decodeFragment)?.trim()?.takeIf { it.isNotEmpty() }

    /** Raw query from the start of [key]'s value to its end — still encoded. */
    private fun rawTail(query: String, key: String): String? =
        Regex("(?i)(?:^|&)$key=").find(query)?.let { query.substring(it.range.last + 1) }

    /** Raw (still encoded) value of a query parameter, or null when absent. */
    private fun rawParam(query: String, key: String): String? = rawTail(query, key)?.substringBefore('&')

    /**
     * Decodes as many times as the value was encoded (some generators
     * double-encode). A value that is already a whole URI — or carries no
     * escapes at all — is left alone, so escapes that belong to the payload
     * itself survive.
     */
    private fun deepDecode(value: String, decode: (String) -> String = ::percentDecode): String {
        var decoded = value.trim()
        while ('%' in decoded && "://" !in decoded) {
            val next = decode(decoded).trim()
            if (next == decoded) break
            decoded = next
        }
        return decoded
    }

    /** Same form semantics as [UriParser.parseQuery]: '+' is a space. */
    private fun percentDecode(value: String): String = runCatching {
        URLDecoder.decode(value, "UTF-8")
    }.getOrDefault(value)

    /** Neither a fragment nor a path has form semantics — '+' stays a literal plus. */
    private fun decodeFragment(value: String): String = runCatching {
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(value)

    private fun startsWithHttp(text: String): Boolean =
        text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)

    private fun String.dropPrefixIgnoreCase(prefix: String): String =
        if (startsWith(prefix, ignoreCase = true)) substring(prefix.length) else this
}
