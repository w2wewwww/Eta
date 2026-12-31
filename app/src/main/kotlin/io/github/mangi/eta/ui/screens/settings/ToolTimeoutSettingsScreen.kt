package io.github.mangi.eta.ui.screens.settings

import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLengthReject
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.tool.AgentToolTimeouts
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.AgentToolTimeoutSettings
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ToolTimeoutEntry(
    val modelName: String,
    val serverTitle: String?,
)

private data class ToolTimeoutDialogTarget(
    val modelName: String,
    val serverTitle: String?,
    val isDefault: Boolean,
)

/** 工具单次执行时限设置。仅编辑时读取最新偏好并提交，打开页面不会写配置。 */
@Composable
internal fun ToolTimeoutSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val servers by McpServerRepository.serversFlow().collectAsStateWithLifecycle(emptyList())
    var settings by remember { mutableStateOf(AgentToolTimeouts.settings()) }
    var query by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var defaultDialogShown by remember { mutableStateOf(false) }
    var toolDialogTarget by remember { mutableStateOf<ToolTimeoutDialogTarget?>(null) }
    val defaultValueInput = rememberTextFieldState(settings.defaultTimeoutSeconds.toString())
    val toolValueInput = rememberTextFieldState()

    DisposableEffect(Unit) {
        val preferences = Prefs.localAgentPreferences()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == Prefs.Keys.AGENT_TOOL_TIMEOUTS_JSON) {
                settings = AgentToolTimeouts.settings(changed)
            }
        }
        preferences?.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences?.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val mcpEntries = remember(servers) {
        McpRunSnapshot.fromServers(servers.map { it to null }).tools
            .sortedBy { it.modelName }
            .map { tool ->
                ToolTimeoutEntry(tool.modelName, tool.server.name)
            }
    }
    val configuredEntries = remember(settings.overrides.keys, mcpEntries) {
        (AgentToolTimeouts.configurableToolNames() + settings.overrides.keys)
            .filterNot { name -> mcpEntries.any { it.modelName == name } }
            .sorted()
            .map { name -> ToolTimeoutEntry(name, null) }
    }
    val entries = remember(mcpEntries, configuredEntries) {
        (mcpEntries + configuredEntries).distinctBy { it.modelName }
    }
    val normalizedQuery = query.trim().lowercase()
    val visibleEntries = remember(entries, normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            entries
        } else {
            entries.filter { entry ->
                entry.modelName.lowercase().contains(normalizedQuery) ||
                    entry.serverTitle?.lowercase()?.contains(normalizedQuery) == true
            }
        }
    }

    fun openDefaultDialog() {
        defaultValueInput.setTextAndPlaceCursorAtEnd(settings.defaultTimeoutSeconds.toString())
        defaultDialogShown = true
    }

    fun openToolDialog(entry: ToolTimeoutEntry) {
        val current = settings.overrideSeconds(entry.modelName)
        toolValueInput.setTextAndPlaceCursorAtEnd((current ?: settings.effectiveSeconds(entry.modelName)).toString())
        toolDialogTarget = ToolTimeoutDialogTarget(
            modelName = entry.modelName,
            serverTitle = entry.serverTitle,
            isDefault = current == null,
        )
    }

    fun resetToolOverride(entry: ToolTimeoutEntry) {
        if (busy || settings.overrideSeconds(entry.modelName) == null) return
        busy = true
        coroutineScope.launch {
            val latest = withContext(Dispatchers.IO) {
                AgentToolTimeouts.settings().withOverride(entry.modelName, null).normalized()
            }
            val saved = withContext(Dispatchers.IO) { AgentToolTimeouts.save(latest) }
            if (saved) settings = latest
            busy = false
            if (!saved) showToolTimeoutSaveFailed(context)
        }
    }

    fun saveDefault(value: Int) {
        if (busy || settings.defaultTimeoutSeconds == value) {
            defaultDialogShown = false
            return
        }
        busy = true
        coroutineScope.launch {
            // 每次提交都从持久化最新值派生，避免用打开页面时的旧快照覆盖其它修改。
            val latest = withContext(Dispatchers.IO) {
                AgentToolTimeouts.settings().copy(defaultTimeoutSeconds = value).normalized()
            }
            val saved = withContext(Dispatchers.IO) { AgentToolTimeouts.save(latest) }
            if (saved) settings = latest
            busy = false
            defaultDialogShown = false
            if (!saved) showToolTimeoutSaveFailed(context)
        }
    }

    fun saveToolOverride(target: ToolTimeoutDialogTarget, value: Int) {
        if (busy) return
        val current = settings.overrideSeconds(target.modelName)
        if (current == value) {
            toolDialogTarget = null
            return
        }
        busy = true
        coroutineScope.launch {
            val latest = withContext(Dispatchers.IO) {
                AgentToolTimeouts.settings().withOverride(target.modelName, value).normalized()
            }
            val saved = withContext(Dispatchers.IO) { AgentToolTimeouts.save(latest) }
            if (saved) settings = latest
            busy = false
            toolDialogTarget = null
            if (!saved) showToolTimeoutSaveFailed(context)
        }
    }

    val defaultValueSummary = if (settings.defaultTimeoutSeconds == 0) {
        stringResource(R.string.settings_tool_timeout_unlimited)
    } else {
        stringResource(R.string.settings_tool_timeout_seconds, settings.defaultTimeoutSeconds)
    }

    ScaffoldPage(
        title = stringResource(R.string.settings_tool_timeouts_title),
        onBack = onBack,
        overlay = {
            val parsedDefaultValue = defaultValueInput.text.toString().toIntOrNull()
            GlassDialog(
                show = defaultDialogShown,
                backdrop = currentGlassOverlayBackdrop(),
                title = stringResource(R.string.settings_tool_timeout_default),
                summary = stringResource(R.string.settings_tool_timeout_dialog_summary),
                onDismissRequest = { defaultDialogShown = false },
            ) {
                ToolTimeoutNumberInput(defaultValueInput)
                ToolTimeoutDialogActions(
                    busy = busy,
                    parsedValue = parsedDefaultValue,
                    onCancel = { defaultDialogShown = false },
                    onConfirm = { parsedDefaultValue?.let(::saveDefault) },
                )
            }

            val target = toolDialogTarget
            val parsedToolValue = toolValueInput.text.toString().toIntOrNull()
            val retainedToolTarget = target
            if (target != null) {
                GlassDialog(
                    show = true,
                    backdrop = currentGlassOverlayBackdrop(),
                    title = if (target.serverTitle == null) {
                        stringResource(
                            R.string.settings_tool_timeout_dialog,
                            target.modelName,
                        )
                    } else {
                        stringResource(
                            R.string.settings_tool_timeout_dialog,
                            "${target.serverTitle} · ${target.modelName}",
                        )
                    },
                    summary = stringResource(R.string.settings_tool_timeout_dialog_summary),
                    onDismissRequest = { toolDialogTarget = null },
                ) {
                    ToolTimeoutNumberInput(toolValueInput)
                    if (retainedToolTarget != null) {
                        ArrowPreference(
                            title = stringResource(R.string.settings_tool_timeout_reset),
                            summary = settings.withOverride(retainedToolTarget.modelName, null)
                                .effectiveSeconds(retainedToolTarget.modelName).let { inherited ->
                                    if (inherited == 0) stringResource(R.string.settings_tool_timeout_unlimited)
                                    else stringResource(R.string.settings_tool_timeout_seconds, inherited)
                                },
                            enabled = !busy && !retainedToolTarget.isDefault,
                            onClick = {
                                toolDialogTarget = null
                                resetToolOverride(ToolTimeoutEntry(retainedToolTarget.modelName, retainedToolTarget.serverTitle))
                            },
                        )
                    }
                    ToolTimeoutDialogActions(
                        busy = busy,
                        parsedValue = parsedToolValue,
                        onCancel = { toolDialogTarget = null },
                        onConfirm = {
                            target?.let { parsedToolValue?.let { value -> saveToolOverride(it, value) } }
                        },
                    )
                }
            }
        },
    ) {
        item(key = "tool_timeouts_description") {
            FooterHint(text = stringResource(R.string.settings_tool_timeouts_description))
        }
        item(key = "tool_timeouts_default") {
            ToolTimeoutGroupCard {
                ArrowPreference(
                    title = stringResource(R.string.settings_tool_timeout_default),
                    summary = defaultValueSummary,
                    enabled = !busy,
                    onClick = { openDefaultDialog() },
                )
            }
        }
        item(key = "tool_timeouts_search") {
            val searchState = rememberDraftTextFieldState(query, { query = it })
            TextField(
                state = searchState,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
                label = stringResource(R.string.settings_tool_timeout_search),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
        }
        if (visibleEntries.isEmpty()) {
            item(key = "tool_timeouts_empty") {
                FooterHint(text = stringResource(R.string.settings_tool_timeout_no_match))
            }
        } else {
            visibleEntries.forEach { entry ->
                item(key = "tool_timeout_${entry.modelName}") {
                    ToolTimeoutGroupCard {
                        val customTimeout = settings.overrideSeconds(entry.modelName)
                        val effective = settings.effectiveSeconds(entry.modelName)
                        ArrowPreference(
                            title = if (entry.serverTitle == null) {
                                entry.modelName
                            } else {
                                "${entry.serverTitle} · ${entry.modelName}"
                            },
                            summary = buildString {
                                if (effective == 0) {
                                    append(stringResource(R.string.settings_tool_timeout_unlimited))
                                } else {
                                    append(stringResource(R.string.settings_tool_timeout_seconds, effective))
                                }
                                append(" · ")
                                append(
                                    stringResource(
                                        if (customTimeout == null) {
                                            R.string.settings_tool_timeout_inherited
                                        } else {
                                            R.string.settings_tool_timeout_override
                                        },
                                    ),
                                )
                            },
                            enabled = !busy,
                            onClick = { openToolDialog(entry) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolTimeoutGroupCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
    ) {
        content()
    }
}

@Composable
private fun ToolTimeoutNumberInput(state: TextFieldState) {
    TextField(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        lineLimits = TextFieldLineLimits.SingleLine,
        inputTransformation = ToolTimeoutDigitsOnlyTransformation.maxLengthReject(5),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
private fun ToolTimeoutDialogActions(
    busy: Boolean,
    parsedValue: Int?,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val valid = parsedValue != null &&
        parsedValue in AgentToolTimeoutSettings.MIN_TIMEOUT_SECONDS..AgentToolTimeoutSettings.MAX_TIMEOUT_SECONDS
    DialogActions(
        modifier = Modifier.padding(top = 16.dp),
        confirmText = stringResource(R.string.action_save),
        confirmEnabled = valid && !busy,
        cancelEnabled = !busy,
        onCancel = onCancel,
        onConfirm = onConfirm,
    )
    if (!busy && !valid) {
        Text(
            text = stringResource(R.string.settings_tool_timeout_invalid),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

private fun showToolTimeoutSaveFailed(context: Context) {
    Toast.makeText(
        context.applicationContext,
        context.getString(R.string.settings_write_failed),
        Toast.LENGTH_SHORT,
    ).show()
}

private val ToolTimeoutDigitsOnlyTransformation = InputTransformation {
    if (!asCharSequence().all(Char::isDigit)) revertAllChanges()
}