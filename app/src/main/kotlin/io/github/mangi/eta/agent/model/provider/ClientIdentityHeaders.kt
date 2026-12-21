package io.github.mangi.eta.agent.model.provider

import android.os.Build
import io.github.mangi.eta.data.model.ClientIdentityProfiles
import io.github.mangi.eta.data.model.CustomHeader
import okhttp3.Headers

/** Client compatibility metadata only; credentials and API protocol are never changed. */
internal object ClientIdentityHeaders {
    // Pinned public client releases, not a promise that a gateway permits these clients.
    const val ETA_USER_AGENT = "Eta/Android"
    const val CODEX_VERSION = "0.179.0"
    const val CODEX_ORIGINATOR = "codex_cli_rs"
    const val OPENCODE_USER_AGENT = "opencode/latest/2.6.6/cli"

    private fun codexUserAgent(): String {
        val platform = runCatching {
            val release = Build.VERSION.RELEASE.orEmpty().ifBlank { "unknown" }
            val abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty().ifBlank { "unknown" }
            "Android $release; $abi"
        }.getOrDefault("Android")
        // Preserve the real host platform and identify Eta rather than claiming a desktop OS.
        return "codex_cli_rs/$CODEX_VERSION ($platform) Eta/Android"
            .map { if (it in ' '..'~') it else '_' }.joinToString("")
    }

    fun resolve(
        profile: String,
        customUserAgent: String = "",
        customOriginator: String = "",
        includeCodexOriginator: Boolean = true,
    ): List<CustomHeader> = when (ClientIdentityProfiles.normalize(profile)) {
        ClientIdentityProfiles.ETA -> listOf(CustomHeader("User-Agent", ETA_USER_AGENT))
        ClientIdentityProfiles.CODEX -> buildList {
            add(CustomHeader("User-Agent", codexUserAgent()))
            if (includeCodexOriginator) add(CustomHeader("originator", CODEX_ORIGINATOR))
        }
        ClientIdentityProfiles.OPENCODE -> listOf(CustomHeader("User-Agent", OPENCODE_USER_AGENT))
        ClientIdentityProfiles.CUSTOM -> buildList {
            if (customUserAgent.isNotBlank()) add(CustomHeader("User-Agent", customUserAgent.trim()))
            if (customOriginator.isNotBlank()) add(CustomHeader("originator", customOriginator.trim()))
        }
        else -> emptyList()
    }

    fun validationError(profile: String, userAgent: String, originator: String): String? {
        if (ClientIdentityProfiles.normalize(profile) != ClientIdentityProfiles.CUSTOM) return null
        // Validate raw input before trimming so CR/LF cannot be hidden at either end.
        if (listOf(userAgent, originator).any { value -> value.any { it !in ' '..'~' } }) {
            return "客户端身份仅支持可打印 ASCII 字符，不能包含换行或控制字符"
        }
        if (userAgent.length > 512 || originator.length > 128) {
            return "User-Agent 最多 512 字符，originator 最多 128 字符"
        }
        return null
    }

    /** Custom headers remain the explicit final override (provider first, then model). */
    fun mergeInto(
        builder: Headers.Builder,
        profile: String,
        customUserAgent: String = "",
        customOriginator: String = "",
        customHeaders: List<CustomHeader> = emptyList(),
        includeCodexOriginator: Boolean = true,
    ) {
        val error = validationError(profile, customUserAgent, customOriginator)
        require(error == null) { error.orEmpty() }
        CustomHeaderFilter.mergeInto(
            builder,
            resolve(profile, customUserAgent, customOriginator, includeCodexOriginator),
        )
        CustomHeaderFilter.mergeInto(builder, customHeaders)
    }
}
