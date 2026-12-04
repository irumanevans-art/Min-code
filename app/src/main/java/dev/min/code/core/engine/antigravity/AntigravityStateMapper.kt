package dev.min.code.core.engine.antigravity

import dev.min.code.core.antigravity.ANTIGRAVITY_EFFORT_LEVELS
import dev.min.code.core.antigravity.AcpIncoming
import dev.min.code.core.antigravity.AcpPermissionOption
import dev.min.code.core.antigravity.AntigravityPermissionMode
import dev.min.code.core.antigravity.AntigravitySessionManager
import dev.min.code.core.antigravity.AntigravityTurnEnd
import dev.min.code.core.engine.AgentSessionState
import dev.min.code.core.engine.AppliedSettings
import dev.min.code.core.engine.ApprovalOption
import dev.min.code.core.engine.Choice
import dev.min.code.core.engine.ConnectionView
import dev.min.code.core.engine.EngineCapabilities
import dev.min.code.core.engine.EngineKind
import dev.min.code.core.engine.FailureKind
import dev.min.code.core.engine.HistoryTail
import dev.min.code.core.engine.InteractionAnswer
import dev.min.code.core.engine.InteractionOrigin
import dev.min.code.core.engine.InterruptCause
import dev.min.code.core.engine.LiveStream
import dev.min.code.core.engine.PathView
import dev.min.code.core.engine.PendingInteraction
import dev.min.code.core.engine.QuestionOptionView
import dev.min.code.core.engine.QuestionView
import dev.min.code.core.engine.ResumeOffer
import dev.min.code.core.engine.SessionRef
import dev.min.code.core.engine.SettingsView
import dev.min.code.core.engine.SlashCommandView
import dev.min.code.core.engine.TurnEnd
import dev.min.code.core.engine.TurnProgress
import dev.min.code.core.engine.TurnReceipt
import dev.min.code.core.engine.UsageView
import dev.min.code.core.engine.offerResume
import dev.min.code.core.engine.provesUnfinished
import dev.min.code.core.engine.withContinuations
import dev.min.code.core.engine.withQueueDepth
import dev.min.code.core.json.str
import dev.min.code.core.session.SessionStatus
import dev.min.code.core.session.pathScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.Locale

data class AntigravityMapContext(
    val titleOverride: String? = null,
    val connection: ConnectionView? = null,
    val capabilities: EngineCapabilities = EngineCapabilities.Antigravity,
)

/**
 * `AntigravitySessionManager.State` → 通用 [AgentSessionState] / [LiveStream] 映射器（纯函数，无 Android 依赖）。
 */
object AntigravityStateMapper {

    fun agyRef(sessionId: String): SessionRef = SessionRef(EngineKind.Antigravity, sessionId)

    fun map(
        ref: SessionRef,
        state: AntigravitySessionManager.State,
        context: AntigravityMapContext = AntigravityMapContext(),
    ): AgentSessionState {
        val turnEnd = state.lastTurnEnd?.toTurnEnd(state.authRequired)
        val interactions = (
            state.pendingPermissions.map(::mapPermission) +
                state.pendingElicitations.map(::mapElicitation)
            ).withQueueDepth()
        val settings = mapSettings(state)
        val costText = state.costAmount?.takeIf { it > 0.0 }?.let { amt ->
            val cur = state.costCurrency?.takeIf { it.isNotBlank() } ?: "USD"
            if (cur.equals("USD", ignoreCase = true)) String.format(Locale.US, "$%.4f", amt)
            else String.format(Locale.US, "%.4f %s", amt, cur)
        }
        val commands = mergeCommands(state)

        val cachedRead = state.lastTurnCachedReadTokens ?: 0
        val freshInput = state.lastTurnInputTokens ?: 0
        val totalInputForCache = cachedRead + freshInput
        val cacheReadRatio = if (cachedRead > 0 && totalInputForCache > 0) {
            (cachedRead.toDouble() / totalInputForCache.toDouble()).coerceIn(0.0, 1.0)
        } else {
            null
        }
        val effectiveConnection = context.connection ?: state.tierName?.let { tier ->
            ConnectionView(profileId = null, profileLabel = tier, stale = false)
        }

        return AgentSessionState(
            ref = ref,
            status = state.status,
            title = context.titleOverride?.takeIf { it.isNotBlank() } ?: state.title,
            cwd = state.options.cwd,
            items = state.items.withContinuations(),
            turn = if (state.busy) {
                TurnProgress(
                    turnId = state.turnId,
                    startedAt = state.turnStartedAt,
                    produced = true,
                )
            } else null,
            lastTurn = state.lastTurnEnd?.let { rec ->
                TurnReceipt(
                    turnId = state.turnId,
                    durationMs = state.lastTurnDurationMs,
                    finishedAt = rec.atMs,
                    end = turnEnd ?: TurnEnd.Completed,
                )
            },
            resume = offerResumeFor(state, turnEnd, context.capabilities),
            interactions = interactions,
            settings = settings,
            usage = UsageView(
                contextTokens = state.contextUsed,
                contextLimit = state.contextLimit,
                costUsd = state.costAmount?.takeIf { (state.costCurrency ?: "USD").equals("USD", ignoreCase = true) },
                costText = costText,
                turnOutputTokens = state.lastTurnOutputTokens,
                cacheReadRatio = cacheReadRatio,
            ),
            tasks = emptyList(),
            threads = emptyList(),
            slashCommands = commands,
            plan = state.planMarkdown,
            stopping = false,
            errorMessage = state.errorMessage,
            connection = effectiveConnection,
            reportedModel = settings.model?.label,
            open = false,
        )
    }

