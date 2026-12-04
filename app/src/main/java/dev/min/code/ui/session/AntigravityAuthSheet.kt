package dev.min.code.ui.session

import android.content.ClipboardManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.min.code.R
import dev.min.code.core.antigravity.AntigravityAuth
import dev.min.code.core.antigravity.AntigravityLoginFailure
import dev.min.code.core.antigravity.AntigravityLoginState
import dev.min.code.ui.components.InkButton
import dev.min.code.ui.components.InkButtonTone
import dev.min.code.ui.components.InkDivider
import dev.min.code.ui.components.InkSegmented
import dev.min.code.ui.components.InkSheet
import dev.min.code.ui.components.InkSpinner
import dev.min.code.ui.components.InkTextButton
import dev.min.code.ui.components.InkTextField
import dev.min.code.ui.components.Notice
import dev.min.code.ui.components.NoticeTone
import dev.min.code.ui.components.RikkaConfirmDialog
import dev.min.code.ui.components.Seal
import dev.min.code.ui.components.openInExternalBrowser
import dev.min.code.ui.theme.InkMotion
import dev.min.code.ui.theme.seaInk
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick01
import org.koin.compose.koinInject

/**
 * Antigravity Google 账号登录面板：照着 [AntigravityAuth.login] 画，支持两种安全登录路径：
 * 1. 默认浏览器 OAuth 回调（Chrome Custom Tab → localhost 回调给 proot 里的 `agy`）；
 * 2. 无回调兜底验证码模式（`agy acp --login`，在浏览器完成授权后把一次性验证码粘回这里）。
 *
 * Min 本身绝不解析、存储或转发 Google 订阅凭证，浏览器始终走外部 Custom Tab。
 */
