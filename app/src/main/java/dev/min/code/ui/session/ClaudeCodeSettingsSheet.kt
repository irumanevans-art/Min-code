package dev.min.code.ui.session

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.min.code.R
import dev.min.code.core.claudecode.ClaudeCodeManager
import dev.min.code.core.claudecode.ClaudeCodeModelCatalog
import dev.min.code.core.claudecode.ClaudeCodePermissionMode
import dev.min.code.core.claudecode.ReasoningLevel
import dev.min.code.core.engine.AgentSessionState
import dev.min.code.core.engine.Choice
import dev.min.code.core.engine.EngineCapabilities
import dev.min.code.core.engine.SettingsView
import dev.min.code.core.engine.SlashCommandView
import dev.min.code.core.engine.claude.ClaudeStateMapper
import dev.min.code.ui.components.InkButton
import dev.min.code.ui.components.InkButtonTone
import dev.min.code.ui.components.InkChip
import dev.min.code.ui.components.InkDivider
import dev.min.code.ui.theme.sea

/**
 * 会话设置：模型 / 权限模式 / 思考强度 / 提示缓存 / 工作目录 / 斜杠命令。
 *
 * ## 为什么合并成一个面板
 *
 * 之前这几样是底栏上五到七个横向滚动的 chip。手机上一屏只看得见两个半，后面的
 * 要横划才能发现 —— 横向滚动是移动端最差的发现机制之一，用户根本不知道右边还有东西。
 *
 * 而这些控件的实际使用频率都很低：权限模式基本开局定一次，effort 和工作目录更少，
 * 模型偶尔换。为几个低频操作常驻一整行、还要横划，性价比是负的。
 * 合并之后只剩一行摘要（`opus-5 · Manual · high`），点开就是全部，不用探索。
 * 那行摘要后来也从底栏挪进了输入胶囊的「+」菜单（见 [ComposerPlus]），入口是菜单里的第二栏。
 *
 * ## 为什么是手风琴而不是长列表
 *
 * 模型目录加上隐藏别名有十几项，六个分区平铺开会变成一条很长的滚动条，
 * "有哪几类设置"这个信息反而被淹掉。折叠起来先给六行概览（每行带当前值），
 * 点哪个展开哪个 —— 结构本身就是目录。
 */
internal enum class SettingsSection(@StringRes val labelRes: Int) {
    MODEL(R.string.session_section_model),
    MODE(R.string.session_section_mode),
    AUTO_REVIEW(R.string.session_section_auto_review),
    ADVISOR(R.string.session_section_advisor),
    EFFORT(R.string.session_section_effort),
    CACHE(R.string.session_section_cache),
    CWD(R.string.session_section_cwd),
    COMMANDS(R.string.session_section_commands),
    USAGE(R.string.session_section_usage),
    MCP(R.string.session_section_mcp),
    TRUST(R.string.session_section_trust),
    SCHEDULE(R.string.session_section_schedule),
    CHECKPOINTS(R.string.session_section_checkpoints),
}

/**
 * 权限模式那一行的说明。
 *
 * 放在这里而不是 [ClaudeCodePermissionMode] 里：`label` 是官方术语（Manual /
 * Accept edits），不该翻译也不随语言变；而这句说明是纯粹给人读的，
 * 留在 core 的枚举里就等于永远抽不出去。
 */
@StringRes
internal fun ClaudeCodePermissionMode.descRes(): Int = when (this) {
    ClaudeCodePermissionMode.DEFAULT -> R.string.session_mode_default_desc
    ClaudeCodePermissionMode.ACCEPT_EDITS -> R.string.session_mode_accept_edits_desc
    ClaudeCodePermissionMode.PLAN -> R.string.session_mode_plan_desc
    ClaudeCodePermissionMode.BYPASS -> R.string.session_mode_bypass_desc
}

/**
 * 本地接管的斜杠命令打开哪个分区（`/model` → 模型分区直接展开）。
 *
 * 返回 null 表示它不属于「会话设置」这张 sheet —— `/mcp`、`/agents` 这些改的是
 * Rootfs 里的配置文件，由 [ClaudeCodeConfigSheet] 接管。
 */
internal fun LocalSlash.toSection(): SettingsSection? = when (this) {
    LocalSlash.MODEL -> SettingsSection.MODEL
    LocalSlash.EFFORT -> SettingsSection.EFFORT
    LocalSlash.PERMISSION -> SettingsSection.MODE
    LocalSlash.CWD -> SettingsSection.CWD
    LocalSlash.NEW, LocalSlash.MCP, LocalSlash.AGENTS, LocalSlash.MEMORY,
    LocalSlash.CONFIG, LocalSlash.HOOKS, LocalSlash.SKILLS, LocalSlash.LOGIN -> null
}

/** 引擎有 MCP 面板（[EngineCapabilities.mcpServers]）时 `/mcp` 开设置里的 MCP 段；其余引擎它是 CC 配置面板的入口（上面返回 null） */
internal fun LocalSlash.toSection(capabilities: EngineCapabilities): SettingsSection? =
    if (this == LocalSlash.MCP && capabilities.mcpServers) SettingsSection.MCP else toSection()