    fun mapLive(state: AntigravitySessionManager.State): LiveStream = LiveStream(
        turnId = state.turnId,
        text = state.streamingText,
        thinking = state.streamingThinking,
        toolDrafts = emptyList(),
        toolOutput = state.liveToolOutput,
    )

    /**
     * 把用户对审批卡选出的 UI [chosenUiOptionId] 严格还原回 ACP 原始 `optionId`。
     * 与 [mapPermissionOptionsWithWire] 共用同一张双射对照表：
     * - 绝不把一次授权（`allow_once`）回退成持久授权（`allow_always`）；
     * - 绝不受服务端不透明 ID 恰巧叫 `"allow"` / `"deny"` 的命名冲突影响。
     */
    fun acpPermissionOptionId(
        request: AcpIncoming.PermissionRequest,
        chosenUiOptionId: String,
    ): String? = mapPermissionOptionsWithWire(request.options)
        .firstOrNull { (uiOpt, _) -> uiOpt.id == chosenUiOptionId }
        ?.second

    /**
     * 按 `requestedSchema` 校验并构造 ACP `elicitation/create`（`form` 模式）的 `content` JSON 对象：
     * - 必填字段为空时拒绝；
     * - 未填写的可选字段直接省略（不把空布尔凭空填成 `false`）；
     * - `integer` / `number` 格式非法时拒绝，不静默转字符串。
     */
    fun buildElicitationContent(
        request: AcpIncoming.ElicitationRequest,
        answer: InteractionAnswer.Answer,
    ): Result<JsonObject> {
        if (request.mode != "form") {
            return Result.failure(IllegalArgumentException("Unsupported elicitation mode: ${request.mode}"))
        }
        if (request.fields.isEmpty()) {
            return Result.success(JsonObject(emptyMap()))
        }
        val entries = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        request.fields.forEachIndexed { idx, field ->
            val input = answer.answers.getOrNull(idx)
            val selectedLabels = input?.selected.orEmpty().filter { it.isNotBlank() }
            val other = input?.other?.trim()?.takeIf { it.isNotEmpty() }
            if (field.multiSelect) {
                val wireValues = selectedLabels.map { lbl ->
                    field.options.firstOrNull { it.second == lbl }?.first ?: lbl
                } + listOfNotNull(other)
                if (wireValues.isEmpty()) {
                    if (field.required) return Result.failure(IllegalArgumentException("Missing required field: ${field.title}"))
                } else {
                    entries[field.key] = JsonArray(wireValues.map(::JsonPrimitive))
                }
            } else {
                val chosen = other ?: selectedLabels.firstOrNull()
                if (chosen.isNullOrBlank()) {
                    if (field.required) return Result.failure(IllegalArgumentException("Missing required field: ${field.title}"))
                } else {
                    val wireVal = field.options.firstOrNull { it.second == chosen }?.first ?: chosen
                    when (field.type) {
                        "boolean" -> {
                            val parsed = when (wireVal.lowercase(Locale.ROOT)) {
                                "true", "yes", "是", "1" -> true
                                "false", "no", "否", "0" -> false
                                else -> return Result.failure(IllegalArgumentException("Invalid boolean for ${field.title}: $wireVal"))
                            }
                            entries[field.key] = JsonPrimitive(parsed)
                        }
                        "integer" -> {
                            val parsed = wireVal.toLongOrNull()
                                ?: return Result.failure(IllegalArgumentException("Invalid integer for ${field.title}: $wireVal"))
                            entries[field.key] = JsonPrimitive(parsed)
                        }
                        "number" -> {
                            val parsed = wireVal.toDoubleOrNull()?.takeIf { it.isFinite() }
                                ?: return Result.failure(IllegalArgumentException("Invalid number for ${field.title}: $wireVal"))
                            entries[field.key] = JsonPrimitive(parsed)
                        }
                        else -> entries[field.key] = JsonPrimitive(wireVal)
                    }
                }
            }
        }
        return Result.success(buildJsonObject { entries.forEach { (k, v) -> put(k, v) } })
    }

