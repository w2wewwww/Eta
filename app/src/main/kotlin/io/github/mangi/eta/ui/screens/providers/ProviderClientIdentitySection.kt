package io.github.mangi.eta.ui.screens.providers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.model.provider.ClientIdentityHeaders
import io.github.mangi.eta.data.model.ClientIdentityProfiles
import io.github.mangi.eta.data.model.CustomHeader
import okhttp3.Headers
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.WindowSpinnerPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderClientIdentitySection(
    profile: String,
    userAgent: String,
    originator: String,
    customHeaders: List<CustomHeader>,
    includeCodexOriginator: Boolean,
    onProfileChange: (String) -> Unit,
    onUserAgentChange: (String) -> Unit,
    onOriginatorChange: (String) -> Unit,
) {
    val selected = ClientIdentityProfiles.normalize(profile)
    val labels = listOf("默认（不修改身份头）", "Eta Android", "Codex 兼容标识", "OpenCode 标识", "自定义身份")
    val error = ClientIdentityHeaders.validationError(selected, userAgent, originator)
    ProviderSection(title = "客户端身份管理") {
        WindowSpinnerPreference(
            title = "请求身份",
            summary = "按供应商独立保存；更改后点击保存配置生效。",
            items = labels.map { DropdownItem(text = it) },
            selectedIndex = ClientIdentityProfiles.ALL.indexOf(selected),
            onSelectedIndexChange = { index -> onProfileChange(ClientIdentityProfiles.ALL[index]) },
        )
        Column(modifier = Modifier.padding(16.dp)) {
            if (selected == ClientIdentityProfiles.CUSTOM) {
                TextField(
                    value = userAgent,
                    onValueChange = onUserAgentChange,
                    label = "User-Agent（可选）",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
                TextField(
                    value = originator,
                    onValueChange = onOriginatorChange,
                    label = "originator（可选）",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            val preview = runCatching {
                Headers.Builder().also {
                    ClientIdentityHeaders.mergeInto(
                        builder = it,
                        profile = selected,
                        customUserAgent = userAgent,
                        customOriginator = originator,
                        customHeaders = customHeaders,
                        includeCodexOriginator = includeCodexOriginator,
                    )
                }.build()
            }.getOrNull()
            val previewError =
                error ?: if (preview == null) "自定义请求头无效，请检查供应商请求头配置" else null
            val previewText = previewError ?: listOf(
                "User-Agent: ${preview?.get("User-Agent") ?: "OkHttp 默认"}",
                "originator: ${preview?.get("originator") ?: "未设置"}",
            ).joinToString("\n")
            Text(text = "供应商身份头预览：\n$previewText", style = MiuixTheme.textStyles.footnote2)
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "仅调整客户端标识头，不改变接口协议、API Key 或账号权限；服务端是否接受由供应商决定。Codex 兼容标识适用于 Responses 兼容入口，不提供 Codex 登录态。供应商/模型自定义同名请求头仍有更高优先级。",
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}