/**
 * 会话设置里「改点什么」的那一组回调，输入坞和设置面板之间原样传递。
 *
 * 原来是十几个同名参数在 [ClaudeCodeInputBar] 与 [ClaudeCodeSettingsSheet] 里各抄一遍，
 * 加一项设置就要改四处签名；收成一个对象后只改这里和真正用它的那一段。
 * 默认值就是「这个引擎没有这一项」的空实现。
 *
 * 只收回调，不收状态（`chineseDescriptions`、`extras` 等随会话变的值仍走参数）。
 */
internal class SessionSettingsActions(
    /** (模型, 是否同时存成新会话默认)，语义见 [ModelPicker] */
    val onSetModel: (String?, Boolean) -> Unit,
    /** Min 的模型选择：(模型 id, 供应商档 id)，选别家档的模型就是跨供应商切换 */
    val onSetModelOf: (String, String?) -> Unit,
    val onSetPermissionMode: (String) -> Unit,
    val onApplyEffort: (String?, Boolean) -> Unit,
    val onSetPromptCacheTtl: (String) -> Unit,
    /** 引擎专有的设置项（Codex 的思考摘要）：(键, 值)，值为空串 = 跟随默认 */
    val onSetEngineOption: (String, String) -> Unit = { _, _ -> },
    /** Codex 的连接方式面板（设置里的入口）；别的引擎不用 */
    val onOpenConnection: () -> Unit = {},
    val onSetChineseDescriptions: (Boolean) -> Unit = {},
    val onSetCwd: (String) -> Unit = {},
    /** 添加附加目录（只有 [EngineCapabilities.addDirectory] 的引擎显示这一项） */
    val onAddDirectory: (String) -> Unit = {},
    val onListCwd: suspend (String) -> Result<List<me.rerere.workspace.WorkspaceFileEntry>> = EmptyCwdList,
    val onCreateCwd: (String, String, (Result<String>) -> Unit) -> Unit = NoopCwdCreate,
) {
    /**
     * 「选完就收起面板」的版本：会改会话状态的那几项在原回调之后调一次 [afterApplied]。
     * 只是切换显示语言、列目录 / 建目录这类不算「选定」的项保持原样。
     */
    fun closingAfterApply(afterApplied: () -> Unit) = SessionSettingsActions(
        onSetModel = { model, asDefault -> onSetModel(model, asDefault); afterApplied() },
        onSetModelOf = { model, profile -> onSetModelOf(model, profile); afterApplied() },
        onSetPermissionMode = { onSetPermissionMode(it); afterApplied() },
        onApplyEffort = { effort, ultra -> onApplyEffort(effort, ultra); afterApplied() },
        onSetPromptCacheTtl = { onSetPromptCacheTtl(it); afterApplied() },
        onSetEngineOption = onSetEngineOption,
        onOpenConnection = onOpenConnection,
        onSetChineseDescriptions = onSetChineseDescriptions,
        onSetCwd = { onSetCwd(it); afterApplied() },
        onAddDirectory = { onAddDirectory(it); afterApplied() },
        onListCwd = onListCwd,
        onCreateCwd = onCreateCwd,
    )
}