    private fun mapPermission(req: AcpIncoming.PermissionRequest): PendingInteraction.Approval {
        val options = mapPermissionOptionsWithWire(req.options).map { it.first }
        val cmd = req.rawInput.str("CommandLine") ?: req.rawInput.str("command")
        val pathCandidates = buildList {
            addAll(req.locations)
            req.rawInput.str("file_path")?.let(::add)
            req.rawInput.str("Path")?.let(::add)
            req.rawInput.str("TargetFile")?.let(::add)
        }.distinct()
        val toolName = AntigravitySessionManager.canonicalToolName(req.toolName, req.kind, req.title)
        return PendingInteraction.Approval(
            id = req.rpcId.content,
            origin = InteractionOrigin.Main,
            toolUseId = req.toolCallId,
            toolName = toolName,
            input = req.rawInput,
            summary = req.title.ifBlank { cmd ?: toolName },
            description = req.title.takeIf { it.isNotBlank() && it != cmd },
            paths = pathCandidates.map { PathView(it, pathScope(it)) },
            commands = listOfNotNull(cmd?.takeIf { it.isNotBlank() }),
            domains = emptyList(),
            reason = null,
            blockedPath = pathCandidates.firstOrNull(),
            options = options,
        )
    }

    /**
     * 唯一的 UI 选项 ID ↔ ACP 原始 `optionId` 双射表。
     * 空选项不伪造不可应答的按钮；非标准项统一加索引前缀 `agy_opt:<idx>:`，杜绝与 `"allow"` / `"deny"` 撞名。
     */
    private fun mapPermissionOptionsWithWire(raw: List<AcpPermissionOption>): List<Pair<ApprovalOption, String>> {
        if (raw.isEmpty()) return emptyList()
        var usedAllowOnce = false
        var usedRejectOnce = false
        return raw.mapIndexed { idx, opt ->
            val uiOption = when (opt.kind) {
                "allow_once" -> {
                    val isPrimary = !usedAllowOnce
                    if (isPrimary) usedAllowOnce = true
                    ApprovalOption(
                        id = if (isPrimary) ApprovalOption.ALLOW else "agy_opt:$idx:${opt.optionId}",
                        label = opt.name,
                        kind = ApprovalOption.Kind.Allow,
                        acceptsNote = false,
                        notificationSafe = isPrimary,
                    )
                }
                "allow_always" -> ApprovalOption(
                    id = "${ApprovalOption.ALWAYS_PREFIX}$idx:${opt.optionId}",
                    label = opt.name,
                    kind = ApprovalOption.Kind.AllowAlways,
                    acceptsNote = false,
                    notificationSafe = false,
                )
                "reject_once" -> {
                    val isPrimary = !usedRejectOnce
                    if (isPrimary) usedRejectOnce = true
                    ApprovalOption(
                        id = if (isPrimary) ApprovalOption.DENY else "agy_opt:$idx:${opt.optionId}",
                        label = opt.name,
                        kind = ApprovalOption.Kind.Deny,
                        acceptsNote = false,
                        notificationSafe = isPrimary,
                    )
                }
                "reject_always" -> ApprovalOption(
                    id = "agy_opt:$idx:${opt.optionId}",
                    label = opt.name,
                    kind = ApprovalOption.Kind.DenyAndStop,
                    acceptsNote = false,
                    notificationSafe = false,
                )
                else -> ApprovalOption(
                    id = "agy_opt:$idx:${opt.optionId}",
                    label = opt.name,
                    kind = ApprovalOption.Kind.Allow,
                    acceptsNote = false,
                    notificationSafe = false,
                )
            }
            uiOption to opt.optionId
        }
    }