@Composable
fun AntigravityAuthSheet(
    initialEnterprise: Boolean = false,
    onDismiss: () -> Unit,
    auth: AntigravityAuth = koinInject(),
) {
    val state by auth.login.collectAsStateWithLifecycle()
    val inProgress by auth.active.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var enterprise by rememberSaveable { mutableStateOf(initialEnterprise) }
    var useCodeMode by rememberSaveable { mutableStateOf(false) }
    var askCancel by remember { mutableStateOf(false) }
    var noBrowser by remember { mutableStateOf(false) }
    var authCode by rememberSaveable { mutableStateOf("") }
    var started by rememberSaveable { mutableStateOf(false) }
    var lastOpenedUrl by rememberSaveable { mutableStateOf<String?>(null) }

    fun finish() {
        auth.acknowledge()
        onDismiss()
    }

    fun close() {
        if (inProgress) askCancel = true else finish()
    }

    LaunchedEffect(Unit) {
        // 切到外部浏览器返回、或 Activity 重建时若登录仍在进行中（含等待粘贴验证码），绝不中断并重开
        if (!auth.active.value) {
            auth.acknowledge()
            if (useCodeMode && !enterprise) {
                auth.startCodeLogin()
            } else {
                auth.startBrowserLogin(enterprise = enterprise)
            }
        }
    }

    LaunchedEffect(state) {
        when (val s = state) {
            AntigravityLoginState.Idle -> if (started) onDismiss()
            is AntigravityLoginState.Browser -> {
                started = true
                useCodeMode = false
                if (lastOpenedUrl != s.url) {
                    lastOpenedUrl = s.url
                    noBrowser = !context.openInExternalBrowser(s.url)
                }
            }
            is AntigravityLoginState.CodeEntry -> {
                started = true
                useCodeMode = true
                if (lastOpenedUrl != s.url) {
                    lastOpenedUrl = s.url
                    noBrowser = !context.openInExternalBrowser(s.url)
                }
            }
            AntigravityLoginState.Starting, AntigravityLoginState.Verifying -> started = true
            AntigravityLoginState.Done -> {
                delay(DONE_LINGER_MS)
                finish()
            }
            is AntigravityLoginState.Failed -> Unit
        }
    }

    val inProgressNow by rememberUpdatedState(inProgress)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { target ->
            if (target == SheetValue.Hidden && inProgressNow) {
                askCancel = true
                false
            } else {
                true
            }
        },
    )

    InkSheet(onDismissRequest = ::finish, sheetState = sheetState) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Seal()
                Text(stringResource(R.string.antigravity_login_title), style = MaterialTheme.typography.titleMedium)
            }

            InkSegmented(
                options = listOf(
                    stringResource(R.string.antigravity_auth_google_personal),
                    stringResource(R.string.antigravity_auth_google_enterprise),
                ),
                selected = if (enterprise) 1 else 0,
                enabled = state != AntigravityLoginState.Verifying,
                onSelect = { index ->
                    val next = index == 1
                    if (next != enterprise) {
                        enterprise = next
                        if (next) useCodeMode = false
                        lastOpenedUrl = null
                        authCode = ""
                        auth.startBrowserLogin(enterprise = next)
                    }
                },
            )

            if (!enterprise) {
                InkSegmented(
                    options = listOf(
                        stringResource(R.string.antigravity_login_method_browser),
                        stringResource(R.string.antigravity_login_method_code),
                    ),
                    selected = if (useCodeMode) 1 else 0,
                    enabled = state != AntigravityLoginState.Verifying,
                    onSelect = { index ->
                        val nextCode = index == 1
                        if (nextCode != useCodeMode) {
                            useCodeMode = nextCode
                            lastOpenedUrl = null
                            authCode = ""
                            if (nextCode) auth.startCodeLogin() else auth.startBrowserLogin(enterprise = false)
                        }
                    },
                )
            }

            AnimatedContent(
                targetState = state,
                transitionSpec = { InkMotion.enter togetherWith InkMotion.exit },
                contentKey = { it::class },
                label = "antigravityLogin",
            ) { s ->
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (s) {
                        AntigravityLoginState.Idle, AntigravityLoginState.Starting -> {
                            WaitingRow(stringResource(R.string.antigravity_login_starting))
                            ActionRow {
                                InkButton(onClick = ::close, tone = InkButtonTone.Paper) {
                                    Text(stringResource(R.string.common_cancel))
                                }
                            }
                        }
                        is AntigravityLoginState.Browser -> {
                            WaitingRow(stringResource(R.string.antigravity_login_browser))
                            if (noBrowser) {
                                Notice(stringResource(R.string.antigravity_login_no_browser), tone = NoticeTone.Warn)
                            }
                            if (!enterprise) {
                                InkTextButton(
                                    onClick = {
                                        lastOpenedUrl = null
                                        authCode = ""
                                        auth.startCodeLogin()
                                    },
                                ) {
                                    Text(stringResource(R.string.antigravity_login_switch_code))
                                }
                            }
                            ActionRow {
                                InkButton(onClick = ::close, tone = InkButtonTone.Paper) {
                                    Text(stringResource(R.string.common_cancel))
                                }
                                InkButton(onClick = { noBrowser = !context.openInExternalBrowser(s.url) }) {
                                    Text(stringResource(R.string.antigravity_login_reopen))
                                }
                            }
                        }
                        is AntigravityLoginState.CodeEntry -> {
                            Text(
                                stringResource(R.string.antigravity_login_code_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (noBrowser) {
                                Notice(stringResource(R.string.antigravity_login_no_browser), tone = NoticeTone.Warn)
                            }
                            InkTextField(
                                value = authCode,
                                onValueChange = { authCode = it },
                                label = stringResource(R.string.antigravity_login_code_label),
                                placeholder = stringResource(R.string.antigravity_login_code_placeholder),
                                singleLine = false,
                                maxLines = 3,
                                monospace = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                InkTextButton(
                                    onClick = {
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        val clip = cm?.primaryClip
                                            ?.takeIf { it.itemCount > 0 }
                                            ?.getItemAt(0)
                                            ?.coerceToText(context)
                                            ?.toString()
                                            ?.trim()
                                        if (!clip.isNullOrEmpty()) authCode = clip
                                    },
                                    enabled = !s.submitting,
                                ) {
                                    Text(stringResource(R.string.antigravity_login_code_paste))
                                }
                                InkTextButton(
                                    onClick = { noBrowser = !context.openInExternalBrowser(s.url) },
                                ) {
                                    Text(stringResource(R.string.antigravity_login_reopen))
                                }
                            }
                            ActionRow {
                                InkButton(onClick = ::close, tone = InkButtonTone.Paper) {
                                    Text(stringResource(R.string.common_cancel))
                                }
                                InkButton(
                                    onClick = { auth.submitAuthCode(authCode) },
                                    enabled = authCode.isNotBlank() && !s.submitting,
                                    busy = s.submitting,
                                ) {
                                    Text(stringResource(R.string.antigravity_login_code_submit))
                                }
                            }
                        }
                        AntigravityLoginState.Verifying -> WaitingRow(stringResource(R.string.antigravity_login_verifying))
                        AntigravityLoginState.Done -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(HugeIcons.Tick01, null, Modifier.size(18.dp).seaInk())
                                Text(stringResource(R.string.antigravity_login_done), style = MaterialTheme.typography.bodyMedium)
                            }
                            ActionRow {
                                InkButton(onClick = ::finish) {
                                    Text(stringResource(R.string.antigravity_login_done_action))
                                }
                            }
                        }
                        is AntigravityLoginState.Failed -> {
                            Notice(
                                text = s.detail?.takeIf { it.isNotBlank() } ?: stringResource(failureText(s.reason)),
                                tone = NoticeTone.Error,
                            )
                            if (!enterprise) {
                                InkTextButton(
                                    onClick = {
                                        lastOpenedUrl = null
                                        authCode = ""
                                        auth.startCodeLogin()
                                    },
                                ) {
                                    Text(stringResource(R.string.antigravity_login_switch_code))
                                }
                            }
                            ActionRow {
                                InkButton(onClick = ::finish, tone = InkButtonTone.Paper) {
                                    Text(stringResource(R.string.common_close))
                                }
                                InkButton(
                                    onClick = {
                                        lastOpenedUrl = null
                                        auth.startBrowserLogin(enterprise = enterprise)
                                    },
                                ) {
                                    Text(stringResource(R.string.antigravity_login_retry))
                                }
                            }
                        }
                    }
                }
            }

            InkDivider()
            Text(
                stringResource(R.string.antigravity_login_footnote),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    RikkaConfirmDialog(
        show = askCancel,
        title = stringResource(R.string.antigravity_login_cancel_title),
        confirmText = stringResource(R.string.antigravity_login_cancel_confirm),
        dismissText = stringResource(R.string.antigravity_login_keep_waiting),
        destructive = false,
        onConfirm = {
            askCancel = false
            auth.cancelLogin()
            onDismiss()
        },
        onDismiss = { askCancel = false },
    ) {
        Text(stringResource(R.string.antigravity_login_cancel_body))
    }
}

@Composable
private fun WaitingRow(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        InkSpinner(size = 16.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ActionRow(content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

private fun failureText(reason: AntigravityLoginFailure): Int = when (reason) {
    AntigravityLoginFailure.CLI_MISSING -> R.string.antigravity_login_failed_cli_missing
    AntigravityLoginFailure.NO_URL -> R.string.antigravity_login_failed_no_url
    AntigravityLoginFailure.TIMEOUT -> R.string.antigravity_login_failed_timeout
    AntigravityLoginFailure.NOT_LOGGED_IN -> R.string.antigravity_login_failed_not_logged_in
    AntigravityLoginFailure.ERROR -> R.string.antigravity_login_failed_generic
}

private const val DONE_LINGER_MS = 1_500L