@Composable
internal fun ClaudeCodeSettingsSheet(
    session: AgentSessionState,
    capabilities: EngineCapabilities,
    initialSection: SettingsSection?,
    chineseDescriptions: Boolean,
    onDismiss: () -> Unit,
    actions: SessionSettingsActions,
    onPickCommand: (String) -> Unit,
    /** MCP 面板 / 信任段的状态与动作（[EngineUi.settingsLayout] 说有这两段时才用）；没有它们的引擎传 null */
    extras: SessionExtras? = null,
) {
    // 展开的分区。null = 全部折叠，只看五行概览
    var open by remember { mutableStateOf(initialSection) }
    val settings = session.settings
    val settingsBusy = settings.applying || session.stopping
    // 哪些分区出现、各用哪种画法：全部由 EngineUi 按引擎与能力位给出，这里不判断引擎
    val layout = EngineUi.settingsLayout(session.ref.engine, capabilities, session)
    // 转圈 + 文案跟对话流 LiveTurnEntry 同一句话，状态连续
    val busyLabel = when {
        session.stopping -> stringResource(R.string.session_settings_busy_stopping)
        settings.relaunching -> stringResource(R.string.session_settings_busy_relaunch)
        else -> stringResource(R.string.session_settings_busy)
    }
    SessionSettingsFrame(
        title = stringResource(R.string.session_settings_title),
        busy = settingsBusy,
        busyLabel = busyLabel,
        onDismiss = onDismiss,
    ) {
        Section(
            section = SettingsSection.MODEL,
            value = settings.modelChipLabel(),
            open = open,
            onToggle = { open = it },
        ) {
            when (layout.modelPicker) {
                ModelPickerStyle.Cli -> ModelPicker(
                    models = settings.catalogModels,
                    aliasModels = settings.aliasModels,
                    relayModels = settings.relayModels,
                    relayChecked = !settings.modelsLoading,
                    relayError = settings.modelsError,
                    current = settings.requestedModel,
                    appliedModel = settings.applied.model,
                    chineseDescriptions = chineseDescriptions,
                    enabled = !settingsBusy,
                    onPick = actions.onSetModel,
                )
                ModelPickerStyle.Providers -> MinModelPicker(
                    settings = settings,
                    connection = session.connection,
                    // 供应商档被删了的会话是只读的（适配器也会拒），别让人点
                    enabled = !settingsBusy && !session.readOnly,
                    onPick = actions.onSetModelOf,
                )
            }
        }

        Section(
            section = SettingsSection.MODE,
            value = modeTitle(session.ref.engine, settings.mode),
            open = open,
            onToggle = { open = it },
        ) {
            // 带 warning 的模式（Min 的「跳过权限」）不一点就切：先把话说在前面，再点确认才切（朱字，与开始面板同一套）
            var confirming by remember { mutableStateOf<String?>(null) }
            settings.modes.forEach { mode ->
                val needsConfirm = mode.warning != null && mode.id != settings.mode.id
                OptionRow(
                    title = modeTitle(session.ref.engine, mode),
                    subtitle = EngineUi.modeDescRes(session.ref.engine, mode.id)?.let { stringResource(it) }
                        ?: ClaudeCodePermissionMode.fromWire(mode.id)?.let { stringResource(it.descRes()) }
                        ?: mode.description,
                    selected = mode.id == settings.mode.id,
                    enabled = !settingsBusy,
                    onClick = { if (needsConfirm) confirming = mode.id else actions.onSetPermissionMode(mode.id) },
                )
                if (needsConfirm && confirming == mode.id) {
                    ModeConfirm(
                        warning = mode.warning.orEmpty(),
                        label = stringResource(R.string.min_settings_mode_confirm, mode.label),
                        enabled = !settingsBusy,
                        onConfirm = { actions.onSetPermissionMode(mode.id) },
                    )
                }
            }
        }

        if (layout.autoReview && extras != null) {
            val review = settings.autoReview
            if (review != null) {
                Section(
                    section = SettingsSection.AUTO_REVIEW,
                    value = review.reviewer?.label ?: stringResource(R.string.auto_review_default_value, review.defaultModel),
                    open = open,
                    onToggle = { open = it },
                ) {
                    AutoReviewSection(
                        view = review,
                        models = settings.models,
                        connection = session.connection,
                        enabled = !settingsBusy && !session.readOnly,
                        onPick = extras::setAutoReviewer,
                    )
                }
            }
        }

        if (layout.advisor && extras != null) settings.advisor?.let { advisor ->
            Section(section = SettingsSection.ADVISOR,
                value = advisor.model?.label ?: stringResource(R.string.advisor_off), open = open, onToggle = { open = it }) {
                AdvisorSection(advisor, settings.models, session.connection, !settingsBusy && !session.readOnly, extras::setAdvisor)
            }
        }

        settings.loadingModes?.let { modes ->
            SettingsSubHeader(stringResource(R.string.min_loading_modes))
            LoadingModeToggle("safe", stringResource(R.string.min_safe_desc), modes.safe, enabled = false) {}
            LoadingModeToggle("bare", stringResource(R.string.min_bare_desc), modes.bare, enabled = false) {}
            LoadingModeToggle("restricted", stringResource(R.string.min_restricted_desc), modes.restricted, enabled = false) {}
        }
        if (layout.effort) {
            Section(
                section = SettingsSection.EFFORT,
                value = settings.effortChipLabel(),
                open = open,
                onToggle = { open = it },
            ) {
                EffortPicker(
                    settings = settings,
                    restartNote = layout.effortRestartNote,
                    defaultLabel = layout.effortDefaultLabel,
                    ultracode = layout.ultracode,
                    enabled = !settingsBusy,
                    onApply = actions.onApplyEffort,
                )
            }
        }

        if (layout.cache) {
            Section(
                section = SettingsSection.CACHE,
                value = settings.promptCacheTtl,
                open = open,
                onToggle = { open = it },
            ) {
                PromptCacheTtlPicker(
                    options = settings.extra(ClaudeStateMapper.OPTION_CACHE_TTL)?.options.orEmpty(),
                    current = settings.promptCacheTtl,
                    enabled = !settingsBusy,
                    onPick = actions.onSetPromptCacheTtl,
                )
            }
        }

        if (layout.cwd) {
            Section(
                section = SettingsSection.CWD,
                value = session.cwd,
                open = open,
                onToggle = { open = it },
            ) {
                CwdPicker(
                    current = session.cwd,
                    enabled = !settingsBusy,
                    onPick = actions.onSetCwd,
                    onList = actions.onListCwd,
                    onCreate = actions.onCreateCwd,
                )
                if (capabilities.addDirectory) {
                    // 附加目录：只授予文件访问，只在这个会话里有效（不写设置）；选好之后内核触发 DirectoryAdded hooks
                    var addDirOpen by remember { mutableStateOf(false) }
                    Spacer(Modifier.padding(top = 8.dp))
                    Text(stringResource(R.string.session_add_dir_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    InkButton(onClick = { addDirOpen = true }, enabled = !settingsBusy, tone = InkButtonTone.Quiet, compact = true) {
                        Text(stringResource(R.string.session_add_dir_button))
                    }
                    if (addDirOpen) {
                        CwdPickerSheet(
                            current = session.cwd,
                            onPick = { actions.onAddDirectory(it); addDirOpen = false },
                            onDismiss = { addDirOpen = false },
                            onList = actions.onListCwd,
                            onCreate = actions.onCreateCwd,
                        )
                    }
                }
            }
        }

        if (layout.usage) {
            Section(
                section = SettingsSection.USAGE,
                value = minUsageSummary(session.usage),
                open = open,
                onToggle = { open = it },
            ) {
                MinUsageSection(session.usage)
            }
        }

        if (layout.mcp && extras != null) {
            val servers by extras.servers.collectAsStateWithLifecycle()
            val busy by extras.busy.collectAsStateWithLifecycle()
            Section(
                section = SettingsSection.MCP,
                value = mcpSummary(servers),
                open = open,
                onToggle = { open = it },
            ) {
                McpPanelSection(
                    servers = servers, busy = busy,
                    onReconnect = extras::reconnect, onToggle = extras::setEnabled,
                    onLogin = extras::login, onLogout = extras::logout, onApprove = extras::approve,
                    onChannel = extras::setChannel,
                    onTrust = { extras.askTrust(session.cwd) },
                )
            }
        }

        if (layout.checkpoints && extras != null) {
            val rows by extras.storage.collectAsStateWithLifecycle()
            // 先读一次占用：遍历仓库目录不便宜，所以只在设置面板打开时读一次，不轮询
            androidx.compose.runtime.LaunchedEffect(Unit) { extras.refreshStorage() }
            Section(
                section = SettingsSection.CHECKPOINTS,
                value = checkpointsSummary(rows),
                open = open,
                onToggle = { open = it },
            ) {
                CheckpointsSection(rows, onClear = extras::clearStorage)
            }
        }

        if (layout.trust && extras != null) {
            val trust by extras.trustView.collectAsStateWithLifecycle()
            trust?.let { view ->
                Section(
                    section = SettingsSection.TRUST,
                    value = stringResource(
                        when (view.decision) {
                            true -> R.string.trust_state_trusted
                            false -> R.string.trust_state_refused
                            null -> R.string.trust_state_unasked
                        },
                    ),
                    open = open,
                    onToggle = { open = it },
                ) {
                    TrustSection(view, onAsk = { extras.askTrust(view.cwd) }, onSet = { extras.setTrust(view.cwd, it) })
                }
            }
        }

        if (layout.schedule && extras != null) {
            session.schedule?.let { view ->
                Section(
                    section = SettingsSection.SCHEDULE,
                    value = if (view.activeCount > 0) stringResource(R.string.schedule_summary_count, view.activeCount) else stringResource(R.string.schedule_summary_none),
                    open = open,
                    onToggle = { open = it },
                ) {
                    ScheduleSection(view, onDelete = extras::deleteScheduled)
                }
            }
        }

        if (layout.commands) {
            Section(
                section = SettingsSection.COMMANDS,
                value = stringResource(R.string.session_commands_count, session.slashCommands.size),
                open = open,
                onToggle = { open = it },
            ) {
                // 不限高、不内嵌滚动：整张 sheet 本来就是一个 verticalScroll，
                // 之前套了一层 heightIn(max) 却没有 scroll，40 个命令只看得见前两个
                Column {
                    // 英文界面下不给这个开关：那时候 CLI 的原文和界面本来就是一种语言，
                    // 没有「要不要译」这个问题了。见 isChineseUi
                    if (isChineseUi()) {
                        DescriptionLanguageSwitch(
                            chinese = chineseDescriptions,
                            commands = session.slashCommands,
                            onChange = actions.onSetChineseDescriptions,
                        )
                    }
                    session.slashCommands.forEach { cmd ->
                        OptionRow(
                            title = "/${cmd.name}",
                            // 技能描述动辄一段话（dataviz 那条有 500 字），默认只留两行，
                            // 列表才像目录而不是文档；截断的那条给一个「展开全文」，
                            // 之前是省略号加省略号，想看全没有任何地方可看
                            subtitle = slashCommandDescription(
                                cmd.name,
                                cmd.description,
                                chineseDescriptions,
                            ),
                            subtitleMaxLines = 2,
                            selected = false,
                            monospaceTitle = true,
                            onClick = { onPickCommand(cmd.name) },
                        )
                    }
                }
            }
        }

        if (layout.connectionEntry) {
            OptionRow(
                title = stringResource(R.string.antigravity_connection_title),
                subtitle = session.connection?.profileLabel ?: stringResource(R.string.antigravity_connection_open),
                selected = false,
                onClick = {
                    onDismiss()
                    actions.onOpenConnection()
                },
            )
        }
    }
}

/** 分区外观见 [AccordionSection]；这里只把枚举上的标题资源接过去 */
@Composable
private fun Section(
    section: SettingsSection,
    value: String,
    open: SettingsSection?,
    onToggle: (SettingsSection?) -> Unit,
    content: @Composable () -> Unit,
) = AccordionSection(section, stringResource(section.labelRes), value, open, onToggle, content)

/**
 * 模型选择。
 *
 * CLI 只把**当前选中**的模型放进 `list_models`，所以 Fable 这类没选中时根本不出现，
 * 用户会陷进「选不到 → 不列出 → 更选不到」的死循环。[ClaudeCodeModelList.HIDDEN_MODEL_ALIASES]
 * 就是补这一格；再加上自由输入，任何中转站策略下都不会没有出路。
 */
/**
 * 说明语言开关。
 *
 * CLI 给的说明是英文原文，而这个 App 的界面全是中文 —— 一列中文标题配一段英文说明，
 * 读起来要来回切换语言。但**原文也必须留得住**：译文是查表来的，插件命令、
 * 自定义命令、新版新增的命令都查不到，那时原文才是唯一准确的东西。
 *
 * 覆盖率如实写出来（`38 条里译了 21 条`），而不是含糊说一句"支持中文" ——
 * 用户看到有几条还是英文时，才不会以为是坏了。
 */
@Composable
private fun DescriptionLanguageSwitch(
    chinese: Boolean,
    commands: List<SlashCommandView>,
    onChange: (Boolean) -> Unit,
) {
    val translated = remember(commands) { translatedCommandCount(commands.map { it.name }) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.session_desc_lang),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        InkChip(label = stringResource(R.string.session_desc_lang_zh), selected = chinese, onClick = { onChange(true) })
        InkChip(label = stringResource(R.string.session_desc_lang_original), selected = !chinese, onClick = { onChange(false) })
    }
    SettingsSubHeader(
        if (chinese) {
            stringResource(R.string.session_desc_lang_hint, commands.size, translated)
        } else {
            stringResource(R.string.session_desc_lang_hint_off)
        }
    )
}

@Composable
private fun ModelPicker(
    models: List<Choice>,
    /** CLI 目录里缺席、但该让人选到的别名（Fable 这类），见 [SettingsView.aliasModels] */
    aliasModels: List<Choice>,
    relayModels: List<Choice>,
    relayChecked: Boolean,
    relayError: String?,
    current: String?,
    appliedModel: String?,
    chineseDescriptions: Boolean,
    enabled: Boolean = true,
    onPick: (model: String?, asDefault: Boolean) -> Unit,
) {
    // 当前模型改变后（例如 `/model fable` 或 CLI 回读）同步手动输入框，避免面板打开时
    // 仍显示上一个模型，看起来像切换没有生效。
    var custom by remember(current) { mutableStateOf(current.orEmpty()) }
    // 对齐 CLI 面板的两个键：Enter =「存成新会话的默认」（默认行为），s =「仅本会话」。
    // CLI 里 `/model <名字>` 也等于 Enter，所以这里默认开。
    var asDefault by remember { mutableStateOf(true) }
    // 中转站列表里选模型时要不要带 [1m]。默认跟当前选中项走：用着 opus-5[1m] 的人
    // 换到别的多半也想要 1M。原生 1M 的模型（Fable / Opus 5 / Sonnet 5）不受这个开关影响。
    var longContext by remember { mutableStateOf(ClaudeCodeModelCatalog.hasLongContextSuffix(current)) }
    val listed = models.map { it.id }.toSet()
    val listedFamilies = models.map { ClaudeCodeModelCatalog.familyOf(it.resolvedId ?: it.id) }.toSet()
    // 推荐区：CLI 目录里整个家族都缺席时才补（选中过 Fable 之后 CLI 自己会列出来）
    val promoted = aliasModels.filter { alias ->
        alias.recommended && ClaudeCodeModelCatalog.familyOf(alias.id) !in listedFamilies
    }
    val hidden = aliasModels.filter { it.id !in listed && it !in promoted }
    val relayIds = relayModels.map { it.id }.toSet()
    // 当前选中项若不在任何目录里（手输的名字），也要显示出来，否则选中项凭空消失
    val orphan = current
        ?.takeIf {
            it !in listed && hidden.none { h -> h.id == it } && promoted.none { p -> p.id == it } &&
                ClaudeCodeModelCatalog.stripLongContext(it) !in relayIds
        }
        ?.let { Choice(id = it, label = it) }
    val pick = { value: String? -> if (enabled) onPick(value, asDefault) }
    // 中转站的 [1m] 开关只在列表里真有"加了才是 1M"的模型时才出现 —— 对着一列原生 1M 的
    // 模型问"要不要启用 1M"，正是"咋设置 1m 上下文"这种困惑的来源
    val suffixMatters = relayModels.any { ClaudeCodeModelCatalog.longContextSuffixMeaningful(it.id) }

    Column {
        OptionRow(
            title = stringResource(R.string.session_model_save_default),
            subtitle = stringResource(
                if (asDefault) {
                    R.string.session_model_save_default_on
                } else {
                    R.string.session_model_save_default_off
                },
            ),
            selected = asDefault,
            enabled = enabled,
            onClick = { asDefault = !asDefault },
        )
        InkDivider(Modifier.padding(vertical = 4.dp))
        OptionRow(
            title = stringResource(R.string.session_model_default),
            subtitle = stringResource(R.string.session_model_default_sub) +
                // 没显式选过模型时，把 CLI 回读的真实值缀上去 —— 否则用户
                // 只看到「默认」，看不出实际在跑哪个
                if (current == null && appliedModel != null) {
                    stringResource(R.string.session_model_applied, appliedModel)
                } else {
                    ""
                },
            selected = current == null,
            enabled = enabled,
            onClick = { pick(null) },
        )
        promoted.forEach { model ->
            OptionRow(
                title = model.label,
                subtitle = modelDescription(model.id, model.description, chineseDescriptions),
                selected = ClaudeCodeModelCatalog.sameModel(model.id, current),
                enabled = enabled,
                onClick = { pick(model.id) },
            )
        }
        models.forEach { model ->
            OptionRow(
                title = model.label,
                subtitle = modelDescription(model.id, model.description, chineseDescriptions),
                selected = model.id == current,
                enabled = enabled,
                onClick = { pick(model.id) },
            )
        }

        // 中转站真实供应的模型：这才是"能选到什么"的事实来源。CLI 的目录只是它自己的
        // 别名表，新模型在那张表里可能根本没有对应项
        SettingsSubHeader(
            when {
                relayModels.isNotEmpty() -> stringResource(R.string.session_model_relay_list)
                !relayChecked -> stringResource(R.string.session_model_relay_querying)
                relayError != null -> stringResource(R.string.session_model_relay_error, relayError)
                else -> stringResource(R.string.session_model_relay_empty)
            }
        )
        if (relayModels.isNotEmpty()) {
            if (suffixMatters) {
                OptionRow(
                    title = stringResource(R.string.session_model_1m_title),
                    subtitle = stringResource(
                        R.string.session_model_1m_sub,
                        stringResource(
                            if (longContext) R.string.session_model_1m_on
                            else R.string.session_model_1m_off,
                        ),
                    ),
                    selected = longContext,
                    enabled = enabled,
                    onClick = { longContext = !longContext },
                )
            } else {
                SettingsSubHeader(stringResource(R.string.session_model_native_1m))
            }
            relayModels.forEach { model ->
                val wantsSuffix = longContext && ClaudeCodeModelCatalog.longContextSuffixMeaningful(model.id)
                val value = if (wantsSuffix) "${model.id}${ClaudeCodeModelCatalog.LONG_CONTEXT_SUFFIX}" else model.id
                val described = modelDescription(model.id, null, chineseDescriptions)
                // 中转站没给显示名时 label 就是 id，description 为空；有显示名时 description 是 id（原来的第二行）
                OptionRow(
                    title = model.label,
                    subtitle = described ?: model.description,
                    selected = current == value || current == model.id ||
                        current == "${model.id}${ClaudeCodeModelCatalog.LONG_CONTEXT_SUFFIX}",
                    monospaceTitle = model.description == null,
                    enabled = enabled,
                    onClick = { pick(value) },
                )
            }
        }

        (hidden + listOfNotNull(orphan)).takeIf { it.isNotEmpty() }?.let { extras ->
            SettingsSubHeader(stringResource(R.string.session_model_alias_header))
            extras.forEach { model ->
                OptionRow(
                    title = model.label,
                    subtitle = modelDescription(model.id, model.description, chineseDescriptions),
                    selected = model.id == current,
                    enabled = enabled,
                    onClick = { pick(model.id) },
                )
            }
        }
        SettingsInlineInput(
            value = custom,
            onValueChange = { custom = it },
            label = stringResource(R.string.session_model_manual),
            placeholder = "claude-fable-5-1 / opus[1m]",
            enabled = enabled,
            onApply = { pick(custom.trim().ifBlank { null }) },
        )
        if (models.isEmpty()) {
            SettingsSubHeader(stringResource(R.string.session_model_no_catalog))
        }
    }
}

/**
 * 思考强度。
 *
 * 布局对齐 CLI 自己的 TUI：先是 low…max 的阶梯，然后**隔开**一个 ultracode 开关 ——
 * ultracode 不是"比 max 更高的一档"，它等于 xhigh 叠加动态工作流编排
 * （CLI 里也是 `{effort, ultracode}` 两个正交字段）。
 */
@Composable
private fun EffortPicker(
    settings: SettingsView,
    /** 换强度要重启进程（CC）。别的引擎热切，不写这句 */
    restartNote: Boolean,
    /** CC 的 Ultracode 开关；别的引擎没有 */
    ultracode: Boolean,
    @StringRes defaultLabel: Int,
    enabled: Boolean = true,
    onApply: (String?, Boolean) -> Unit,
) {
    Column {
        settings.applied.effort?.let { applied ->
            SettingsSubHeader(
                stringResource(R.string.session_effort_applied, applied) +
                    if (settings.applied.ultracode) {
                        stringResource(R.string.session_effort_ultracode_on)
                    } else {
                        ""
                    }
            )
        }
        if (!settings.effortSupported) {
            // CLI 面板原话 "Effort not supported for Haiku"：列一排点了没反应的档位不如直说
            SettingsSubHeader(stringResource(R.string.session_effort_unsupported))
        }
        if (restartNote) SettingsSubHeader(stringResource(R.string.session_effort_restart))
        settings.efforts.forEach { level ->
            // 「跟随默认」的 id 是空串，对引擎说「不传 flag」就是 null
            val effort = level.id.ifEmpty { null }
            OptionRow(
                title = effort ?: stringResource(defaultLabel),
                subtitle = effortHint(effort),
                selected = !settings.ultracode && settings.requestedEffort == effort,
                monospaceTitle = effort != null,
                enabled = enabled,
                onClick = { onApply(effort, false) },
            )
        }
        if (ultracode) {
            InkDivider(Modifier.padding(vertical = 6.dp))
            OptionRow(
                title = "Ultracode",
                subtitle = stringResource(R.string.session_effort_ultracode_sub),
                selected = settings.ultracode,
                enabled = enabled,
                onClick = { onApply(null, true) },
            )
        }
    }
}

/** 切到带警告的权限模式前的确认：朱字写清后果，按钮才真切。与开始面板里的朱字是同一套措辞（适配器给的 [Choice.warning]） */
@Composable
private fun ModeConfirm(warning: String, label: String, enabled: Boolean, onConfirm: () -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.sea.vermilion)
        InkButton(onClick = onConfirm, enabled = enabled, tone = InkButtonTone.Vermilion, compact = true) { Text(label) }
    }
}

