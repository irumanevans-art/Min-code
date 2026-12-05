package dev.min.code.core.engine.antigravity

import dev.min.code.BuildConfig
import dev.min.code.core.antigravity.AcpMcpServer
import dev.min.code.core.antigravity.AcpSelectChoice
import dev.min.code.core.antigravity.AntigravityConfig
import dev.min.code.core.antigravity.AntigravityProcessLauncher
import dev.min.code.core.antigravity.AntigravityRuntime
import dev.min.code.core.antigravity.AntigravitySessionManager
import dev.min.code.core.claudecode.ClaudeCodeSessionMetaStore
import dev.min.code.core.claudecode.ComposerDraftStore
import dev.min.code.core.claudecode.CwdPath
import dev.min.code.core.engine.AgentEngine
import dev.min.code.core.engine.AgentSession
import dev.min.code.core.engine.CloseReason
import dev.min.code.core.engine.EngineAvailability
import dev.min.code.core.engine.EngineCapabilities
import dev.min.code.core.engine.EngineKind
import dev.min.code.core.engine.LiveSessionSummary
import dev.min.code.core.engine.SessionCatalog
import dev.min.code.core.engine.StartOptions
import dev.min.code.core.engine.toLiveSummary
import dev.min.code.core.rootfs.DEFAULT_CWD
import dev.min.code.core.session.SessionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Antigravity（反重力）会话引擎：实现 [AgentEngine]，支持最多 3 个并发在线会话（`maxConcurrent = 3`）。
 *
 * 并发与所有权不变量：
 * 1. UI 入口与后台 `registry.submit()` 入口共用同一把 [engineMutex] 预留名额并合并同 ID 在途启动任务；
 * 2. 每个 `AntigravitySessionManager` 在启动子进程前即登记到 [inFlightManagers]，协程取消或 `closeAll()` 时立刻回收，绝不留孤儿进程；
 * 3. 每次会话冻结一份不可变 [AntigravityConfig]，显式传入启动器，不依赖共享可变配置。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AntigravityEngine internal constructor(
    private val runtime: AntigravityRuntime?,
    private val scope: CoroutineScope,
    override val availability: StateFlow<EngineAvailability>,
    private val metaStore: ClaudeCodeSessionMetaStore? = null,
    drafts: ComposerDraftStore? = null,
    private val searchFiles: suspend (String, Int) -> List<String> = { _, _ -> emptyList() },
    private val runLocalShell: suspend (cwd: String, command: String) -> String = { _, _ -> "Local shell unavailable" },
    private val prepareConfig: suspend () -> AntigravityConfig = {
        requireNotNull(runtime) { "AntigravityRuntime required" }.prepare()
    },
    private val saveDefaultModel: suspend (String) -> Unit = {},
    private val extraMcpServers: suspend () -> List<AcpMcpServer> = { emptyList() },
    private val restoreGuestFile: suspend (path: String, oldText: String?) -> Boolean = { _, _ -> false },
    private val onSessionReadyMeta: (tierName: String?, models: List<AcpSelectChoice>) -> Unit = { _, _ -> },
    private val knownCwdOf: suspend (String) -> String? = { id ->
        runtime?.knownCwdOf(id) ?: runtime?.listSessions()?.firstOrNull { it.sessionId == id }?.cwd
    },
    private val rememberCwd: (String, String) -> Unit = { id, cwd -> runtime?.rememberCwd(id, cwd) },
    private val managerFactory: (AntigravityConfig) -> AntigravitySessionManager = { cfg ->
        val rt = requireNotNull(runtime) { "AntigravityRuntime required" }
        AntigravitySessionManager(
            clientVersion = BuildConfig.VERSION_NAME,
            processLauncher = AntigravityProcessLauncher { extraArgs -> rt.launchAcpServer(cfg, extraArgs) },
        )
    },
    private val handshakeWaitMs: Long = AntigravitySessionManager.HANDSHAKE_TIMEOUT_MS + 5_000L,
    catalogOverride: SessionCatalog? = null,
) : AgentEngine {

    override val kind: EngineKind = EngineKind.Antigravity
    override val capabilities: EngineCapabilities = EngineCapabilities.Antigravity

    private val engineMutex = Mutex()
    private val sessions = ConcurrentHashMap<String, AntigravitySession>()
    private val sessionsFlow = MutableStateFlow<List<AntigravitySession>>(emptyList())

    /** 正在握手的启动槽位（按 key 去重同 ID 的并发 open；create 使用唯一占位 key）。 */
    private val inFlightOpens = ConcurrentHashMap<String, CompletableDeferred<Result<AgentSession>>>()

    /** 尚在握手中的 manager 所有权表：Stop All / 取消时统一关闭。 */
    private val inFlightManagers = Collections.synchronizedSet(HashSet<AntigravitySessionManager>())

    override val catalog: SessionCatalog = catalogOverride ?: AntigravitySessionCatalog(
        runtime = requireNotNull(runtime) { "AntigravityRuntime required" },
        metaStore = metaStore,
        drafts = drafts,
        isLive = { id -> sessions[id]?.let { !it.isClosed && it.snapshot().status == SessionStatus.Running } == true },
    )

    override val live: StateFlow<List<LiveSessionSummary>> = sessionsFlow
        .flatMapLatest { list ->
            if (list.isEmpty()) flowOf(emptyList())
            else combine(list.map { it.state }) { states ->
                states.mapNotNull { s ->
                    val keepAlive = s.status == SessionStatus.Running || s.status == SessionStatus.Starting
                    if (keepAlive) s.toLiveSummary(keepAlive = true) else null
                }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override fun peek(id: String): AgentSession? = sessions[id]?.takeUnless { it.isClosed }

    private fun activeCountLocked(): Int =
        sessions.values.count { !it.isClosed } + inFlightOpens.size

    override suspend fun create(options: StartOptions): Result<AgentSession> {
        val slotKey = "create:${System.nanoTime()}"
        val deferred = CompletableDeferred<Result<AgentSession>>()
        val allowed = engineMutex.withLock {
            if (activeCountLocked() >= capabilities.maxConcurrent) {
                false
            } else {
                inFlightOpens[slotKey] = deferred
                true
            }
        }
        if (!allowed) {
            return Result.failure(IllegalStateException("Antigravity session cap reached (${capabilities.maxConcurrent})"))
        }

        var manager: AntigravitySessionManager? = null
        return try {
            val frozenConfig = prepareConfig()
            val merged = AntigravitySessionManager.Options(
                cwd = CwdPath.normalize(options.cwd),
                mcpServers = runCatching { extraMcpServers() }.getOrDefault(emptyList()),
                model = options.modelId?.takeIf { it.isNotBlank() } ?: frozenConfig.model.takeIf { it.isNotBlank() },
                effort = options.effortId?.takeIf { it.isNotBlank() } ?: frozenConfig.effort.takeIf { it.isNotBlank() },
                mode = options.modeId?.takeIf { it.isNotBlank() } ?: frozenConfig.mode.takeIf { it.isNotBlank() },
            )
            val mgr = managerFactory(frozenConfig)
            manager = mgr
            inFlightManagers.add(mgr)
            mgr.startNew(merged)

            val ready = waitForReady(mgr)
            val sid = ready.sessionId
            if (ready.status != SessionStatus.Running || sid.isNullOrBlank()) {
                inFlightManagers.remove(mgr)
                mgr.close()
                val err = Result.failure<AgentSession>(
                    IllegalStateException(ready.errorMessage ?: "Antigravity failed to create session"),
                )
                deferred.complete(err)
                return err
            }
            onSessionReadyMeta(ready.tierName, ready.models)
            runtime?.invalidateSessionListCache()
            rememberCwd(sid, merged.cwd)
            val session = buildSession(mgr, sid)
            engineMutex.withLock {
                inFlightManagers.remove(mgr)
                sessions[sid] = session
                inFlightOpens.remove(slotKey)
                publishSessions()
            }
            Result.success<AgentSession>(session).also(deferred::complete)
        } catch (e: CancellationException) {
            manager?.let { inFlightManagers.remove(it); it.close() }
            inFlightOpens.remove(slotKey)
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            manager?.let { inFlightManagers.remove(it); it.close() }
            inFlightOpens.remove(slotKey)
            Result.failure<AgentSession>(e).also(deferred::complete)
        }
    }

    override suspend fun open(id: String): Result<AgentSession> {
        val openKey = "open:$id"
        val joinOrOwn: Pair<Boolean, CompletableDeferred<Result<AgentSession>>> = engineMutex.withLock {
            sessions[id]?.takeUnless { it.isClosed }?.let { existing ->
                return Result.success(existing)
            }
            inFlightOpens[openKey]?.let { existingDeferred ->
                return@withLock false to existingDeferred
            }
            if (activeCountLocked() >= capabilities.maxConcurrent) {
                return Result.failure(IllegalStateException("Antigravity session cap reached (${capabilities.maxConcurrent})"))
            }
            val created = CompletableDeferred<Result<AgentSession>>()
            inFlightOpens[openKey] = created
            true to created
        }
        val (isOwner, deferred) = joinOrOwn
        if (!isOwner) return deferred.await()

        var manager: AntigravitySessionManager? = null
        return try {
            val frozenConfig = prepareConfig()
            val cwd = knownCwdOf(id)?.takeIf { it.isNotBlank() }?.let(CwdPath::normalize) ?: DEFAULT_CWD
            val opts = AntigravitySessionManager.Options(
                cwd = cwd,
                mcpServers = runCatching { extraMcpServers() }.getOrDefault(emptyList()),
                model = frozenConfig.model.takeIf { it.isNotBlank() },
                effort = frozenConfig.effort.takeIf { it.isNotBlank() },
                mode = frozenConfig.mode.takeIf { it.isNotBlank() },
            )
            val mgr = managerFactory(frozenConfig)
            manager = mgr
            inFlightManagers.add(mgr)
            mgr.loadExisting(id, opts, preserveExistingItems = false)

            val ready = waitForReady(mgr)
            if (ready.status != SessionStatus.Running) {
                inFlightManagers.remove(mgr)
                mgr.close()
                val err = Result.failure<AgentSession>(
                    IllegalStateException(ready.errorMessage ?: "Antigravity failed to load session $id"),
                )
                deferred.complete(err)
                return err
            }
            onSessionReadyMeta(ready.tierName, ready.models)
            rememberCwd(id, cwd)
            val session = buildSession(mgr, id)
            engineMutex.withLock {
                inFlightManagers.remove(mgr)
                sessions[id] = session
                inFlightOpens.remove(openKey)
                publishSessions()
            }
            Result.success<AgentSession>(session).also(deferred::complete)
        } catch (e: CancellationException) {
            manager?.let { inFlightManagers.remove(it); it.close() }
            inFlightOpens.remove(openKey)
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            manager?.let { inFlightManagers.remove(it); it.close() }
            inFlightOpens.remove(openKey)
            Result.failure<AgentSession>(e).also(deferred::complete)
        }
    }

    override suspend fun renameSession(id: String, title: String): Boolean {
        val store = metaStore ?: return false
        val trimmed = title.trim()
        store.update(id) { it.copy(title = trimmed.takeIf { t -> t.isNotBlank() }) }
        return true
    }

    override suspend fun closeAll(reason: CloseReason) {
        val toClose: List<AntigravitySession>
        val toReap: List<AntigravitySessionManager>
        val toCancel: List<CompletableDeferred<Result<AgentSession>>>
        engineMutex.withLock {
            toClose = sessions.values.toList()
            sessions.clear()
            toCancel = inFlightOpens.values.toList()
            inFlightOpens.clear()
            synchronized(inFlightManagers) {
                toReap = inFlightManagers.toList()
                inFlightManagers.clear()
            }
            publishSessions()
        }
        toCancel.forEach { it.cancel() }
        toReap.forEach { runCatching { it.close() } }
        toClose.forEach { it.close(reason) }
    }

    private fun buildSession(manager: AntigravitySessionManager, sessionId: String): AntigravitySession {
        val titleFlow: StateFlow<AntigravityMapContext> = metaStore?.items
            ?.map { all -> AntigravityMapContext(titleOverride = all[sessionId]?.title) }
            ?.stateIn(scope, SharingStarted.Eagerly, AntigravityMapContext(titleOverride = metaStore.items.value[sessionId]?.title))
            ?: MutableStateFlow(AntigravityMapContext())

        return AntigravitySession(
            manager = manager,
            sessionId = sessionId,
            parentScope = scope,
            externals = titleFlow,
            metaStore = metaStore,
            searchFiles = searchFiles,
            runLocalShell = runLocalShell,
            saveDefaultModel = saveDefaultModel,
            restoreGuestFile = restoreGuestFile,
            relaunch = { sid, nextOpts ->
                val ok = relaunchManager(manager, sid, nextOpts)
                if (ok) rememberCwd(sid, nextOpts.cwd)
                ok
            },
            onClosed = { sid ->
                sessions.remove(sid)
                publishSessions()
            },
        )
    }

    private suspend fun relaunchManager(
        manager: AntigravitySessionManager,
        sessionId: String,
        options: AntigravitySessionManager.Options,
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching { prepareConfig() }.onFailure { return@withContext false }
        manager.loadExisting(sessionId, options, preserveExistingItems = true)
        waitForReady(manager).status == SessionStatus.Running
    }

    private suspend fun waitForReady(manager: AntigravitySessionManager): AntigravitySessionManager.State =
        withTimeoutOrNull(handshakeWaitMs) {
            manager.state.first { s ->
                (s.status == SessionStatus.Running && !s.sessionId.isNullOrBlank()) ||
                    s.status == SessionStatus.Failed ||
                    s.status == SessionStatus.Closed
            }
        } ?: manager.state.value.copy(
            status = SessionStatus.Failed,
            errorMessage = "Antigravity ACP handshake timed out",
        )

    private fun publishSessions() {
        sessionsFlow.value = sessions.values.filterNot { it.isClosed }
    }
}
