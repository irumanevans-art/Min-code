package dev.min.code.core.antigravity

import dev.min.code.core.json.int
import dev.min.code.core.json.str
import dev.min.code.core.rootfs.DEFAULT_CWD
import dev.min.code.core.session.ChatItem
import dev.min.code.core.session.SessionStatus
import dev.min.code.core.session.appendProcessOutputLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.workspace.ProcessTreeKill
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

fun interface AntigravityProcessLauncher {
    fun start(extraArgs: List<String>): Process
}

/** 回合结束原因（供 ▶ 续跑提示与通知判断，与 CodexTurnEnd 同口径）。 */
data class AntigravityTurnEnd(
    val kind: Kind,
    val message: String? = null,
    val atMs: Long = System.currentTimeMillis(),
) {
    enum class Kind { Completed, Cancelled, Failed, EngineExited }
}

/**
 * 管一个 `agy acp --stdio` 进程，驱动单条 Antigravity 会话的完整生命周期。
 *
 * 关键状态机不变量：
 * 1. **连接代次隔离（`activeGeneration`）**：旧进程的 stdout/stderr/退出回调绝不能覆盖新连接状态；
 * 2. **统一断流结算**：EOF、读异常（`IOException`）、写管道断裂走同一出口结算 `busy -> EngineExited`；
 * 3. **非阻塞串行 IO 写队列**：永不在状态锁或主线程上同步 `flush()`；写失败触发连接失效并统一结算；
 * 4. **逻辑回合与 Steering 分离**：忙碌中插话共享稳定 `turnId`，跟踪全部在途 `prompt` RPC ID，仅当全部返回才结算回合；
 * 5. **服务端确认的权限与配置**：`setMode` / `setModel` / `setEffort` 不在发包前乐观改当前值，服务端拒绝时界面保持真实生效值；
 *    若有初始目标权限模式，先完成 `session/set_mode` 确认后再进入 `Running` 开放首条 prompt；
 * 6. **取消竞态保护**：`cancelTurn()` 取消已入队卡片并标记 `cancellingTurn`，期间新到卡片直接回取消。
 */