/**
 * 提示缓存 TTL。
 *
 * CLI 的默认值**按认证方式自动决定**：订阅在额度内给 1 小时，API key / 中转站只给
 * 5 分钟。我们走的是 `ANTHROPIC_AUTH_TOKEN` + 中转 base URL，属于后者 ——
 * 手机上放下再拿起来常常就过五分钟了，缓存一过期整段上下文按原价重算，
 * 所以这里默认改成 1 小时（[ClaudeCodeManager.DEFAULT_PROMPT_CACHE_TTL]）。
 *
 * 但它不是白拿的：1 小时缓存的**写入**按 2× 计价（5 分钟是 1.25×），
 * 要三次以上命中才回本。一次性问一句就走的人该选 5 分钟，所以这个开关必须给出来。
 *
 * 和 effort 一样是启动期参数，切换要重启 CLI 并续接会话。
 */
@Composable
private fun PromptCacheTtlPicker(
    options: List<Choice>,
    current: String,
    enabled: Boolean = true,
    onPick: (String) -> Unit,
) {
    Column {
        SettingsSubHeader(stringResource(R.string.session_cache_restart))
        options.map { it.id }.forEach { ttl ->
            OptionRow(
                title = if (ttl == ClaudeCodeManager.DEFAULT_PROMPT_CACHE_TTL) stringResource(R.string.session_cache_default_suffix, ttl) else ttl,
                subtitle = promptCacheHint(ttl),
                selected = ttl == current,
                monospaceTitle = true,
                enabled = enabled,
                onClick = { onPick(ttl) },
            )
        }
    }
}

