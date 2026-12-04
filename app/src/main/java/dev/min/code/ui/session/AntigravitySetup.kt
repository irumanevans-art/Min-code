package dev.min.code.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.min.code.R
import dev.min.code.core.antigravity.ANTIGRAVITY_EFFORT_LEVELS
import dev.min.code.core.antigravity.AcpSelectChoice
import dev.min.code.core.antigravity.AntigravityAuthMode
import dev.min.code.core.antigravity.AntigravityAuthStatus
import dev.min.code.core.antigravity.AntigravityConfig
import dev.min.code.core.antigravity.AntigravityPermissionMode
import dev.min.code.core.antigravity.AntigravityRuntime
import dev.min.code.core.engine.EngineKind
import dev.min.code.ui.components.InkButton
import dev.min.code.ui.components.InkButtonTone
import dev.min.code.ui.components.InkChip
import dev.min.code.ui.components.InkDivider
import dev.min.code.ui.components.InkLineProgress
import dev.min.code.ui.components.InkSheet
import dev.min.code.ui.components.InkTextButton
import dev.min.code.ui.components.InkTextField
import dev.min.code.ui.components.Notice
import dev.min.code.ui.components.NoticeTone
import dev.min.code.ui.components.SectionTitle
import dev.min.code.ui.theme.JetbrainsMono
import dev.min.code.ui.theme.sea
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Play

/** 开始面板上 Antigravity 一栏所需的状态与回调。 */
internal data class AntigravityStart(
    val status: AntigravityRuntime.Status,
    val config: AntigravityConfig,
    val onInstall: (forceUpdate: Boolean) -> Unit,
    val onOpenLogin: (enterprise: Boolean) -> Unit,
    val onOpenConnection: () -> Unit,
)