class AntigravitySessionManager(
    private val clientVersion: String = "2.1.40",
    private val processLauncher: AntigravityProcessLauncher,
) : AutoCloseable {

    data class FileRevertEntry(
        val path: String,
        /** `null` 表示该文件是本次工具新建的（撤销时应删除）。 */
        val oldText: String?,
    )

    data class Options(
        val cwd: String = DEFAULT_CWD,
        val additionalDirectories: List<String> = emptyList(),
        val mcpServers: List<AcpMcpServer> = emptyList(),
        val model: String? = null,
        val effort: String? = null,
        val mode: String? = null,
    )

    data class State(
        val status: SessionStatus = SessionStatus.Idle,
        val sessionId: String? = null,
        val title: String? = null,
        val tierName: String? = null,
        val items: List<ChatItem> = emptyList(),
        val streamingText: String = "",
        val streamingThinking: String = "",
        val liveToolOutput: Map<String, String> = emptyMap(),
        val busy: Boolean = false,
        val turnId: String? = null,
        val turnStartedAt: Long? = null,
        val lastTurnDurationMs: Long? = null,
        val lastTurnEnd: AntigravityTurnEnd? = null,
        val errorMessage: String? = null,
        val authRequired: Boolean = false,
        val pendingPermissions: List<AcpIncoming.PermissionRequest> = emptyList(),
        val pendingElicitations: List<AcpIncoming.ElicitationRequest> = emptyList(),
        val models: List<AcpSelectChoice> = emptyList(),
        val currentModelId: String? = null,
        val efforts: List<AcpSelectChoice> = emptyList(),
        val currentEffortId: String? = null,
        val modes: List<AcpSelectChoice> = emptyList(),
        val currentModeId: String = AntigravityPermissionMode.DEFAULT.wire,
        val slashCommands: List<AcpSlashCommand> = emptyList(),
        val planMarkdown: String? = null,
        val contextUsed: Int? = null,
        val contextLimit: Int? = null,
        val lastTurnInputTokens: Int? = null,
        val lastTurnOutputTokens: Int? = null,
        val lastTurnCachedReadTokens: Int? = null,
        val lastTurnThoughtTokens: Int? = null,
        val costAmount: Double? = null,
        val costCurrency: String? = null,
        val applyingSettings: Boolean = false,
        val options: Options = Options(),
    )

    private sealed interface PendingRpc {
        data object Initialize : PendingRpc
        data object SessionNew : PendingRpc
        data object SessionLoad : PendingRpc
        data class Prompt(val isSteering: Boolean, val isCompact: Boolean = false) : PendingRpc
        data class SetMode(val requestedModeId: String, val gateInitialReady: Boolean = false) : PendingRpc
        data class SetConfig(
            val configId: String,
            val requestedValue: String,
            val ack: CompletableDeferred<Boolean>? = null,
        ) : PendingRpc
        data object Close : PendingRpc
    }

    private class Connection(
        val gen: Long,
        val process: Process,
        val writeChannel: Channel<String>,
        var readerJob: Job? = null,
        var stderrJob: Job? = null,
        var writerJob: Job? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextId = AtomicLong(0)
    private val nextItemId = AtomicLong(0)
    private val generationSeq = AtomicLong(0)
    private val lock = Any()

    private val pendingRpcs = mutableMapOf<String, PendingRpc>()
    private val activePromptRpcIds = LinkedHashSet<String>()
    private val revertSnapshots = LinkedHashMap<String, LinkedHashMap<String, FileRevertEntry>>()
    private var revertSnapshotChars = 0L

    /** 流式正文/思考的 O(1) StringBuilder 缓冲 + 32ms 节流合并发射，避免每个 token 做 O(N²) 字符串拼接与高频重组。 */
    private val liveTextBuf = StringBuilder()
    private val liveThinkingBuf = StringBuilder()
    private var streamFlushJob: Job? = null
    private var streamDirty = false

    fun hasRevertSnapshot(toolUseId: String): Boolean = synchronized(lock) {
        revertSnapshots[toolUseId]?.isNotEmpty() == true
    }

    fun revertSnapshotsOf(toolUseId: String): List<FileRevertEntry> = synchronized(lock) {
        revertSnapshots[toolUseId]?.values?.toList().orEmpty()
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var activeGen: Long = 0L

    @Volatile
    private var connection: Connection? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var replayingHistory = false

    @Volatile
    private var cancellingTurn = false

    @Volatile
    private var loadTargetSessionId: String? = null

    @Volatile
    private var desiredOnReady: Options = Options()

    private val replayUserBuffer = StringBuilder()
    private val replayThoughtBuffer = StringBuilder()
    private val replayAgentBuffer = StringBuilder()

    /** 启动一条全新的 Antigravity ACP 会话（`initialize` → `session/new`）。 */
    fun startNew(options: Options) {
        launchProcess(options = options, loadSessionId = null, preserveExistingItems = false)
    }

    /** 加载已有 Antigravity 会话（`initialize` → `session/load`）。 */
    fun loadExisting(sessionId: String, options: Options, preserveExistingItems: Boolean = false) {
        launchProcess(options = options, loadSessionId = sessionId, preserveExistingItems = preserveExistingItems)
    }

    private fun launchProcess(options: Options, loadSessionId: String?, preserveExistingItems: Boolean) {
        stopInternal(emitClosed = false)
        val gen = generationSeq.incrementAndGet()
        synchronized(lock) {
            activeGen = gen
            stopping = false
            replayingHistory = loadSessionId != null
            cancellingTurn = false
            loadTargetSessionId = loadSessionId
            desiredOnReady = options
            pendingRpcs.clear()
            activePromptRpcIds.clear()
            liveTextBuf.setLength(0)
            liveThinkingBuf.setLength(0)
            streamDirty = false
            streamFlushJob?.cancel()
            streamFlushJob = null
            replayUserBuffer.setLength(0)
            replayThoughtBuffer.setLength(0)
            replayAgentBuffer.setLength(0)
            val prev = _state.value
            _state.value = State(
                status = SessionStatus.Starting,
                sessionId = loadSessionId,
                title = if (preserveExistingItems) prev.title else null,
                items = if (preserveExistingItems) prev.items else emptyList(),
                options = options,
            )
        }

        val extraArgs = options.additionalDirectories.flatMap { listOf("--add-dir", it) }
        val proc = try {
            processLauncher.start(extraArgs)
        } catch (e: Exception) {
            synchronized(lock) {
                if (activeGen == gen) {
                    _state.value = _state.value.copy(
                        status = SessionStatus.Failed,
                        errorMessage = e.message ?: "Failed to start agy acp",
                    )
                }
            }
            return
        }

        val writeCh = Channel<String>(Channel.UNLIMITED)
        val conn = Connection(gen = gen, process = proc, writeChannel = writeCh)
        val installed = synchronized(lock) {
            if (activeGen != gen || stopping) {
                false
            } else {
                connection = conn
                true
            }
        }
        if (!installed) {
            writeCh.close()
            reapProcess(proc)
            return
        }

        conn.writerJob = scope.launch { writeLoop(conn) }
        conn.stderrJob = scope.launch { drainStderr(conn) }
        conn.readerJob = scope.launch { readStdoutLoop(conn) }

        val initId = nextId.incrementAndGet()
        sendRpc(gen, initId, PendingRpc.Initialize, AntigravityAcpProtocol.initializeRequest(initId, clientVersion))
    }

    /** 发送用户消息（含可选图片）；若当前回合正在运行，作为 steering 追加到同一逻辑回合（不覆盖 `turnId`）。 */
    fun sendPrompt(text: String, images: List<PromptImage> = emptyList()): Boolean {
        val cleanText = text.trim()
        if (cleanText.isEmpty() && images.isEmpty()) return false
        val reqId = nextId.incrementAndGet()
        val reqIdStr = reqId.toString()
        val now = System.currentTimeMillis()
        val display = buildString {
            if (cleanText.isNotEmpty()) append(cleanText)
            if (images.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("[${images.size} image(s)]")
            }
        }

        val (gen, sid, payload) = synchronized(lock) {
            val s = _state.value
            val conn = connection ?: return false
            if (s.status != SessionStatus.Running || s.sessionId == null) return false
            val sessionId = s.sessionId
            val isSteering = activePromptRpcIds.isNotEmpty()
            val turnId = if (isSteering && s.turnId != null) s.turnId else "agy-turn-$reqId"
            val startedAt = if (isSteering && s.turnStartedAt != null) s.turnStartedAt else now
            val rpcPayload = AntigravityAcpProtocol.sessionPromptRequest(reqId, sessionId, cleanText, images)
            if (!conn.writeChannel.trySend(rpcPayload).isSuccess) return false

            val isCompact = cleanText.equals("/compact", ignoreCase = true) || cleanText.startsWith("/compact ", ignoreCase = true)
            cancellingTurn = false
            pendingRpcs[reqIdStr] = PendingRpc.Prompt(isSteering = isSteering, isCompact = isCompact)
            activePromptRpcIds.add(reqIdStr)
            val (curThinking, curText) = drainLiveBuffersLocked(s)
            val flushed = flushStreamingIntoItems(s.items, curThinking, curText)
            _state.value = s.copy(
                items = flushed + ChatItem.UserText("agy-u-${nextItemId.incrementAndGet()}", display),
                streamingText = "",
                streamingThinking = "",
                busy = true,
                turnId = turnId,
                turnStartedAt = startedAt,
                errorMessage = null,
            )
            Triple(conn.gen, sessionId, rpcPayload)
        }
        return gen > 0 && sid.isNotEmpty() && payload.isNotEmpty()
    }

    /** 打断当前回合（不杀进程），按 ACP 规范同时取消所有挂起审批与提问，并拦住取消竞态期间的新卡片。 */
    fun cancelTurn(): Boolean {
        val frames = mutableListOf<String>()
        val ok = synchronized(lock) {
            val conn = connection ?: return false
            val s = _state.value
            val sid = s.sessionId ?: return false
            if (!s.busy) return false
            cancellingTurn = true
            for (p in s.pendingPermissions) {
                frames += AntigravityAcpProtocol.permissionCancelledResponse(p.rpcId)
            }
            for (e in s.pendingElicitations) {
                frames += AntigravityAcpProtocol.elicitationActionResponse(e.rpcId, "cancel")
            }
            frames += AntigravityAcpProtocol.sessionCancelNotification(sid)
            val allSent = frames.all { conn.writeChannel.trySend(it).isSuccess }
            if (allSent) {
                _state.value = s.copy(
                    pendingPermissions = emptyList(),
                    pendingElicitations = emptyList(),
                )
            }
            allSent
        }
        return ok
    }

    fun answerPermission(rpcId: String, optionId: String): Boolean = synchronized(lock) {
        val conn = connection ?: return false
        val s = _state.value
        val target = s.pendingPermissions.firstOrNull { it.rpcId.content == rpcId } ?: return false
        val frame = AntigravityAcpProtocol.permissionSelectedResponse(target.rpcId, optionId)
        if (!conn.writeChannel.trySend(frame).isSuccess) return false
        _state.value = s.copy(pendingPermissions = s.pendingPermissions.filterNot { it.rpcId.content == rpcId })
        true
    }

    fun answerElicitation(rpcId: String, content: JsonObject): Boolean = synchronized(lock) {
        val conn = connection ?: return false
        val s = _state.value
        val target = s.pendingElicitations.firstOrNull { it.rpcId.content == rpcId } ?: return false
        val frame = AntigravityAcpProtocol.elicitationAcceptResponse(target.rpcId, content)
        if (!conn.writeChannel.trySend(frame).isSuccess) return false
        _state.value = s.copy(pendingElicitations = s.pendingElicitations.filterNot { it.rpcId.content == rpcId })
        true
    }

    fun declineElicitation(rpcId: String): Boolean = synchronized(lock) {
        val conn = connection ?: return false
        val s = _state.value
        val target = s.pendingElicitations.firstOrNull { it.rpcId.content == rpcId } ?: return false
        val frame = AntigravityAcpProtocol.elicitationActionResponse(target.rpcId, "decline")
        if (!conn.writeChannel.trySend(frame).isSuccess) return false
        _state.value = s.copy(pendingElicitations = s.pendingElicitations.filterNot { it.rpcId.content == rpcId })
        true
    }

    /** 请求切换权限模式：服务端确认前绝不乐观改 `currentModeId`。 */
    fun setMode(modeId: String): Boolean {
        val (gen, sid) = synchronized(lock) {
            val conn = connection ?: return false
            val s = _state.value
            val sessionId = s.sessionId ?: return false
            if (s.status != SessionStatus.Running) return false
            _state.value = s.copy(applyingSettings = true)
            conn.gen to sessionId
        }
        val reqId = nextId.incrementAndGet()
        return sendRpc(
            gen = gen,
            id = reqId,
            kind = PendingRpc.SetMode(requestedModeId = modeId, gateInitialReady = false),
            payload = AntigravityAcpProtocol.setModeRequest(reqId, sid, modeId),
        )
    }

    /** 请求切换模型：服务端确认后才更新 `currentModelId` 并完成返回的 [CompletableDeferred]。 */
    fun setModel(modelId: String): Boolean = setModelDeferred(modelId) != null

    internal fun setModelDeferred(modelId: String): CompletableDeferred<Boolean>? {
        val (gen, sid) = synchronized(lock) {
            val conn = connection ?: return null
            val s = _state.value
            val sessionId = s.sessionId ?: return null
            if (s.status != SessionStatus.Running) return null
            _state.value = s.copy(applyingSettings = true)
            conn.gen to sessionId
        }
        val reqId = nextId.incrementAndGet()
        val ack = CompletableDeferred<Boolean>()
        val sent = sendRpc(
            gen = gen,
            id = reqId,
            kind = PendingRpc.SetConfig("model", modelId, ack),
            payload = AntigravityAcpProtocol.setConfigOptionRequest(reqId, sid, "model", modelId),
        )
        if (!sent) {
            ack.complete(false)
            return null
        }
        return ack
    }

    /** 请求切换思考强度：服务端确认前不乐观改 `currentEffortId`。 */
    fun setEffort(effortId: String): Boolean {
        val (gen, sid) = synchronized(lock) {
            val conn = connection ?: return false
            val s = _state.value
            val sessionId = s.sessionId ?: return false
            if (s.status != SessionStatus.Running) return false
            _state.value = s.copy(applyingSettings = true)
            conn.gen to sessionId
        }
        val reqId = nextId.incrementAndGet()
        return sendRpc(
            gen = gen,
            id = reqId,
            kind = PendingRpc.SetConfig("thought_level", effortId),
            payload = AntigravityAcpProtocol.setConfigOptionRequest(reqId, sid, "thought_level", effortId),
        )
    }

    fun appendLocalItem(item: ChatItem) {
        synchronized(lock) {
            _state.value = _state.value.copy(items = _state.value.items + item)
        }
    }

    fun stop() = stopInternal(emitClosed = true)

    private fun stopInternal(emitClosed: Boolean) {
        val doomed: Connection?
        val sid: String?
        val pendingAcks: List<CompletableDeferred<Boolean>>
        synchronized(lock) {
            activeGen = generationSeq.incrementAndGet()
            stopping = true
            doomed = connection
            connection = null
            sid = _state.value.sessionId
            pendingAcks = pendingRpcs.values.mapNotNull { (it as? PendingRpc.SetConfig)?.ack }
            pendingRpcs.clear()
            activePromptRpcIds.clear()
        }
        pendingAcks.forEach { it.complete(false) }

        if (doomed != null) {
            if (sid != null) {
                val closeId = nextId.incrementAndGet()
                doomed.writeChannel.trySend(AntigravityAcpProtocol.sessionCloseRequest(closeId, sid))
            }
            doomed.writeChannel.close()
            doomed.writerJob?.cancel()
            doomed.readerJob?.cancel()
            doomed.stderrJob?.cancel()
            reapProcess(doomed.process)
        }
        if (emitClosed) {
            synchronized(lock) {
                val s = _state.value
                val (curThinking, curText) = drainLiveBuffersLocked(s)
                val flushed = flushStreamingIntoItems(s.items, curThinking, curText)
                _state.value = s.copy(
                    status = if (s.status == SessionStatus.Idle) SessionStatus.Idle else SessionStatus.Closed,
                    items = flushed,
                    streamingText = "",
                    streamingThinking = "",
                    liveToolOutput = emptyMap(),
                    busy = false,
                    turnId = null,
                    turnStartedAt = null,
                    applyingSettings = false,
                    pendingPermissions = emptyList(),
                    pendingElicitations = emptyList(),
                )
            }
        }
    }

    override fun close() {
        stopInternal(emitClosed = true)
        scope.cancel()
    }

    // ---------------------------------------------------------------- IO 读写循环（按连接代次严格隔离）

    private suspend fun writeLoop(conn: Connection) {
        try {
            BufferedWriter(OutputStreamWriter(conn.process.outputStream, Charsets.UTF_8)).use { writer ->
                for (line in conn.writeChannel) {
                    if (activeGen != conn.gen) break
                    writer.write(line)
                    writer.newLine()
                    writer.flush()
                }
            }
        } catch (e: Exception) {
            if (activeGen == conn.gen && !stopping) {
                // 写管道断裂：主动关闭进程触发统一退出结算，不让挂起请求/卡片静默悬空
                reapProcess(conn.process)
                settleConnectionEnded(conn, exitCode = null, ioError = e.message ?: "Antigravity pipe write failed")
            }
        }
    }

    private fun readStdoutLoop(conn: Connection) {
        var readError: String? = null
        try {
            BufferedReader(InputStreamReader(conn.process.inputStream, Charsets.UTF_8)).use { reader ->
                while (activeGen == conn.gen) {
                    val line = reader.readLine() ?: break
                    val incoming = AntigravityAcpProtocol.parseLine(line) ?: continue
                    if (activeGen != conn.gen) break
                    handleIncoming(conn, incoming)
                }
            }
        } catch (e: Exception) {
            if (activeGen == conn.gen && !stopping) {
                readError = e.message ?: "Antigravity stream interrupted"
            }
        } finally {
            val exitCode = runCatching { conn.process.waitFor() }.getOrNull()
            settleConnectionEnded(conn, exitCode = exitCode, ioError = readError)
        }
    }

    private fun settleConnectionEnded(conn: Connection, exitCode: Int?, ioError: String?) {
        val pendingAcks: List<CompletableDeferred<Boolean>>
        synchronized(lock) {
            if (activeGen != conn.gen) return
            val wasActive = connection === conn
            if (wasActive) {
                connection = null
            } else {
                return
            }
            conn.writeChannel.close()
            pendingAcks = pendingRpcs.values.mapNotNull { (it as? PendingRpc.SetConfig)?.ack }
            pendingRpcs.clear()
            activePromptRpcIds.clear()
            if (stopping) {
                pendingAcks.forEach { it.complete(false) }
                return
            }
            val s = _state.value
            val (curThinking, curText) = drainLiveBuffersLocked(s)
            val flushed = flushStreamingIntoItems(s.items, curThinking, curText)
            val reason = ioError ?: s.errorMessage ?: "agy process exited (exit=$exitCode)"
            val end = if (s.busy) {
                AntigravityTurnEnd(AntigravityTurnEnd.Kind.EngineExited, reason)
            } else {
                s.lastTurnEnd
            }
            val failed = s.busy || ioError != null || s.status == SessionStatus.Starting ||
                s.status == SessionStatus.Failed || (exitCode != null && exitCode != 0)
            _state.value = s.copy(
                status = if (failed) SessionStatus.Failed else SessionStatus.Closed,
                items = flushed,
                streamingText = "",
                streamingThinking = "",
                liveToolOutput = emptyMap(),
                busy = false,
                turnId = null,
                turnStartedAt = null,
                applyingSettings = false,
                pendingPermissions = emptyList(),
                pendingElicitations = emptyList(),
                lastTurnEnd = end,
                errorMessage = if (failed) reason else s.errorMessage,
            )
        }
        pendingAcks.forEach { it.complete(false) }
    }

    private fun drainStderr(conn: Connection) {
        runCatching {
            BufferedReader(InputStreamReader(conn.process.errorStream, Charsets.UTF_8)).use { reader ->
                val batch = ArrayList<String>(16)
                while (activeGen == conn.gen) {
                    val first = reader.readLine() ?: break
                    if (first.isNotBlank()) batch.add(first)
                    while (batch.size < 16 && reader.ready()) {
                        val next = reader.readLine() ?: break
                        if (next.isNotBlank()) batch.add(next)
                    }
                    if (batch.isEmpty()) continue
                    synchronized(lock) {
                        if (activeGen != conn.gen) return
                        var items = _state.value.items
                        for (line in batch) {
                            items = appendProcessOutputLine(items, line, "agy-err-${nextItemId.incrementAndGet()}")
                        }
                        _state.value = _state.value.copy(items = items)
                    }
                    batch.clear()
                }
            }
        }
    }

    // ---------------------------------------------------------------- ACP 消息处理

    private fun handleIncoming(conn: Connection, msg: AcpIncoming) {
        when (msg) {
            is AcpIncoming.RpcResult -> handleRpcResult(conn, msg)
            is AcpIncoming.RpcError -> handleRpcError(conn, msg)
            is AcpIncoming.SessionUpdate -> handleSessionUpdate(conn.gen, msg.update)
            is AcpIncoming.PermissionRequest -> {
                val replyCancel = synchronized(lock) {
                    if (activeGen != conn.gen) return
                    if (cancellingTurn) {
                        true
                    } else {
                        val s = _state.value
                        _state.value = s.copy(pendingPermissions = s.pendingPermissions + msg)
                        false
                    }
                }
                if (replyCancel) {
                    conn.writeChannel.trySend(AntigravityAcpProtocol.permissionCancelledResponse(msg.rpcId))
                }
            }
            is AcpIncoming.ElicitationRequest -> {
                if (msg.mode != "form") {
                    // initialize 仅宣告了 elicitation.form；未宣告的模式按协议返回 -32601
                    conn.writeChannel.trySend(
                        AntigravityAcpProtocol.rpcErrorResponse(
                            msg.rpcId,
                            -32601,
                            "Unsupported elicitation mode: ${msg.mode}",
                        ),
                    )
                    return
                }
                val replyCancel = synchronized(lock) {
                    if (activeGen != conn.gen) return
                    if (cancellingTurn) {
                        true
                    } else {
                        val s = _state.value
                        _state.value = s.copy(pendingElicitations = s.pendingElicitations + msg)
                        false
                    }
                }
                if (replyCancel) {
                    conn.writeChannel.trySend(AntigravityAcpProtocol.elicitationActionResponse(msg.rpcId, "cancel"))
                }
            }
            is AcpIncoming.UnsupportedRequest -> {
                conn.writeChannel.trySend(
                    AntigravityAcpProtocol.rpcErrorResponse(msg.rpcId, -32601, "Method not supported: ${msg.method}"),
                )
            }
            AcpIncoming.Ignored -> Unit
        }
    }

    private fun handleRpcResult(conn: Connection, msg: AcpIncoming.RpcResult) {
        val kind = synchronized(lock) {
            if (activeGen != conn.gen) return
            pendingRpcs.remove(msg.id)
        } ?: return

        when (kind) {
            PendingRpc.Initialize -> {
                val init = AntigravityAcpProtocol.parseInitializeResult(msg.result)
                if (init.protocolVersion != AntigravityAcpProtocol.PROTOCOL_VERSION) {
                    failHandshake(conn, "Unsupported ACP protocol version: ${init.protocolVersion}")
                    return
                }
                val targetLoad = loadTargetSessionId
                if (targetLoad != null && !init.loadSession) {
                    failHandshake(conn, "Antigravity CLI does not advertise loadSession capability")
                    return
                }
                val opts = desiredOnReady
                val reqId = nextId.incrementAndGet()
                if (targetLoad != null) {
                    sendRpc(
                        conn.gen,
                        reqId,
                        PendingRpc.SessionLoad,
                        AntigravityAcpProtocol.sessionLoadRequest(
                            id = reqId,
                            sessionId = targetLoad,
                            cwd = opts.cwd,
                            additionalDirectories = opts.additionalDirectories,
                            mcpServers = opts.mcpServers,
                        ),
                    )
                } else {
                    sendRpc(
                        conn.gen,
                        reqId,
                        PendingRpc.SessionNew,
                        AntigravityAcpProtocol.sessionNewRequest(
                            id = reqId,
                            cwd = opts.cwd,
                            additionalDirectories = opts.additionalDirectories,
                            mcpServers = opts.mcpServers,
                        ),
                    )
                }
            }
            PendingRpc.SessionNew, PendingRpc.SessionLoad -> {
                val setup = AntigravityAcpProtocol.parseSessionSetup(msg.result)
                val sid = setup.sessionId.ifBlank { loadTargetSessionId.orEmpty() }
                val wanted = desiredOnReady
                val needsInitialMode = wanted.mode?.takeIf { it.isNotBlank() && it != (setup.currentModeId ?: AntigravityPermissionMode.DEFAULT.wire) }

                synchronized(lock) {
                    if (activeGen != conn.gen) return
                    replayingHistory = false
                    val s = _state.value
                    val extraReplay = buildList {
                        addAll(s.items)
                        flushReplayBuffers(this)
                    }
                    // 若用户指定了与服务端不同的初始权限模式，先确认 set_mode 再进入 Running，防止首条 prompt 跑在旧权限下
                    val nextStatus = if (needsInitialMode != null) SessionStatus.Starting else SessionStatus.Running
                    _state.value = applySetup(
                        s.copy(status = nextStatus, sessionId = sid, items = extraReplay),
                        setup,
                    )
                }
                if (needsInitialMode != null) {
                    val reqId = nextId.incrementAndGet()
                    sendRpc(
                        conn.gen,
                        reqId,
                        PendingRpc.SetMode(requestedModeId = needsInitialMode, gateInitialReady = true),
                        AntigravityAcpProtocol.setModeRequest(reqId, sid, needsInitialMode),
                    )
                }
                applyInitialNonModePreferences(conn.gen, sid)
            }
            is PendingRpc.Prompt -> {
                val parsed = AntigravityAcpProtocol.parsePromptResult(msg.result)
                val stopReason = parsed.stopReason
                val now = System.currentTimeMillis()
                synchronized(lock) {
                    if (activeGen != conn.gen) return
                    activePromptRpcIds.remove(msg.id)
                    if (activePromptRpcIds.isNotEmpty()) {
                        // 逻辑回合里还有另一个在途 prompt（例如 steering 先返回或主 prompt 先返回），保持回合活跃
                        return
                    }
                    cancellingTurn = false
                    val s = _state.value
                    val (curThinking, curText) = drainLiveBuffersLocked(s)
                    val duration = s.turnStartedAt?.let { (now - it).coerceAtLeast(0L) }
                    val hadNoAssistantReply = curText.isBlank() && curThinking.isBlank()
                    val baseItems = flushStreamingIntoItems(
                        s.items,
                        curThinking,
                        curText,
                        durationMs = duration,
                        finishedAt = now,
                    )
                    // 实测 /compact 正常完成时不输出正文文本，补一条简洁回执让用户明确知道上下文已压缩
                    val items = if (kind.isCompact && stopReason != "cancelled" && hadNoAssistantReply) {
                        val ctxNote = s.contextUsed?.let { used ->
                            "Context compacted (${used / 1000}k tokens)."
                        } ?: "Context compacted."
                        baseItems + ChatItem.Note("agy-compact-${nextItemId.incrementAndGet()}", ctxNote)
                    } else {
                        baseItems
                    }
                    val endKind = if (stopReason == "cancelled") AntigravityTurnEnd.Kind.Cancelled else AntigravityTurnEnd.Kind.Completed
                    _state.value = s.copy(
                        items = items,
                        streamingText = "",
                        streamingThinking = "",
                        liveToolOutput = emptyMap(),
                        busy = false,
                        turnId = null,
                        turnStartedAt = null,
                        lastTurnDurationMs = duration,
                        lastTurnInputTokens = parsed.inputTokens ?: s.lastTurnInputTokens,
                        lastTurnOutputTokens = parsed.outputTokens ?: s.lastTurnOutputTokens,
                        lastTurnCachedReadTokens = parsed.cachedReadTokens ?: s.lastTurnCachedReadTokens,
                        lastTurnThoughtTokens = parsed.thoughtTokens ?: s.lastTurnThoughtTokens,
                        lastTurnEnd = AntigravityTurnEnd(endKind, atMs = now),
                    )
                }
            }
            is PendingRpc.SetMode -> synchronized(lock) {
                if (activeGen != conn.gen) return
                val s = _state.value
                _state.value = s.copy(
                    status = if (kind.gateInitialReady && s.status == SessionStatus.Starting) SessionStatus.Running else s.status,
                    currentModeId = kind.requestedModeId,
                    options = s.options.copy(mode = kind.requestedModeId),
                    applyingSettings = hasPendingSettingsLocked(),
                )
            }
            is PendingRpc.SetConfig -> {
                val opts = AntigravityAcpProtocol.parseConfigOptions(msg.result["configOptions"] as? JsonArray)
                synchronized(lock) {
                    if (activeGen != conn.gen) {
                        kind.ack?.complete(false)
                        return
                    }
                    var next = _state.value.copy(applyingSettings = hasPendingSettingsLocked())
                    next = if (opts.isNotEmpty()) {
                        applyConfigOptions(next, opts)
                    } else {
                        when (kind.configId) {
                            "model" -> next.copy(currentModelId = kind.requestedValue)
                            "thought_level" -> next.copy(currentEffortId = kind.requestedValue)
                            else -> next
                        }
                    }
                    next = when (kind.configId) {
                        "model" -> next.copy(options = next.options.copy(model = next.currentModelId))
                        "thought_level" -> next.copy(options = next.options.copy(effort = next.currentEffortId))
                        else -> next
                    }
                    _state.value = next
                }
                kind.ack?.complete(true)
            }
            PendingRpc.Close -> Unit
        }
    }

    private fun handleRpcError(conn: Connection, msg: AcpIncoming.RpcError) {
        val kind = synchronized(lock) {
            if (activeGen != conn.gen) return
            pendingRpcs.remove(msg.id)
        }
        val isAuth = msg.code == AntigravityAcpProtocol.ERROR_AUTH_REQUIRED
        synchronized(lock) {
            if (activeGen != conn.gen) return
            val s = _state.value
            val now = System.currentTimeMillis()
            val (curThinking, curText) = drainLiveBuffersLocked(s)
            val flushed = flushStreamingIntoItems(s.items, curThinking, curText)
            when (kind) {
                PendingRpc.Initialize, PendingRpc.SessionNew, PendingRpc.SessionLoad -> {
                    replayingHistory = false
                    _state.value = s.copy(
                        status = SessionStatus.Failed,
                        items = flushed,
                        streamingText = "",
                        streamingThinking = "",
                        busy = false,
                        turnId = null,
                        turnStartedAt = null,
                        authRequired = isAuth,
                        errorMessage = if (isAuth) "Antigravity authentication required" else msg.message,
                    )
                }
                is PendingRpc.Prompt -> {
                    activePromptRpcIds.remove(msg.id)
                    if (activePromptRpcIds.isNotEmpty()) {
                        // 插话被拒但主回合仍在运行：记一条错误提示，不提前结束主回合
                        _state.value = s.copy(
                            items = s.items + ChatItem.Note("agy-note-${nextItemId.incrementAndGet()}", msg.message, isError = true),
                        )
                    } else {
                        cancellingTurn = false
                        val duration = s.turnStartedAt?.let { (now - it).coerceAtLeast(0L) }
                        _state.value = s.copy(
                            items = flushed + ChatItem.Note("agy-note-${nextItemId.incrementAndGet()}", msg.message, isError = true),
                            streamingText = "",
                            streamingThinking = "",
                            busy = false,
                            turnId = null,
                            turnStartedAt = null,
                            lastTurnDurationMs = duration,
                            lastTurnEnd = AntigravityTurnEnd(AntigravityTurnEnd.Kind.Failed, msg.message, now),
                            authRequired = isAuth,
                            errorMessage = msg.message,
                        )
                    }
                }
                is PendingRpc.SetMode -> {
                    if (kind.gateInitialReady && s.status == SessionStatus.Starting) {
                        // 初始目标权限设置失败时不能默默以旧权限放行：明确进入 Failed
                        _state.value = s.copy(
                            status = SessionStatus.Failed,
                            applyingSettings = false,
                            errorMessage = "Failed to set initial permission mode '${kind.requestedModeId}': ${msg.message}",
                        )
                    } else {
                        // 保持服务端最后确认的 currentModeId 不变，只追加错误提示
                        _state.value = s.copy(
                            applyingSettings = hasPendingSettingsLocked(),
                            items = s.items + ChatItem.Note("agy-note-${nextItemId.incrementAndGet()}", msg.message, isError = true),
                        )
                    }
                }
                is PendingRpc.SetConfig -> {
                    kind.ack?.complete(false)
                    _state.value = s.copy(
                        applyingSettings = hasPendingSettingsLocked(),
                        items = s.items + ChatItem.Note("agy-note-${nextItemId.incrementAndGet()}", msg.message, isError = true),
                    )
                }
                else -> Unit
            }
        }
    }

    private fun failHandshake(conn: Connection, message: String) {
        synchronized(lock) {
            if (activeGen != conn.gen) return
            replayingHistory = false
            _state.value = _state.value.copy(
                status = SessionStatus.Failed,
                errorMessage = message,
            )
        }
        reapProcess(conn.process)
    }

    private fun handleSessionUpdate(gen: Long, update: AcpSessionUpdate) {
        synchronized(lock) {
            if (activeGen != gen) return
            if (replayingHistory) {
                handleReplayUpdate(update)
                return
            }
            val s = _state.value
            when (update) {
                is AcpSessionUpdate.UserMessageChunk -> {
                    if (update.text.isNotEmpty()) {
                        val (curThinking, curText) = drainLiveBuffersLocked(s)
                        val flushed = flushStreamingIntoItems(s.items, curThinking, curText)
                        _state.value = s.copy(
                            items = flushed + ChatItem.UserText("agy-u-${nextItemId.incrementAndGet()}", update.text),
                            streamingText = "",
                            streamingThinking = "",
                        )
                    }
                }
                is AcpSessionUpdate.AgentMessageChunk -> {
                    if (update.text.isNotEmpty()) {
                        var nextItems = s.items
                        if (liveThinkingBuf.isNotEmpty()) {
                            nextItems = nextItems + ChatItem.Thinking("agy-th-${nextItemId.incrementAndGet()}", liveThinkingBuf.toString())
                            liveThinkingBuf.setLength(0)
                            liveTextBuf.append(update.text)
                            streamDirty = false
                            streamFlushJob?.cancel()
                            streamFlushJob = null
                            _state.value = s.copy(
                                items = nextItems,
                                streamingThinking = "",
                                streamingText = liveTextBuf.toString(),
                            )
                        } else {
                            val wasEmpty = liveTextBuf.isEmpty()
                            liveTextBuf.append(update.text)
                            if (wasEmpty) {
                                _state.value = s.copy(streamingText = liveTextBuf.toString())
                            } else {
                                scheduleStreamFlushLocked(gen)
                            }
                        }
                    }
                }
                is AcpSessionUpdate.AgentThoughtChunk -> {
                    if (update.text.isNotEmpty()) {
                        val wasEmpty = liveThinkingBuf.isEmpty()
                        liveThinkingBuf.append(update.text)
                        if (wasEmpty) {
                            _state.value = s.copy(streamingThinking = liveThinkingBuf.toString())
                        } else {
                            scheduleStreamFlushLocked(gen)
                        }
                    }
                }
                is AcpSessionUpdate.ToolCallEvent -> {
                    val (curThinking, curText) = drainLiveBuffersLocked(s)
                    val flushed = flushStreamingIntoItems(s.items, curThinking, curText)
                    val updatedItems = upsertToolCall(flushed, update)
                    val nextLiveOutput = updateLiveToolOutput(s.liveToolOutput, update)
                    _state.value = s.copy(
                        items = updatedItems,
                        liveToolOutput = nextLiveOutput,
                        streamingText = "",
                        streamingThinking = "",
                    )
                }
                is AcpSessionUpdate.Plan -> {
                    _state.value = s.copy(planMarkdown = formatPlanMarkdown(update.entries))
                }
                is AcpSessionUpdate.AvailableCommands -> {
                    _state.value = s.copy(slashCommands = update.commands)
                }
                is AcpSessionUpdate.Usage -> {
                    _state.value = s.copy(
                        contextUsed = update.used ?: s.contextUsed,
                        contextLimit = update.size ?: s.contextLimit,
                        costAmount = update.costAmount ?: s.costAmount,
                        costCurrency = update.costCurrency ?: s.costCurrency,
                    )
                }
                is AcpSessionUpdate.SessionInfo -> {
                    _state.value = s.copy(title = update.title ?: s.title)
                }
                is AcpSessionUpdate.CurrentMode -> {
                    if (update.modeId.isNotBlank()) {
                        _state.value = s.copy(
                            currentModeId = update.modeId,
                            options = s.options.copy(mode = update.modeId),
                        )
                    }
                }
                is AcpSessionUpdate.ConfigOptions -> {
                    _state.value = applyConfigOptions(s, update.options)
                }
            }
        }
    }

    private fun handleReplayUpdate(update: AcpSessionUpdate) {
        val s = _state.value
        when (update) {
            is AcpSessionUpdate.UserMessageChunk -> {
                val items = s.items.toMutableList()
                flushReplayAgentAndThought(items)
                replayUserBuffer.append(update.text)
                _state.value = s.copy(items = items)
            }
            is AcpSessionUpdate.AgentThoughtChunk -> {
                val items = s.items.toMutableList()
                flushReplayUser(items)
                flushReplayAgent(items)
                replayThoughtBuffer.append(update.text)
                _state.value = s.copy(items = items)
            }
            is AcpSessionUpdate.AgentMessageChunk -> {
                val items = s.items.toMutableList()
                flushReplayUser(items)
                flushReplayThought(items)
                replayAgentBuffer.append(update.text)
                _state.value = s.copy(items = items)
            }
            is AcpSessionUpdate.ToolCallEvent -> {
                val items = s.items.toMutableList()
                flushReplayBuffers(items)
                _state.value = s.copy(items = upsertToolCall(items, update))
            }
            is AcpSessionUpdate.Plan -> {
                _state.value = s.copy(planMarkdown = formatPlanMarkdown(update.entries))
            }
            is AcpSessionUpdate.AvailableCommands -> _state.value = s.copy(slashCommands = update.commands)
            is AcpSessionUpdate.Usage -> _state.value = s.copy(
                contextUsed = update.used ?: s.contextUsed,
                contextLimit = update.size ?: s.contextLimit,
                costAmount = update.costAmount ?: s.costAmount,
                costCurrency = update.costCurrency ?: s.costCurrency,
            )
            is AcpSessionUpdate.SessionInfo -> _state.value = s.copy(title = update.title ?: s.title)
            is AcpSessionUpdate.CurrentMode -> if (update.modeId.isNotBlank()) {
                _state.value = s.copy(currentModeId = update.modeId)
            }
            is AcpSessionUpdate.ConfigOptions -> _state.value = applyConfigOptions(s, update.options)
        }
    }

    private fun formatPlanMarkdown(entries: List<AcpPlanEntry>): String? =
        entries.joinToString("\n") { e ->
            val box = when (e.status.lowercase()) {
                "completed", "done" -> "[x]"
                "in_progress" -> "[-]"
                else -> "[ ]"
            }
            "- $box ${e.content}"
        }.takeIf { it.isNotBlank() }

    private fun flushReplayBuffers(out: MutableList<ChatItem>) {
        flushReplayUser(out)
        flushReplayThought(out)
        flushReplayAgent(out)
    }

    private fun flushReplayAgentAndThought(out: MutableList<ChatItem>) {
        flushReplayThought(out)
        flushReplayAgent(out)
    }

    private fun flushReplayUser(out: MutableList<ChatItem>) {
        if (replayUserBuffer.isNotEmpty()) {
            out += ChatItem.UserText("agy-u-${nextItemId.incrementAndGet()}", replayUserBuffer.toString())
            replayUserBuffer.setLength(0)
        }
    }

    private fun flushReplayThought(out: MutableList<ChatItem>) {
        if (replayThoughtBuffer.isNotEmpty()) {
            out += ChatItem.Thinking("agy-th-${nextItemId.incrementAndGet()}", replayThoughtBuffer.toString())
            replayThoughtBuffer.setLength(0)
        }
    }

    private fun flushReplayAgent(out: MutableList<ChatItem>) {
        if (replayAgentBuffer.isNotEmpty()) {
            out += ChatItem.AssistantText("agy-a-${nextItemId.incrementAndGet()}", replayAgentBuffer.toString())
            replayAgentBuffer.setLength(0)
        }
    }

    private fun flushStreamingIntoItems(
        items: List<ChatItem>,
        thinking: String,
        text: String,
        durationMs: Long? = null,
        finishedAt: Long? = null,
    ): List<ChatItem> = buildList(items.size + 2) {
        addAll(items)
        if (thinking.isNotEmpty()) {
            add(ChatItem.Thinking("agy-th-${nextItemId.incrementAndGet()}", thinking))
        }
        if (text.isNotEmpty()) {
            add(
                ChatItem.AssistantText(
                    id = "agy-a-${nextItemId.incrementAndGet()}",
                    text = text,
                    durationMs = durationMs,
                    finishedAt = finishedAt,
                ),
            )
        }
    }

    private fun scheduleStreamFlushLocked(gen: Long) {
        streamDirty = true
        if (streamFlushJob?.isActive == true) return
        streamFlushJob = scope.launch {
            delay(STREAM_FLUSH_INTERVAL_MS)
            synchronized(lock) {
                if (activeGen != gen || !streamDirty) return@synchronized
                streamDirty = false
                val s = _state.value
                _state.value = s.copy(
                    streamingText = liveTextBuf.toString(),
                    streamingThinking = liveThinkingBuf.toString(),
                )
            }
        }
    }

    private fun drainLiveBuffersLocked(s: State): Pair<String, String> {
        streamDirty = false
        streamFlushJob?.cancel()
        streamFlushJob = null
        val thinking = if (liveThinkingBuf.isNotEmpty()) liveThinkingBuf.toString() else s.streamingThinking
        val text = if (liveTextBuf.isNotEmpty()) liveTextBuf.toString() else s.streamingText
        liveThinkingBuf.setLength(0)
        liveTextBuf.setLength(0)
        return thinking to text
    }

    private fun updateLiveToolOutput(
        current: Map<String, String>,
        ev: AcpSessionUpdate.ToolCallEvent,
    ): Map<String, String> {
        val id = ev.toolCallId
        if (id.isBlank()) return current
        val status = mapToolStatus(ev.status, null)
        return if (status == ChatItem.ToolCall.Status.Running) {
            val raw = ev.textOutput?.takeIf { it.isNotBlank() } ?: return current
            val clipped = if (raw.length > MAX_LIVE_TOOL_OUTPUT_CHARS) raw.takeLast(MAX_LIVE_TOOL_OUTPUT_CHARS) else raw
            current + (id to clipped)
        } else {
            if (id in current) current - id else current
        }
    }

    private fun upsertToolCall(items: List<ChatItem>, ev: AcpSessionUpdate.ToolCallEvent): List<ChatItem> {
        val toolUseId = ev.toolCallId.ifBlank { "agy-tc-${nextItemId.incrementAndGet()}" }
        val existingIdx = items.indexOfLast { it is ChatItem.ToolCall && it.toolUseId == toolUseId }
        val existing = items.getOrNull(existingIdx) as? ChatItem.ToolCall

        val canonicalName = canonicalToolName(ev.name ?: existing?.name, ev.kind, ev.title)
        val mergedInput = mergeToolInput(existing?.input, ev.rawInput, ev.locations, ev.diffs, ev.title, canonicalName)
        val status = mapToolStatus(ev.status, existing?.status)
        if (ev.diffs.isNotEmpty() && !replayingHistory) {
            recordRevertSnapshotsLocked(toolUseId, ev.diffs)
        }
        val diffText = ev.diffs.takeIf { it.isNotEmpty() }
            ?.joinToString("\n") { AntigravityAcpProtocol.formatUnifiedDiff(it) }
            ?: existing?.editDiff
        val resultText = ev.textOutput ?: existing?.result

        val updated = ChatItem.ToolCall(
            id = existing?.id ?: "agy-tool-$toolUseId",
            toolUseId = toolUseId,
            name = canonicalName,
            input = mergedInput,
            status = status,
            result = resultText,
            isError = status == ChatItem.ToolCall.Status.Error,
            editDiff = diffText,
        )
        return if (existingIdx >= 0) {
            items.toMutableList().apply { set(existingIdx, updated) }
        } else {
            items + updated
        }
    }

    private fun applySetup(state: State, setup: AcpSessionSetup): State {
        var next = state.copy(
            tierName = setup.tierName ?: state.tierName,
            modes = setup.availableModes.ifEmpty { state.modes },
            currentModeId = setup.currentModeId?.takeIf { it.isNotBlank() } ?: state.currentModeId,
            models = setup.availableModels.ifEmpty { state.models },
            currentModelId = setup.currentModelId?.takeIf { it.isNotBlank() } ?: state.currentModelId,
        )
        if (setup.configOptions.isNotEmpty()) {
            next = applyConfigOptions(next, setup.configOptions)
        }
        return next
    }

    private fun applyConfigOptions(state: State, options: List<AcpConfigOption>): State {
        var next = state
        for (opt in options) {
            when (opt.id) {
                "model" -> next = next.copy(
                    models = opt.options.ifEmpty { next.models },
                    currentModelId = opt.currentValue ?: next.currentModelId,
                )
                "thought_level" -> next = next.copy(
                    efforts = opt.options.ifEmpty { next.efforts },
                    currentEffortId = opt.currentValue ?: next.currentEffortId,
                )
                "mode" -> next = next.copy(
                    modes = opt.options.ifEmpty { next.modes },
                    currentModeId = opt.currentValue ?: next.currentModeId,
                )
            }
        }
        return next
    }

    private fun applyInitialNonModePreferences(gen: Long, sid: String) {
        val wanted = desiredOnReady
        wanted.model?.takeIf { it.isNotBlank() && it != _state.value.currentModelId }?.let { modelId ->
            val reqId = nextId.incrementAndGet()
            sendRpc(gen, reqId, PendingRpc.SetConfig("model", modelId), AntigravityAcpProtocol.setConfigOptionRequest(reqId, sid, "model", modelId))
        }
        wanted.effort?.takeIf { it.isNotBlank() && it != _state.value.currentEffortId }?.let { effId ->
            val reqId = nextId.incrementAndGet()
            sendRpc(gen, reqId, PendingRpc.SetConfig("thought_level", effId), AntigravityAcpProtocol.setConfigOptionRequest(reqId, sid, "thought_level", effId))
        }
    }

    private fun hasPendingSettingsLocked(): Boolean =
        pendingRpcs.values.any { it is PendingRpc.SetMode || it is PendingRpc.SetConfig }

    private fun sendRpc(gen: Long, id: Long, kind: PendingRpc, payload: String): Boolean = synchronized(lock) {
        val conn = connection
        if (conn == null || activeGen != gen) return false
        pendingRpcs[id.toString()] = kind
        val ok = conn.writeChannel.trySend(payload).isSuccess
        if (!ok) pendingRpcs.remove(id.toString())
        ok
    }

    private fun recordRevertSnapshotsLocked(toolUseId: String, diffs: List<AcpDiff>) {
        val perTool = revertSnapshots.getOrPut(toolUseId) { LinkedHashMap() }
        for (d in diffs) {
            // 跳过超大单文件快照（> 1 MB），避免堆内存飙升
            if ((d.oldText?.length ?: 0) > MAX_SINGLE_SNAPSHOT_CHARS) continue
            if (d.path !in perTool) {
                perTool[d.path] = FileRevertEntry(path = d.path, oldText = d.oldText)
                revertSnapshotChars += (d.oldText?.length ?: 0).toLong()
            }
        }
        // 按最老优先淘汰超出条数或总字符上限的历史快照，防止长会话内存无界增长
        val it = revertSnapshots.entries.iterator()
        while (it.hasNext() && (revertSnapshots.size > MAX_REVERT_SNAPSHOT_TOOLS || revertSnapshotChars > MAX_REVERT_SNAPSHOT_CHARS)) {
            val oldest = it.next()
            if (oldest.key == toolUseId) break
            val freed = oldest.value.values.sumOf { (it.oldText?.length ?: 0).toLong() }
            revertSnapshotChars = (revertSnapshotChars - freed).coerceAtLeast(0L)
            it.remove()
        }
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 45_000L
        private const val STREAM_FLUSH_INTERVAL_MS = 32L
        private const val MAX_LIVE_TOOL_OUTPUT_CHARS = 8_192
        internal const val MAX_REVERT_SNAPSHOT_TOOLS = 40
        internal const val MAX_REVERT_SNAPSHOT_CHARS = 2L * 1024 * 1024
        private const val MAX_SINGLE_SNAPSHOT_CHARS = 512 * 1024

        private fun reapProcess(proc: Process) {
            runCatching { proc.outputStream.close() }
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            runCatching {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) ProcessTreeKill.reap(proc)
            }
        }

        internal fun canonicalToolName(rawName: String?, kind: String?, title: String?): String {
            val lower = rawName?.lowercase().orEmpty()
            return when {
                lower in setOf("run_command", "bash", "execute_command", "shell") || kind == "execute" -> "Bash"
                lower in setOf("edit_file", "replace_file_content", "multi_replace_file_content", "edit") -> "Edit"
                lower in setOf("write_file", "write_to_file", "create_file", "write") -> "Write"
                lower in setOf("read_file", "view_file", "read") || kind == "read" -> "Read"
                lower in setOf("find_by_name", "list_dir", "glob") -> "Glob"
                lower in setOf("grep_search", "grep") || kind == "search" -> "Grep"
                lower in setOf("search_web", "web_search") -> "WebSearch"
                lower in setOf("read_url_content", "web_fetch", "fetch_url") -> "WebFetch"
                lower in setOf("invoke_subagent", "swarm", "run_workflow", "agent", "task") -> "Agent"
                kind == "edit" -> "Edit"
                !rawName.isNullOrBlank() -> rawName
                !title.isNullOrBlank() -> title
                else -> "Tool"
            }
        }

        private fun mapToolStatus(wire: String?, previous: ChatItem.ToolCall.Status?): ChatItem.ToolCall.Status =
            when (wire?.lowercase()) {
                "completed", "done", "succeeded" -> ChatItem.ToolCall.Status.Done
                "failed", "error", "cancelled" -> ChatItem.ToolCall.Status.Error
                "in_progress", "pending", "running" -> ChatItem.ToolCall.Status.Running
                else -> previous ?: ChatItem.ToolCall.Status.Running
            }

        /**
         * 将官方 `agy` 的 PascalCase 工具入参（`CommandLine`/`toolSummary`/`Path`/`StartLine`/`EndLine`/`Content`/`Target`/`Replacement` 等）
         * 归一化为 Min 通用 `ClaudeCodeToolViews` 认识的标准字段，同时保留原始键值。
         */
        internal fun mergeToolInput(
            existing: JsonObject?,
            rawInput: JsonObject?,
            locations: List<String>?,
            diffs: List<AcpDiff>,
            title: String?,
            canonicalName: String = "",
        ): JsonObject {
            val base = rawInput ?: existing ?: JsonObject(emptyMap())
            val pathFromInput = base.str("file_path")
                ?: base.str("Path")
                ?: base.str("TargetFile")
                ?: base.str("AbsolutePath")
                ?: diffs.firstOrNull()?.path
                ?: locations?.firstOrNull()
            return buildJsonObject {
                for ((k, v) in base) put(k, v)
                if ("file_path" !in base && pathFromInput != null) {
                    put("file_path", JsonPrimitive(pathFromInput))
                }
                when (canonicalName) {
                    "Bash" -> {
                        val cmd = base.str("command") ?: base.str("CommandLine")
                        val desc = base.str("description") ?: base.str("toolSummary")
                        if ("command" !in base && cmd != null) put("command", JsonPrimitive(cmd))
                        if ("description" !in base && desc != null) put("description", JsonPrimitive(desc))
                    }
                    "Read" -> {
                        val startLine = base.int("StartLine")
                        val endLine = base.int("EndLine")
                        if ("offset" !in base && startLine != null && startLine > 0) {
                            put("offset", JsonPrimitive(startLine - 1))
                        }
                        if ("limit" !in base && endLine != null && endLine > 0) {
                            val lim = if (startLine != null && startLine > 0) (endLine - startLine + 1).coerceAtLeast(1) else endLine
                            put("limit", JsonPrimitive(lim))
                        }
                    }
                    "Edit" -> {
                        val oldStr = base.str("old_string") ?: base.str("Target") ?: base.str("TargetContent")
                        val newStr = base.str("new_string") ?: base.str("Replacement") ?: base.str("ReplacementContent")
                        if ("old_string" !in base && oldStr != null) put("old_string", JsonPrimitive(oldStr))
                        if ("new_string" !in base && newStr != null) put("new_string", JsonPrimitive(newStr))
                    }
                    "Write" -> {
                        val content = base.str("content") ?: base.str("Content") ?: base.str("CodeContent")
                        if ("content" !in base && content != null) put("content", JsonPrimitive(content))
                    }
                    "Grep", "Glob" -> {
                        val pattern = base.str("pattern") ?: base.str("Query") ?: base.str("Pattern")
                        val searchPath = base.str("path") ?: base.str("SearchPath") ?: base.str("SearchDirectory") ?: base.str("DirectoryPath")
                        if ("pattern" !in base && pattern != null) put("pattern", JsonPrimitive(pattern))
                        if ("path" !in base && searchPath != null) put("path", JsonPrimitive(searchPath))
                    }
                    "WebSearch" -> {
                        val q = base.str("query") ?: base.str("Query")
                        if ("query" !in base && q != null) put("query", JsonPrimitive(q))
                    }
                    "WebFetch" -> {
                        val u = base.str("url") ?: base.str("Url")
                        if ("url" !in base && u != null) put("url", JsonPrimitive(u))
                    }
                    "Agent" -> {
                        val role = base.str("subagent_type") ?: base.str("Role") ?: base.str("name")
                        val desc = base.str("description") ?: base.str("Prompt") ?: base.str("brief")
                        if ("subagent_type" !in base && role != null) put("subagent_type", JsonPrimitive(role))
                        if ("description" !in base && desc != null) put("description", JsonPrimitive(desc.take(120)))
                    }
                }
                if (base.isEmpty() && !title.isNullOrBlank()) {
                    put("description", JsonPrimitive(title))
                }
            }
        }
    }
}