@Composable
internal fun promptCacheHint(ttl: String): String? = when (ttl) {
    "5m" -> stringResource(R.string.session_cache_5m)
    "1h" -> stringResource(R.string.session_cache_1h)
    else -> null
}

/** 工作目录。展开后直接浏览工作区里的文件夹，不再手填绝对路径。 */
@Composable
private fun CwdPicker(
    current: String,
    enabled: Boolean = true,
    onPick: (String) -> Unit,
    onList: suspend (String) -> Result<List<me.rerere.workspace.WorkspaceFileEntry>>,
    onCreate: (String, String, (Result<String>) -> Unit) -> Unit,
) {
    CwdPickerSheet(
        current = current,
        onPick = { if (enabled) onPick(it) },
        onDismiss = {},
        onList = onList,
        onCreate = onCreate,
        asSheet = false,
    )
}

// ---------------------------------------------------------------------------
// effort 映射（被 ClaudeCodeEffortMappingTest 覆盖）
// ---------------------------------------------------------------------------

/** 档位说明，文案对齐 CLI 自己的描述 */
@Composable
internal fun effortHint(effort: String?): String? = when (effort) {
    "low" -> stringResource(R.string.session_effort_low)
    "medium" -> stringResource(R.string.session_effort_medium)
    "high" -> stringResource(R.string.session_effort_high)
    "xhigh" -> stringResource(R.string.session_effort_xhigh)
    "max" -> stringResource(R.string.session_effort_max)
    else -> null
}

