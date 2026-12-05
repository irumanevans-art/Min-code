package dev.min.code.core.engine.antigravity

import dev.min.code.core.antigravity.AntigravitySessionManager
import dev.min.code.core.antigravity.PromptImage
import dev.min.code.core.claudecode.ClaudeCodeSessionMetaStore
import dev.min.code.core.claudecode.CwdPath
import dev.min.code.core.engine.AgentSession
import dev.min.code.core.engine.AgentSessionState
import dev.min.code.core.engine.CONTINUE_PROMPT
import dev.min.code.core.engine.CloseReason
import dev.min.code.core.engine.CommandDeduper
import dev.min.code.core.engine.CommandResult
import dev.min.code.core.engine.EngineCapabilities
import dev.min.code.core.engine.InteractionAnswer
import dev.min.code.core.engine.LiveStream
import dev.min.code.core.engine.PendingInteraction
import dev.min.code.core.engine.ResumeMode
import dev.min.code.core.engine.SendTarget
import dev.min.code.core.engine.SessionCommand
import dev.min.code.core.engine.SessionRef
import dev.min.code.core.engine.SessionSignal
import dev.min.code.core.engine.StopAction
import dev.min.code.core.engine.stopActionFor
import dev.min.code.core.session.ChatItem
import dev.min.code.core.session.SessionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 单条 Antigravity 会话对通用层 [AgentSession] 的适配。
 *
 * - 发送（文本 + 图片，运行中直接 steering）
 * - 单轮取消 `session/cancel` + ▶ 续跑（进程退出后自动 `session/load` 接回）
 * - 审批卡（双射无歧义 ID 映射）与提问卡（ACP `elicitation/create` `form` schema 校验）
 * - 模型（确认后支持 `asDefault` 持久化）/ 思考强度 / 权限模式热切换
 * - `SetCwd` / `AddDirectory` 串行重载且拒绝打断运行中回合，失败自动回滚
 * - `!` 本地 shell 命令（在准确 guest 工作目录执行）
 */
