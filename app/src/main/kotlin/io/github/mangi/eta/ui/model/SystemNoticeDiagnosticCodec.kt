package io.github.mangi.eta.ui.model

import org.json.JSONObject

/** Keeps diagnostic response bodies out of the official user-facing status text. */
internal object SystemNoticeDiagnosticCodec {
    data class Details(val detail: String?, val upstreamError: String?)

    private const val SCHEMA = "eta_notice_diagnostics_v1"
    private const val RAW_KEY = "upstream_error"
    private const val MAX_RAW_CHARS = 16_384
    // Older fork versions persisted raw responses by concatenating either real or escaped newlines.
    private val legacySeparator = Regex(
        "(?:\\r?\\n|\\\\n){2}上游原始错误(?:（HTTP \\d+）)?[:：](?:\\r?\\n|\\\\n)",
    )

    fun decode(detail: String?, payload: String? = null, upstreamError: String? = null): Details {
        val text = detail.orEmpty()
        val separator = legacySeparator.find(text)
        val visible = if (separator == null) detail else text.substring(0, separator.range.first).trimEnd()
        val storedRaw = payload?.takeIf(String::isNotBlank)?.let {
            runCatching { JSONObject(it).opt(RAW_KEY) as? String }.getOrNull()
        }
        val legacyRaw = separator?.let { text.substring(it.range.last + 1) }
        val raw = sequenceOf(upstreamError, storedRaw, legacyRaw)
            .firstOrNull { !it.isNullOrBlank() }?.take(MAX_RAW_CHARS)
        return Details(visible?.takeIf(String::isNotBlank), raw)
    }

    /** Adds diagnostics to existing official retry/compaction metadata without changing its schema. */
    fun encode(payload: String?, upstreamError: String?): String? {
        val raw = upstreamError?.takeIf(String::isNotBlank)?.take(MAX_RAW_CHARS) ?: return payload
        val json = payload?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: JSONObject().put("schema", SCHEMA).apply {
                payload?.takeIf(String::isNotBlank)?.let { put("legacy_payload", it) }
            }
        return json.put(RAW_KEY, raw).toString()
    }
}
