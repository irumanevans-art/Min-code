package dev.min.code.ui.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.min.code.R
import dev.min.code.core.antigravity.AntigravityConfigStore
import dev.min.code.core.settings.SettingsStore
import dev.min.code.ui.components.InkButton
import dev.min.code.ui.components.InkButtonTone
import dev.min.code.ui.components.InkDivider
import dev.min.code.ui.components.InkIconButton
import dev.min.code.ui.components.InkSegmented
import dev.min.code.ui.components.InkSheet
import dev.min.code.ui.components.InkTextField
import dev.min.code.ui.components.Notice
import dev.min.code.ui.components.NoticeTone
import dev.min.code.ui.components.RikkaConfirmDialog
import dev.min.code.ui.components.SectionTitle
import dev.min.code.ui.theme.JetbrainsMono
import dev.min.code.ui.theme.sea
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete02
import org.koin.compose.koinInject

/**
 * Antigravity（反重力）原生配置面板：对应 `/mcp`、`/memory`、`/skills`、`/config`。
 *
 * 直接读写官方 `agy` 在 rootfs 里的原生配置文件：
 * - MCP：`~/.gemini/antigravity/mcp_config.json`（外加展示 Min 内置的 `min-device` 手机操控状态）；
 * - 规则与记忆：`~/.gemini/GEMINI.md`、`工作区/AGENTS.md`、`工作区/GEMINI.md`；
 * - Skills：扫描全局与工作区 `.agents/skills` 与 `antigravity/skills`，点一下直接填入输入框。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AntigravityConfigSheet(
    command: LocalSlash,
    cwd: String,
    onPickSkill: (String) -> Unit,
    onOpenConnection: () -> Unit,
    onOpenLogin: () -> Unit,
    onDismiss: () -> Unit,
    store: AntigravityConfigStore = koinInject(),
    settingsStore: SettingsStore = koinInject(),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var deviceMcpEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { deviceMcpEnabled = settingsStore.current().controlDevice }
    var tab by remember(command) {
        mutableStateOf(
            when (command) {
                LocalSlash.MCP -> 0
                LocalSlash.MEMORY -> 1
                LocalSlash.SKILLS -> 2
                else -> 3
            },
        )
    }

    InkSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionTitle(stringResource(R.string.antigravity_config_title))
            InkSegmented(
                options = listOf(
                    "MCP",
                    stringResource(R.string.antigravity_config_tab_memory),
                    "Skills",
                    stringResource(R.string.antigravity_config_tab_account),
                ),
                selected = tab,
                onSelect = { tab = it },
            )
            when (tab) {
                0 -> AntigravityMcpSection(store = store, deviceMcpEnabled = deviceMcpEnabled)
                1 -> AntigravityMemorySection(store = store, cwd = cwd)
                2 -> AntigravitySkillsSection(
                    store = store,
                    cwd = cwd,
                    onPick = { name ->
                        onPickSkill(name)
                        onDismiss()
                    },
                )
                else -> AntigravityAccountQuickSection(
                    onOpenConnection = {
                        onDismiss()
                        onOpenConnection()
                    },
                    onOpenLogin = {
                        onDismiss()
                        onOpenLogin()
                    },
                )
            }
        }
    }
}

@Composable
private fun AntigravityMcpSection(
    store: AntigravityConfigStore,
    deviceMcpEnabled: Boolean,
) {
    val scope = rememberCoroutineScope()
    var servers by remember { mutableStateOf<List<AntigravityConfigStore.McpServerEntry>>(emptyList()) }
    var editing by remember { mutableStateOf<AntigravityConfigStore.McpServerEntry?>(null) }
    var editingOriginalName by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<AntigravityConfigStore.McpServerEntry?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { servers = store.loadMcpServers() }

    if (deviceMcpEnabled) {
        Notice(
            text = stringResource(R.string.antigravity_config_device_mcp_on),
            tone = NoticeTone.Info,
        )
    }
    errorMsg?.let { Notice(text = it, tone = NoticeTone.Error) }

    val cur = editing
    if (cur != null) {
        var name by remember(cur) { mutableStateOf(cur.name) }
        var isHttp by remember(cur) { mutableStateOf(cur.type == AntigravityConfigStore.TYPE_HTTP) }
        var command by remember(cur) { mutableStateOf(cur.command) }
        var argsText by remember(cur) { mutableStateOf(cur.args.joinToString(" ")) }
        var url by remember(cur) { mutableStateOf(cur.url) }

        InkTextField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.antigravity_config_mcp_name),
            singleLine = true,
            monospace = true,
            modifier = Modifier.fillMaxWidth(),
        )
        InkSegmented(
            options = listOf("stdio", "http"),
            selected = if (isHttp) 1 else 0,
            onSelect = { isHttp = it == 1 },
        )
        if (isHttp) {
            InkTextField(
                value = url,
                onValueChange = { url = it },
                label = "URL",
                placeholder = "https://example.com/mcp",
                singleLine = true,
                monospace = true,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            InkTextField(
                value = command,
                onValueChange = { command = it },
                label = stringResource(R.string.config_mcp_command),
                placeholder = "npx",
                singleLine = true,
                monospace = true,
                modifier = Modifier.fillMaxWidth(),
            )
            InkTextField(
                value = argsText,
                onValueChange = { argsText = it },
                label = stringResource(R.string.config_mcp_args),
                placeholder = "-y @modelcontextprotocol/server-filesystem /workspace",
                singleLine = true,
                monospace = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            InkButton(onClick = { editing = null; errorMsg = null }, tone = InkButtonTone.Paper) {
                Text(stringResource(R.string.common_cancel))
            }
            InkButton(
                onClick = {
                    val next = AntigravityConfigStore.McpServerEntry(
                        name = name.trim(),
                        type = if (isHttp) AntigravityConfigStore.TYPE_HTTP else AntigravityConfigStore.TYPE_STDIO,
                        command = command.trim(),
                        args = argsText.trim().split(ARGS_WHITESPACE_REGEX).filter { it.isNotEmpty() },
                        url = url.trim(),
                        env = cur.env,
                        headers = cur.headers,
                    )
                    scope.launch {
                        store.saveMcpServer(next, editingOriginalName).onSuccess {
                            servers = store.loadMcpServers()
                            editing = null
                            errorMsg = null
                        }.onFailure { err ->
                            errorMsg = err.message ?: "Save failed"
                        }
                    }
                },
                enabled = name.isNotBlank() && if (isHttp) url.isNotBlank() else command.isNotBlank(),
            ) {
                Text(stringResource(R.string.common_save))
            }
        }
        return
    }

    Text(
        stringResource(R.string.antigravity_config_mcp_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (servers.isEmpty()) {
        Text(
            stringResource(R.string.config_mcp_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        servers.forEach { server ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        editingOriginalName = server.name
                        editing = server
                    }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(server.name, style = MaterialTheme.typography.bodyMedium, fontFamily = JetbrainsMono)
                    Text(
                        "${server.type} · ${server.summary}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                InkIconButton(
                    icon = HugeIcons.Delete02,
                    contentDescription = stringResource(R.string.common_delete),
                    onClick = { pendingDelete = server },
                    tint = MaterialTheme.sea.vermilion,
                    size = 36.dp,
                    iconSize = 16.dp,
                )
            }
            InkDivider()
        }
    }
    InkButton(
        onClick = {
            editingOriginalName = null
            editing = AntigravityConfigStore.McpServerEntry(name = "")
        },
        tone = InkButtonTone.Paper,
        icon = HugeIcons.Add01,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.config_mcp_add)) }

    pendingDelete?.let { target ->
        RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.antigravity_config_mcp_delete_title, target.name),
            confirmText = stringResource(R.string.common_delete),
            dismissText = stringResource(R.string.common_cancel),
            onConfirm = {
                scope.launch {
                    store.deleteMcpServer(target.name)
                    servers = store.loadMcpServers()
                    pendingDelete = null
                }
            },
            onDismiss = { pendingDelete = null },
        ) {
            Text(stringResource(R.string.antigravity_config_mcp_delete_body, target.name))
        }
    }
}

@Composable
private fun AntigravityMemorySection(
    store: AntigravityConfigStore,
    cwd: String,
) {
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(AntigravityConfigStore.MemoryTarget.PROJECT_AGENTS) }
    var text by remember { mutableStateOf("") }
    var savedHint by remember { mutableStateOf(false) }

    LaunchedEffect(target, cwd) {
        savedHint = false
        text = store.readMemory(target, cwd)
    }

    InkSegmented(
        options = listOf("AGENTS.md", "GEMINI.md", "~/.gemini/GEMINI.md"),
        selected = when (target) {
            AntigravityConfigStore.MemoryTarget.PROJECT_AGENTS -> 0
            AntigravityConfigStore.MemoryTarget.PROJECT_GEMINI -> 1
            AntigravityConfigStore.MemoryTarget.GLOBAL_GEMINI -> 2
        },
        onSelect = { idx ->
            target = when (idx) {
                0 -> AntigravityConfigStore.MemoryTarget.PROJECT_AGENTS
                1 -> AntigravityConfigStore.MemoryTarget.PROJECT_GEMINI
                else -> AntigravityConfigStore.MemoryTarget.GLOBAL_GEMINI
            }
        },
    )
    Text(
        stringResource(R.string.antigravity_config_memory_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    InkTextField(
        value = text,
        onValueChange = { text = it; savedHint = false },
        label = when (target) {
            AntigravityConfigStore.MemoryTarget.PROJECT_AGENTS -> "$cwd/AGENTS.md"
            AntigravityConfigStore.MemoryTarget.PROJECT_GEMINI -> "$cwd/GEMINI.md"
            AntigravityConfigStore.MemoryTarget.GLOBAL_GEMINI -> "~/.gemini/GEMINI.md"
        },
        singleLine = false,
        maxLines = 12,
        monospace = true,
        modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
    )
    if (savedHint) {
        Notice(text = stringResource(R.string.antigravity_config_saved), tone = NoticeTone.Info)
    }
    InkButton(
        onClick = {
            scope.launch {
                store.writeMemory(target, cwd, text).onSuccess { savedHint = true }
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.common_save)) }
}

@Composable
private fun AntigravitySkillsSection(
    store: AntigravityConfigStore,
    cwd: String,
    onPick: (String) -> Unit,
) {
    var skills by remember { mutableStateOf<List<AntigravityConfigStore.SkillEntry>>(emptyList()) }
    LaunchedEffect(cwd) { skills = store.listSkills(cwd) }

    Text(
        stringResource(R.string.antigravity_config_skills_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (skills.isEmpty()) {
        Text(
            stringResource(R.string.antigravity_config_skills_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    skills.forEach { skill ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onPick(skill.name) }
                .padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("/${skill.name}", style = MaterialTheme.typography.bodyMedium, fontFamily = JetbrainsMono)
                Text(
                    skill.scope,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (skill.description.isNotBlank()) {
                Text(
                    skill.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        InkDivider()
    }
}

@Composable
private fun AntigravityAccountQuickSection(
    onOpenConnection: () -> Unit,
    onOpenLogin: () -> Unit,
) {
    Text(
        stringResource(R.string.antigravity_config_account_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    InkButton(
        onClick = onOpenLogin,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.antigravity_sign_in_google)) }
    InkButton(
        onClick = onOpenConnection,
        tone = InkButtonTone.Paper,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.antigravity_connection_open)) }
}

private val ARGS_WHITESPACE_REGEX = Regex("\\s+")