// 下面三个（levelToEffort / effortLevelsFor / effortSupportedFor）页面已经不用了：档位表改由适配器算好放进
// SettingsView.efforts / effortSupported（ClaudeStateMapper，同一套规则）。它们只剩 ClaudeCodeEffortMappingTest 在用，
// 那份测试钉着旧签名（吃 ClaudeCodeManager.SessionState），不能改，所以留着；和测试一起清理时删掉。

/**
 * ReasoningLevel ↔ CLI effort 的映射。
 *
 * CLI 的 `--effort` 阶梯只有 `low/medium/high/xhigh/max` 五档（外加未文档化的
 * 别名 `med`→medium、`ultracode`→xhigh）。**`none` 和 `auto` 都会被拒收**，
 * CLI 打印 "Unknown --effort value '…' — ignoring it" 然后静默用默认值，
 * 所以这两档只能映射成"不传 flag"。
 */
internal fun levelToEffort(level: ReasoningLevel): String? = when (level) {
    ReasoningLevel.OFF, ReasoningLevel.AUTO -> null
    else -> level.effort
}

/**
 * 面板上该显示哪些档。
 *
 * - 去掉 OFF：它和 AUTO 一样都是"不传 flag"，留着就是死档
 * - 若当前模型经 `list_models` 报了 supportedEffortLevels，按它裁剪 ——
 *   否则会出现"界面显示 max、CLI 实际钳到 high"的静默降级
 */