/**
 * Antigravity 选中时开始面板上的那一段：安装 / 更新、Google 登录或 API Key 连接、权限模式、继续最近会话与启动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AntigravityStartSection(
    antigravity: AntigravityStart,
    errorMessage: String?,
    modeId: String,
    onMode: (String) -> Unit,
    recentTitle: String?,
    onContinue: () -> Unit,
    onStart: () -> Unit,
) {
    val runtime = antigravity.status
    errorMessage?.let { Notice(text = it, tone = NoticeTone.Error, maxLines = 6) }
    if (!runtime.installed) {
        Notice(
            text = runtime.error ?: stringResource(R.string.antigravity_install_hint),
            tone = if (runtime.error != null) NoticeTone.Error else NoticeTone.Info,
        )
        if (runtime.busy && runtime.progress != null) {
            InkLineProgress(progress = runtime.progress, modifier = Modifier.fillMaxWidth())
        }
        InkButton(
            onClick = { antigravity.onInstall(false) },
            busy = runtime.busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.antigravity_install)) }
        return
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            runtime.version ?: stringResource(R.string.antigravity_installed),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = JetbrainsMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        InkTextButton(
            onClick = { antigravity.onInstall(true) },
            enabled = !runtime.busy,
        ) { Text(stringResource(R.string.antigravity_update)) }
    }
    if (runtime.busy && runtime.progress != null) {
        InkLineProgress(progress = runtime.progress, modifier = Modifier.fillMaxWidth())
    }
    runtime.error?.let { Notice(text = it, tone = NoticeTone.Error, maxLines = 4) }

    val statusText = antigravityAuthStatusText(runtime)
    if (!runtime.authenticated) {
        Notice(
            text = statusText ?: stringResource(R.string.antigravity_login_hint),
            tone = if (runtime.authStatus == AntigravityAuthStatus.SETTINGS_CORRUPT) NoticeTone.Error else NoticeTone.Warn,
        )
        if (antigravity.config.authMode.usesGoogleOAuth) {
            InkButton(
                onClick = {
                    antigravity.onOpenLogin(antigravity.config.authMode == AntigravityAuthMode.GOOGLE_ENTERPRISE)
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.antigravity_sign_in_google)) }
        }
    } else {
        val readyLabel = buildString {
            append(statusText ?: stringResource(R.string.antigravity_auth_ready))
            runtime.tierName?.takeIf { it.isNotBlank() }?.let { tier ->
                append(" · ")
                append(tier)
            }
        }
        Text(
            readyLabel,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    InkButton(
        onClick = antigravity.onOpenConnection,
        tone = InkButtonTone.Paper,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.antigravity_connection_open)) }

    SectionTitle(stringResource(R.string.antigravity_section_permissions))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AntigravityPermissionMode.entries.forEach { mode ->
            val labelRes = EngineUi.modeLabelRes(EngineKind.Antigravity, mode.wire)
            InkChip(
                label = labelRes?.let { stringResource(it) } ?: mode.defaultLabel,
                selected = mode.wire == modeId,
                onClick = { onMode(mode.wire) },
            )
        }
    }
    AntigravityPermissionMode.fromWire(modeId)?.let { mode ->
        EngineUi.modeDescRes(EngineKind.Antigravity, mode.wire)?.let { descRes ->
            Text(
                stringResource(descRes),
                style = MaterialTheme.typography.bodySmall,
                color = if (mode == AntigravityPermissionMode.AUTO) MaterialTheme.sea.vermilion else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    recentTitle?.let { title ->
        InkButton(
            onClick = onContinue,
            enabled = runtime.authenticated,
            tone = InkButtonTone.Paper,
            modifier = Modifier.fillMaxWidth(),
            icon = HugeIcons.ArrowTurnBackward,
        ) {
            Text(
                stringResource(R.string.session_continue_recent, title),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    InkButton(
        onClick = onStart,
        enabled = runtime.authenticated && !runtime.busy,
        modifier = Modifier.fillMaxWidth(),
        icon = HugeIcons.Play,
    ) { Text(stringResource(R.string.session_start_action)) }
}

/**
 * Antigravity 连接方式与默认偏好设置面板：
 * 官方直连 key 与自定义中转 key 严格分离存储与输入，绝不把官方 key 自动带入第三方中转端点。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AntigravityConnectionSheet(
    config: AntigravityConfig,
    knownModels: List<AcpSelectChoice> = emptyList(),
    onSave: (AntigravityConfig) -> Unit,
    onSignInGoogle: (enterprise: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var mode by remember(config.authMode) { mutableStateOf(config.authMode) }
    var officialApiKey by remember(config.officialApiKey) { mutableStateOf(config.officialApiKey) }
    var relayApiKey by remember(config.relayApiKey) { mutableStateOf(config.relayApiKey) }
    var relayBaseUrl by remember(config.relayBaseUrl) { mutableStateOf(config.relayBaseUrl) }
    var model by remember(config.model) { mutableStateOf(config.model) }
    var effort by remember(config.effort) { mutableStateOf(config.effort) }

    InkSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.antigravity_connection_title),
                style = MaterialTheme.typography.titleSmall,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                AntigravityAuthMode.entries.forEach { entry ->
                    InkChip(
                        label = stringResource(antigravityAuthLabelRes(entry)),
                        selected = mode == entry,
                        onClick = { mode = entry },
                    )
                }
            }
            when (mode) {
                AntigravityAuthMode.GOOGLE_ACCOUNT, AntigravityAuthMode.GOOGLE_ENTERPRISE -> {
                    Text(
                        stringResource(R.string.antigravity_auth_google_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    InkButton(
                        onClick = {
                            onSave(
                                config.copy(
                                    authMode = mode,
                                    model = model.trim(),
                                    effort = effort.trim(),
                                ),
                            )
                            onSignInGoogle(mode == AntigravityAuthMode.GOOGLE_ENTERPRISE)
                        },
                        tone = InkButtonTone.Paper,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.antigravity_sign_in_google)) }
                }
                AntigravityAuthMode.GEMINI_API_KEY -> {
                    InkTextField(
                        value = officialApiKey,
                        onValueChange = { officialApiKey = it },
                        label = stringResource(R.string.antigravity_api_key),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                AntigravityAuthMode.GEMINI_RELAY -> {
                    InkTextField(
                        value = relayApiKey,
                        onValueChange = { relayApiKey = it },
                        label = stringResource(R.string.antigravity_relay_api_key),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    InkTextField(
                        value = relayBaseUrl,
                        onValueChange = { relayBaseUrl = it },
                        label = stringResource(R.string.antigravity_base_url),
                        placeholder = "https://your-gemini-relay.example.com",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            InkDivider(brush = true)
            if (knownModels.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    InkChip(
                        label = stringResource(R.string.codex_effort_default),
                        selected = model.isBlank(),
                        onClick = { model = "" },
                    )
                    knownModels.forEach { choice ->
                        InkChip(
                            label = choice.name,
                            selected = model.equals(choice.id, ignoreCase = true),
                            onClick = { model = choice.id },
                        )
                    }
                }
            }
            InkTextField(
                value = model,
                onValueChange = { model = it },
                label = stringResource(R.string.antigravity_default_model),
                placeholder = "gemini-4-neon",
                singleLine = true,
                monospace = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.antigravity_default_effort),
                style = MaterialTheme.typography.labelMedium,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                InkChip(
                    label = stringResource(R.string.codex_effort_default),
                    selected = effort.isBlank(),
                    onClick = { effort = "" },
                )
                ANTIGRAVITY_EFFORT_LEVELS.forEach { level ->
                    InkChip(
                        label = level,
                        selected = effort == level,
                        onClick = { effort = level },
                        monospace = true,
                    )
                }
            }
            InkButton(
                onClick = {
                    onSave(
                        config.copy(
                            authMode = mode,
                            officialApiKey = officialApiKey.trim(),
                            relayApiKey = relayApiKey.trim(),
                            relayBaseUrl = relayBaseUrl.trim(),
                            model = model.trim(),
                            effort = effort.trim(),
                        ),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.antigravity_save_connection)) }
        }
    }
}

@Composable
internal fun antigravityAuthStatusText(status: AntigravityRuntime.Status): String? = when (status.authStatus) {
    AntigravityAuthStatus.READY -> stringResource(R.string.antigravity_auth_ready)
    AntigravityAuthStatus.API_KEY_MISSING -> stringResource(R.string.antigravity_status_api_key_missing)
    AntigravityAuthStatus.NOT_LOGGED_IN -> stringResource(R.string.antigravity_status_not_logged_in)
    AntigravityAuthStatus.SETTINGS_CORRUPT -> stringResource(R.string.antigravity_status_settings_corrupt)
    AntigravityAuthStatus.PROBE_FAILED -> status.authDetail?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.antigravity_status_probe_failed)
    AntigravityAuthStatus.UNKNOWN -> null
}

internal fun antigravityAuthLabelRes(mode: AntigravityAuthMode): Int = when (mode) {
    AntigravityAuthMode.GOOGLE_ACCOUNT -> R.string.antigravity_auth_google_personal
    AntigravityAuthMode.GOOGLE_ENTERPRISE -> R.string.antigravity_auth_google_enterprise
    AntigravityAuthMode.GEMINI_API_KEY -> R.string.antigravity_auth_api_key
    AntigravityAuthMode.GEMINI_RELAY -> R.string.antigravity_auth_relay
}