    private fun mapElicitation(req: AcpIncoming.ElicitationRequest): PendingInteraction.Question {
        val questions = req.fields.map { f ->
            val opts = when {
                f.options.isNotEmpty() -> f.options.map { QuestionOptionView(label = it.second, description = null) }
                f.type == "boolean" -> listOf(QuestionOptionView("Yes", null), QuestionOptionView("No", null))
                else -> emptyList()
            }
            QuestionView(
                question = f.description?.takeIf { it.isNotBlank() } ?: f.title,
                header = f.title,
                options = opts,
                multiSelect = f.multiSelect,
            )
        }
        return PendingInteraction.Question(
            id = req.rpcId.content,
            origin = InteractionOrigin.Main,
            toolUseId = req.toolCallId,
            questions = questions,
            url = null,
        )
    }

    private fun mapSettings(state: AntigravitySessionManager.State): SettingsView {
        val models = state.models.map { Choice(it.id, it.name, it.description) }
        val currentModel = state.currentModelId?.let { cur ->
            models.firstOrNull { it.id == cur } ?: Choice(cur, cur)
        }
        val efforts = if (state.efforts.isNotEmpty()) {
            state.efforts.map { Choice(it.id, it.name, it.description) }
        } else {
            ANTIGRAVITY_EFFORT_LEVELS.map { Choice(it, it.replaceFirstChar(Char::uppercaseChar)) }
        }
        val currentEffort = state.currentEffortId?.let { cur ->
            efforts.firstOrNull { it.id == cur } ?: Choice(cur, cur)
        }
        val modes = if (state.modes.isNotEmpty()) {
            state.modes.map { Choice(it.id, it.name, it.description) }
        } else {
            AntigravityPermissionMode.entries.map { Choice(it.wire, it.defaultLabel) }
        }
        val currentMode = modes.firstOrNull { it.id == state.currentModeId }
            ?: Choice(state.currentModeId, state.currentModeId)

        return SettingsView(
            model = currentModel,
            models = models,
            modelsLoading = state.status == SessionStatus.Starting,
            effort = currentEffort,
            efforts = efforts,
            effortNeedsRestart = false,
            mode = currentMode,
            modes = modes,
            applying = state.applyingSettings,
            extras = emptyList(),
            modelSupportsImages = true,
            catalogModels = models,
            hotSwapping = state.applyingSettings,
            applied = AppliedSettings(
                model = currentModel?.label,
                effort = currentEffort?.id,
            ),
        )
    }

    private fun offerResumeFor(
        state: AntigravitySessionManager.State,
        turnEnd: TurnEnd?,
        capabilities: EngineCapabilities,
    ): ResumeOffer? {
        if (turnEnd == null || !turnEnd.provesUnfinished()) return null
        val tail = if (state.items.isEmpty()) HistoryTail.Empty else HistoryTail.UserMessage
        val needsRelaunch = state.status != SessionStatus.Running
        val offerId = "agy-${state.lastTurnEnd?.atMs ?: 0L}-${state.items.size}"
        return offerResume(
            capabilities = capabilities,
            turnRunning = state.busy,
            stopping = false,
            canRun = !state.authRequired,
            lastEnd = turnEnd,
            since = state.lastTurnEnd?.atMs,
            tail = tail,
            pendingInputs = 0,
            offerId = offerId,
            needsRelaunch = needsRelaunch,
        )
    }

    private fun AntigravityTurnEnd.toTurnEnd(authRequired: Boolean): TurnEnd = when (kind) {
        AntigravityTurnEnd.Kind.Completed -> TurnEnd.Completed
        AntigravityTurnEnd.Kind.Cancelled -> TurnEnd.Interrupted(InterruptCause.User)
        AntigravityTurnEnd.Kind.EngineExited -> TurnEnd.Interrupted(InterruptCause.EngineExited)
        AntigravityTurnEnd.Kind.Failed -> TurnEnd.Failed(
            kind = if (authRequired) FailureKind.Auth else FailureKind.Other,
            message = message.orEmpty(),
        )
    }

    private fun mergeCommands(state: AntigravitySessionManager.State): List<SlashCommandView> {
        val fromAcp = state.slashCommands.map { SlashCommandView(it.name, it.description) }
        val names = fromAcp.map { it.name }.toSet()
        val locals = LOCAL_COMMANDS.filterNot { it.name in names }
        return fromAcp + locals
    }

    private val LOCAL_COMMANDS = listOf(
        "model",
        "effort",
        "mode",
        "permissions",
        "mcp",
        "memory",
        "skills",
        "config",
        "cd",
        "add-dir",
        "login",
        "new",
    ).map { SlashCommandView(it, null) }
}