internal fun effortLevelsFor(session: ClaudeCodeManager.SessionState): List<ReasoningLevel> {
    val base = ReasoningLevel.entries.filter { it != ReasoningLevel.OFF }
    // Haiku 整个家族没有 effort（CLI: "Effort not supported for Haiku"）。中转站裸 id
    // （claude-haiku-4-5）不在 list_models 里，靠下面那段查不到，所以先按家族判一次
    if (!effortSupportedFor(session)) return listOf(ReasoningLevel.AUTO)
    val supported = session.availableModels
        .firstOrNull { it.value == session.currentModel }
        ?.supportedEffortLevels
        ?.takeIf { it.isNotEmpty() }
        ?: return base
    // AUTO 永远保留（它代表"不传 flag"，与模型能力无关）
    return base.filter { it == ReasoningLevel.AUTO || it.effort in supported }
        .ifEmpty { listOf(ReasoningLevel.AUTO) }
}

/**
 * 当前模型支不支持 effort。优先看 CLI 回读的真实模型（`applied.model` 是解析后的固定 id），
 * 没有就看用户选的 value（可能是别名 `haiku`），都没有（跟随默认）就当支持。
 */
internal fun effortSupportedFor(session: ClaudeCodeManager.SessionState): Boolean {
    val model = session.appliedModel ?: session.currentModel ?: session.model ?: return true
    return ClaudeCodeModelCatalog.supportsEffort(model)
}