class AntigravitySession internal constructor(
    val manager: AntigravitySessionManager,
    sessionId: String,
    parentScope: CoroutineScope,
    private val externals: StateFlow<AntigravityMapContext> = MutableStateFlow(AntigravityMapContext()),
    private val metaStore: ClaudeCodeSessionMetaStore? = null,
    private val searchFiles: suspend (String, Int) -> List<String> = { _, _ -> emptyList() },
    private val runLocalShell: suspend (cwd: String, command: String) -> String = { _, _ -> "Local shell unavailable" },
    private val saveDefaultModel: suspend (String) -> Unit = {},
    private val restoreGuestFile: suspend (path: String, oldText: String?) -> Boolean = { _, _ -> false },
    private val relaunch: suspend (sessionId: String, options: AntigravitySessionManager.Options) -> Boolean = { _, _ -> false },
    private val onClosed: (String) -> Unit = {},
) : AgentSession {

    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val deduper = CommandDeduper()
    private val relaunchLock = Mutex()

    @Volatile
    private var closed = false
    internal val isClosed: Boolean get() = closed

    override val ref: SessionRef = AntigravityStateMapper.agyRef(sessionId)
    override val capabilities: EngineCapabilities = EngineCapabilities.Antigravity

    private fun fresh(): AgentSessionState = AntigravityStateMapper.map(ref, manager.state.value, externals.value)

    internal fun snapshot(): AgentSessionState = fresh()

    // 与 ClaudeCodeSession 同口径：剥掉逐 token 变化的流式字段再判等，流式输出期间 AntigravityStateMapper.map() 降为 0 次调用，
    // 彻底消除每秒 50~200 次整条会话状态重算与 GC 抖动。
    override val state: StateFlow<AgentSessionState> = combine(
        manager.state.map(::withoutLiveStream).distinctUntilChanged(),
        externals,
    ) { s, ctx ->
        AntigravityStateMapper.map(ref, s, ctx)
    }.stateIn(scope, SharingStarted.Eagerly, fresh())

    override val stream: StateFlow<LiveStream> = manager.state
        .map(AntigravityStateMapper::mapLive)
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, AntigravityStateMapper.mapLive(manager.state.value))

    private fun withoutLiveStream(s: AntigravitySessionManager.State): AntigravitySessionManager.State =
        if (s.streamingText.isEmpty() && s.streamingThinking.isEmpty() && s.liveToolOutput.isEmpty()) s
        else s.copy(streamingText = "", streamingThinking = "", liveToolOutput = emptyMap())

    private val _signals = MutableSharedFlow<SessionSignal>(extraBufferCapacity = 4)
    override val signals: SharedFlow<SessionSignal> = _signals.asSharedFlow()

    override suspend fun submit(command: SessionCommand): CommandResult {
        if (!capabilities.supports(command)) return CommandResult.Unsupported
        if (!deduper.firstSeen(command.commandId)) return CommandResult.Duplicate
        val result = execute(command)
        if (result is CommandResult.Rejected || result == CommandResult.Unsupported) deduper.forget(command.commandId)
        return result
    }

    private suspend fun execute(command: SessionCommand): CommandResult = when (command) {
        is SessionCommand.Send -> send(command)
        is SessionCommand.Interrupt -> interrupt(command)
        is SessionCommand.Resume -> resume(command)
        is SessionCommand.Answer -> answer(command)
        is SessionCommand.SetModel -> setModel(command)
        is SessionCommand.SetEffort -> {
            val eff = command.effortId?.trim()?.takeIf { it.isNotBlank() } ?: "high"
            if (manager.setEffort(eff)) CommandResult.Accepted
            else CommandResult.Rejected("Antigravity session is not running")
        }
        is SessionCommand.SetMode -> {
            if (manager.setMode(command.modeId)) CommandResult.Accepted
            else CommandResult.Rejected("Antigravity session is not running")
        }
        is SessionCommand.SetCwd -> changeSessionDirectory(newCwd = CwdPath.normalize(command.path), addDir = null)
        is SessionCommand.AddDirectory -> changeSessionDirectory(newCwd = null, addDir = CwdPath.normalize(command.path))
        is SessionCommand.RunShell -> runShell(command)
        is SessionCommand.Rename -> {
            val title = command.title.trim()
            if (title.isBlank()) CommandResult.Rejected("Title cannot be blank")
            else {
                metaStore?.update(ref.id) { it.copy(title = title) }
                CommandResult.Accepted
            }
        }
        is SessionCommand.Refresh -> CommandResult.Accepted
        is SessionCommand.Revert -> revertSingle(command.toolUseId)
        is SessionCommand.WithdrawQueued,
        is SessionCommand.SetEngineOption,
        is SessionCommand.StopSubagent,
        is SessionCommand.StopTask,
        is SessionCommand.SetAutoReviewer,
        is SessionCommand.SetAdvisor,
        -> CommandResult.Unsupported
    }

    private suspend fun setModel(command: SessionCommand.SetModel): CommandResult {
        if (command.profileId != null) return CommandResult.Rejected("Antigravity does not use Min provider profiles")
        val target = command.modelId.trim()
        if (target.isEmpty()) {
            // 「跟随默认」：清空新会话默认模型，不把空字符串发给 ACP set_config_option
            if (command.asDefault) saveDefaultModel("")
            val fallback = manager.state.value.models.firstOrNull()?.id
            if (fallback != null && fallback != manager.state.value.currentModelId) {
                val ack = manager.setModelDeferred(fallback)
                if (ack != null) withTimeoutOrNull(SETTINGS_ACK_TIMEOUT_MS) { ack.await() }
            }
            return CommandResult.Accepted
        }
        val ack = manager.setModelDeferred(target)
            ?: return CommandResult.Rejected("Antigravity session is not running")
        val ok = withTimeoutOrNull(SETTINGS_ACK_TIMEOUT_MS) { ack.await() } == true
        if (!ok) return CommandResult.Rejected("Failed to switch Antigravity model to $target")
        if (command.asDefault) saveDefaultModel(target)
        return CommandResult.Accepted
    }

    /**
     * 切换会话工作目录（`SetCwd`）或添加附加目录（`AddDirectory`）：
     * 两者都必须通过 `session/load` 重载子进程才能让 CLI 真正生效。
     * - 串行化在 [relaunchLock] 内；
     * - 回合正在跑时拒绝，防止杀掉进行中的任务；
     * - 重载失败时自动尝试回滚到原配置并明确报错。
     */
    private suspend fun changeSessionDirectory(newCwd: String?, addDir: String?): CommandResult =
        relaunchLock.withLock {
            val cur = manager.state.value
            if (cur.busy) return@withLock CommandResult.Rejected("Cannot change directory while a turn is running")
            val prevOpts = cur.options
            val nextOpts = when {
                newCwd != null -> {
                    if (newCwd == prevOpts.cwd) return@withLock CommandResult.Accepted
                    prevOpts.copy(cwd = newCwd)
                }
                addDir != null -> {
                    if (addDir == prevOpts.cwd || addDir in prevOpts.additionalDirectories) {
                        return@withLock CommandResult.Accepted
                    }
                    prevOpts.copy(additionalDirectories = prevOpts.additionalDirectories + addDir)
                }
                else -> return@withLock CommandResult.Accepted
            }

            if (relaunch(ref.id, nextOpts)) {
                if (addDir != null) {
                    _signals.tryEmit(SessionSignal.Notice("Added directory: $addDir", isError = false))
                }
                CommandResult.Accepted
            } else {
                // 失败尝试恢复原目录进程；恢复失败则 manager 状态已清楚标明 Failed
                relaunch(ref.id, prevOpts)
                CommandResult.Rejected(
                    if (newCwd != null) "Failed to switch working directory to $newCwd"
                    else "Failed to add directory $addDir",
                )
            }
        }

    private suspend fun send(command: SessionCommand.Send): CommandResult {
        if (command.input.isBlank) return CommandResult.Rejected("Message is empty")
        if (command.target != SendTarget.Main) return CommandResult.Unsupported
        if (!ensureRunning()) {
            return CommandResult.Rejected(manager.state.value.errorMessage ?: "Antigravity session could not reconnect")
        }
        val images = command.input.images.map { PromptImage(mimeType = it.mediaType, base64Data = it.base64) }
        return if (manager.sendPrompt(command.input.text, images)) CommandResult.Accepted
        else CommandResult.Rejected("Antigravity session is not ready")
    }

    private fun interrupt(command: SessionCommand.Interrupt): CommandResult {
        val current = fresh()
        val action = stopActionFor(current.turn, current.queuedCount, capabilities)
        if (action == StopAction.Nothing) return CommandResult.Stale("No active turn")
        if (command.expectedTurnId != null && command.expectedTurnId != current.turn?.turnId) {
            return CommandResult.Stale("Turn has changed")
        }
        return if (manager.cancelTurn()) CommandResult.Accepted else CommandResult.Stale("No active turn")
    }

    private suspend fun resume(command: SessionCommand.Resume): CommandResult {
        val offer = fresh().resume ?: return CommandResult.Stale("Nothing to resume")
        if (offer.offerId != command.offerId) return CommandResult.Stale("Resume offer expired")
        if (offer.mode == ResumeMode.RelaunchThenPrompted && !ensureRunning()) {
            return CommandResult.Rejected(manager.state.value.errorMessage ?: "Antigravity session could not reconnect")
        }
        return if (manager.sendPrompt(CONTINUE_PROMPT)) CommandResult.Accepted else CommandResult.Rejected("Session is not running")
    }

    private fun answer(command: SessionCommand.Answer): CommandResult {
        val card = fresh().interactions.firstOrNull { it.id == command.interactionId }
            ?: return CommandResult.Stale("Interaction already answered")
        return when (card) {
            is PendingInteraction.Approval -> {
                val choose = command.answer as? InteractionAnswer.Choose
                    ?: return CommandResult.Rejected("Approval requires a chosen option")
                val rawReq = manager.state.value.pendingPermissions.firstOrNull { it.rpcId.content == card.id }
                    ?: return CommandResult.Stale("Permission request expired")
                val acpOptId = AntigravityStateMapper.acpPermissionOptionId(rawReq, choose.optionId)
                    ?: return CommandResult.Rejected("Invalid permission option: ${choose.optionId}")
                if (manager.answerPermission(card.id, acpOptId)) CommandResult.Accepted
                else CommandResult.Stale("Permission request expired")
            }
            is PendingInteraction.Question -> {
                val rawReq = manager.state.value.pendingElicitations.firstOrNull { it.rpcId.content == card.id }
                    ?: return CommandResult.Stale("Question expired")
                when (val ans = command.answer) {
                    is InteractionAnswer.Answer -> {
                        val content = AntigravityStateMapper.buildElicitationContent(rawReq, ans).getOrElse { err ->
                            return CommandResult.Rejected(err.message ?: "Invalid form input")
                        }
                        if (manager.answerElicitation(card.id, content)) CommandResult.Accepted
                        else CommandResult.Stale("Question expired")
                    }
                    InteractionAnswer.Decline -> {
                        if (manager.declineElicitation(card.id)) CommandResult.Accepted
                        else CommandResult.Stale("Question expired")
                    }
                    is InteractionAnswer.Choose -> CommandResult.Rejected("Question requires answer or decline")
                }
            }
            is PendingInteraction.PlanReview -> CommandResult.Unsupported
        }
    }

    private suspend fun runShell(command: SessionCommand.RunShell): CommandResult {
        val cmd = command.command.trim()
        if (cmd.isEmpty()) return CommandResult.Rejected("Command cannot be blank")
        val cwd = manager.state.value.options.cwd
        manager.appendLocalItem(ChatItem.UserText("agy-sh-in-${System.nanoTime()}", "! $cmd"))
        val output = runLocalShell(cwd, cmd)
        manager.appendLocalItem(ChatItem.Note("agy-sh-out-${System.nanoTime()}", output))
        return CommandResult.Accepted
    }

    private suspend fun ensureRunning(): Boolean {
        if (manager.state.value.status == SessionStatus.Running) return true
        return relaunchLock.withLock {
            when (manager.state.value.status) {
                SessionStatus.Running -> true
                SessionStatus.Starting -> withTimeoutOrNull(RELAUNCH_WAIT_MS) {
                    manager.state.first {
                        (it.status == SessionStatus.Running && it.sessionId != null) ||
                            it.status == SessionStatus.Failed ||
                            it.status == SessionStatus.Closed
                    }
                }?.status == SessionStatus.Running
                else -> relaunch(ref.id, manager.state.value.options)
            }
        }
    }

    override suspend fun hasCheckpoint(toolUseId: String): Boolean = manager.hasRevertSnapshot(toolUseId)

    override suspend fun checkpointed(toolUseIds: Collection<String>): Set<String> =
        toolUseIds.filterTo(LinkedHashSet()) { manager.hasRevertSnapshot(it) }

    override suspend fun revertFile(name: String, toolUseIds: List<String>): Set<String> {
        val reverted = LinkedHashSet<String>()
        // 逆序（新 → 旧）还原，确保最终落回最早那次改动前的状态
        for (id in toolUseIds.asReversed()) {
            val entries = manager.revertSnapshotsOf(id)
            if (entries.isEmpty()) continue
            val allOk = entries.all { entry -> restoreGuestFile(entry.path, entry.oldText) }
            if (allOk) reverted += id
        }
        return reverted
    }

    private suspend fun revertSingle(toolUseId: String): CommandResult {
        val entries = manager.revertSnapshotsOf(toolUseId)
        if (entries.isEmpty()) return CommandResult.Stale("No revert snapshot for $toolUseId")
        val allOk = entries.all { entry -> restoreGuestFile(entry.path, entry.oldText) }
        return if (allOk) CommandResult.Accepted else CommandResult.Rejected("Failed to revert file edit")
    }

    override suspend fun searchFiles(query: String, limit: Int): List<String> = searchFiles.invoke(query, limit)

    override suspend fun close(reason: CloseReason) {
        if (closed) return
        closed = true
        manager.close()
        onClosed(ref.id)
        scope.cancel()
    }

    private companion object {
        const val RELAUNCH_WAIT_MS = 30_000L
        const val SETTINGS_ACK_TIMEOUT_MS = 15_000L
    }
}
