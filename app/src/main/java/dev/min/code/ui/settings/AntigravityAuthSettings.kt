package dev.min.code.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.min.code.R
import dev.min.code.core.antigravity.AntigravityAuthMode
import dev.min.code.core.settings.AppSettings
import dev.min.code.ui.components.InkButton
import dev.min.code.ui.components.InkButtonTone
import dev.min.code.ui.components.InkTextButton
import dev.min.code.ui.components.LocalToaster
import dev.min.code.ui.components.Notice
import dev.min.code.ui.components.NoticeTone
import dev.min.code.ui.components.RikkaConfirmDialog
import dev.min.code.ui.components.SectionTitle
import dev.min.code.ui.components.ToastType
import dev.min.code.ui.session.AntigravityAuthSheet
import dev.min.code.ui.session.AntigravityConnectionSheet
import dev.min.code.ui.session.antigravityAuthLabelRes
import dev.min.code.ui.session.antigravityAuthStatusText
import dev.min.code.ui.theme.InkMotion
import dev.min.code.ui.theme.JetbrainsMono

/**
 * 设置 → 连接 中的 Antigravity（反重力）认证与安装管理段。
 */
@Composable
internal fun AntigravityAuthSettings(vm: SettingsVM, settings: AppSettings) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val status by vm.antigravityStatus.collectAsStateWithLifecycle()
    val authBusy by vm.antigravityAuthBusy.collectAsStateWithLifecycle()
    val logoutFailed by vm.antigravityLogoutFailed.collectAsStateWithLifecycle()
    var showLogin by rememberSaveable { mutableStateOf(false) }
    var loginEnterprise by rememberSaveable { mutableStateOf(false) }
    var showConnection by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    val config = settings.antigravity

    LaunchedEffect(Unit) { vm.refreshAntigravity() }

    SectionTitle(stringResource(R.string.settings_antigravity_title))
    Text(
        buildString {
            append(stringResource(antigravityAuthLabelRes(config.authMode)))
            status.version?.let { append(" · ").append(it) }
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    antigravityAuthStatusText(status)?.let { line ->
        Text(
            line,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = if (status.authenticated) MaterialTheme.typography.labelSmall.fontFamily else JetbrainsMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (!status.installed) {
        InkButton(
            onClick = { vm.installAntigravity(false) },
            busy = status.busy,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.antigravity_install)) }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (config.authMode.usesGoogleOAuth) {
                InkButton(
                    onClick = {
                        vm.dismissAntigravityLogoutFailed()
                        loginEnterprise = config.authMode == AntigravityAuthMode.GOOGLE_ENTERPRISE
                        showLogin = true
                    },
                    tone = if (status.authenticated) InkButtonTone.Paper else InkButtonTone.Ink,
                    enabled = !authBusy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(
                            if (status.authenticated) R.string.antigravity_relogin_google
                            else R.string.antigravity_sign_in_google,
                        ),
                    )
                }
            }
            InkButton(
                onClick = { showConnection = true },
                tone = InkButtonTone.Paper,
                enabled = !authBusy,
                modifier = Modifier.weight(1f),
            ) { Text(stringResource(R.string.antigravity_connection_open)) }
        }
    }

    AnimatedVisibility(visible = logoutFailed, enter = InkMotion.enter, exit = InkMotion.exit) {
        Notice(
            text = stringResource(R.string.settings_antigravity_logout_failed),
            tone = NoticeTone.Error,
            action = {
                InkTextButton(onClick = vm::dismissAntigravityLogoutFailed) {
                    Text(stringResource(R.string.common_got_it))
                }
            },
        )
    }

    AnimatedVisibility(
        visible = status.installed && status.authenticated && config.authMode.usesGoogleOAuth,
        enter = InkMotion.expand,
        exit = InkMotion.collapse,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            InkButton(
                onClick = { confirmLogout = true },
                tone = InkButtonTone.Paper,
                busy = authBusy,
            ) { Text(stringResource(R.string.settings_antigravity_logout)) }
            Text(
                stringResource(R.string.settings_antigravity_logout_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showLogin) {
        AntigravityAuthSheet(
            initialEnterprise = loginEnterprise,
            onDismiss = {
                showLogin = false
                vm.refreshAntigravity()
            },
        )
    }
    if (showConnection) {
        AntigravityConnectionSheet(
            config = config,
            knownModels = status.knownModels,
            onSave = {
                vm.saveAntigravityConfig(it)
                showConnection = false
            },
            onSignInGoogle = { enterprise ->
                showConnection = false
                loginEnterprise = enterprise
                showLogin = true
            },
            onDismiss = { showConnection = false },
        )
    }

    RikkaConfirmDialog(
        show = confirmLogout,
        title = stringResource(R.string.settings_antigravity_logout_title),
        confirmText = stringResource(R.string.settings_antigravity_logout),
        dismissText = stringResource(R.string.common_cancel),
        destructive = false,
        onConfirm = {
            confirmLogout = false
            val done = context.getString(R.string.settings_antigravity_logout_done)
            vm.logoutAntigravity(onSignedOut = { toaster.show(done, ToastType.Success) })
        },
        onDismiss = { confirmLogout = false },
    ) {
        Text(stringResource(R.string.settings_antigravity_logout_body))
    }
}