// ---------------------------------------------------------------------------
// 通用设置视图上的小取值（摘要行 / 面板共用）。CC 的键见 [ClaudeStateMapper]
// ---------------------------------------------------------------------------

/** 用户**请求**的模型（选中行按它判）。null = 跟随默认 */
internal val SettingsView.requestedModel: String? get() = model?.id?.ifEmpty { null }

/** 用户请求的强度。null = 不传 flag */
internal val SettingsView.requestedEffort: String? get() = effort?.id?.ifEmpty { null }

internal val SettingsView.ultracode: Boolean get() = extra(ClaudeStateMapper.OPTION_ULTRACODE)?.value == "true"

internal val SettingsView.promptCacheTtl: String get() = extra(ClaudeStateMapper.OPTION_CACHE_TTL)?.value.orEmpty()

/** 底栏摘要里的 effort 段 —— 优先用 CLI 回读的真实值（适配器已把它和 ultracode 折进 label） */
@Composable
internal fun SettingsView.effortChipLabel(): String {
    // 先取出来再判断：条件里调 stringResource 可读性更差，而它本来就是常量查表
    val fallback = stringResource(R.string.session_effort_chip_default)
    return effort?.label?.takeIf { it.isNotBlank() } ?: fallback
}

/**
 * 底栏摘要里的模型段。
 *
 * 没有显式选过模型时只写"默认"是不够的：用户看不出**实际**在跑哪个模型，
 * 切换失败（CLI 拒绝 / 中转站不供应）时更是完全无感 —— 界面停在"默认"，
 * 看起来就像"点了没反应"。有 `get_settings` 回读的 applied.model 就显示它（适配器已折进 label）。
 */
@Composable
internal fun SettingsView.modelChipLabel(): String {
    val fallback = stringResource(R.string.session_model_default)
    return model?.label?.takeIf { it.isNotBlank() } ?: fallback
}
