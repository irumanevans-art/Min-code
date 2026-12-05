package dev.min.code.core.antigravity

import android.util.Log
import dev.min.code.BuildConfig
import dev.min.code.core.claudecode.ClaudeCodeManager
import dev.min.code.core.rootfs.CLAUDE_CODE_WORKSPACE_ID
import dev.min.code.core.rootfs.DeviceArch
import dev.min.code.core.rootfs.WorkspaceRepository
import dev.min.code.core.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceShellContext
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/** Antigravity 认证状态分类（展示层按枚举取中英文资源，运行时不硬编码中文给英文界面）。 */
enum class AntigravityAuthStatus {
    UNKNOWN,
    READY,
    API_KEY_MISSING,
    NOT_LOGGED_IN,
    SETTINGS_CORRUPT,
    PROBE_FAILED,
}

/**
 * Antigravity CLI (`agy`) 在共享 Ubuntu rootfs 里的安装、更新、探测与启动器。
 *
 * 关键安全与可靠性不变量：
 * 1. 安装全程在宿主私有临时目录下载、边下边算 SHA-512、纯 Kotlin 直接从已校验归档解出 `agy` 到
 *    `/opt/antigravity/bin/.agy.tmp.<uuid>`，验证权限与 `--version` 后再原子替换，绝不碰 `/workspace`，
 *    任何一步失败都完整保留旧版二进制；
 * 2. 每次调用显式传递不可变 [AntigravityConfig]，彻底消除共享 `launchConfig` 竞态；
 * 3. `settings.json` 稀疏补丁在解析失败时报错并保留原文件，绝不静默清空用户配置；
 * 4. 合并系统 CA 与 Android 信任根到独立文件 `/etc/ssl/certs/min-antigravity-ca.crt` 原子落盘；
 * 5. 所有短命 ACP 探测 / 列表均走 [ShortLivedAcpSession]，带硬超时、取消立即回收与 `nextCursor` 分页。
 */
class AntigravityRuntime(
    private val workspaceRepository: WorkspaceRepository,
    private val proot: ProotShellRunner,
    private val settingsStore: SettingsStore,
    private val bindMounts: () -> List<WorkspaceBindMount> = { emptyList() },
) {
    data class Status(
        val installed: Boolean = false,
        val version: String? = null,
        val authenticated: Boolean = false,
        val authStatus: AntigravityAuthStatus = AntigravityAuthStatus.UNKNOWN,
        val authDetail: String? = null,
        val tierName: String? = null,
        val knownModels: List<AcpSelectChoice> = emptyList(),
        val busy: Boolean = false,
        val progress: Float? = null,
        val detail: String? = null,
        val error: String? = null,
    )

    private val workspaceId = CLAUDE_CODE_WORKSPACE_ID.toString()
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val installMutex = Mutex()
    private val refreshMutex = Mutex()
    private val listMutex = Mutex()
    private val settingsLock = Any()
    private val caLock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    /** CA 证书导出在进程生命周期内只需成功落盘一次（文件仍在即跳过 150+ AndroidCAStore 导出与 fsync）。 */
    @Volatile
    private var caBundleSyncedPath: String? = null

    /** 避免每次回合结束或多次刷抽屉时连续拉起 258 MB `agy` proot 进程：TTL 缓存 + 并发合并。 */
    @Volatile
    private var cachedSessions: List<AcpSessionInfoItem>? = null

    @Volatile
    private var cachedSessionsAtMs: Long = 0L

    /** 缓存列表见过的 `sessionId -> cwd`，避免翻页后按 ID 打开回落到默认目录。 */
    private val knownCwds = ConcurrentHashMap<String, String>()

    fun knownCwdOf(sessionId: String): String? = knownCwds[sessionId]

    fun rememberCwd(sessionId: String, cwd: String) {
        if (sessionId.isNotBlank() && cwd.isNotBlank()) knownCwds[sessionId] = cwd
    }

    /** 显式失效会话列表缓存（创建/删除会话后调用）。 */
    fun invalidateSessionListCache() {
        cachedSessionsAtMs = 0L
    }

    /** 记录从真实 ACP `session/new` / `session/load` 拿到的订阅等级与可用模型列表，供开始面板与连接页直接展示。 */
    fun recordSessionMeta(tierName: String?, models: List<AcpSelectChoice>) {
        val cur = _status.value
        val nextTier = tierName?.takeIf { it.isNotBlank() } ?: cur.tierName
        val nextModels = if (models.isNotEmpty()) models else cur.knownModels
        if (nextTier != cur.tierName || nextModels != cur.knownModels) {
            _status.value = cur.copy(tierName = nextTier, knownModels = nextModels)
        }
    }

    /** 只看二进制是否在盘上，不起 proot。供注册表可用性与启动判定快速查询。 */
    fun isInstalled(): Boolean = File(workspaceRepository.linuxDir(), ANTIGRAVITY_BIN.removePrefix("/")).isFile

    suspend fun currentConfig(): AntigravityConfig = settingsStore.current().antigravity

    /**
     * 刷新安装版本与认证状态。
     * 通过 [refreshMutex] 串行合并并发刷新，并在 Google 账号模式下复用单次 ACP `initialize` 同时获取版本与认证状态，
     * 避免连续拉起两个 258 MB `agy` proot 进程造成卡顿。
     */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val config = settingsStore.current().antigravity
            val installed = isInstalled()
            if (!installed) {
                _status.value = Status(installed = false, authStatus = AntigravityAuthStatus.UNKNOWN)
                return@withLock
            }
            val prev = _status.value
            if (config.authMode.usesApiKey) {
                val version = prev.version ?: fetchCliVersion(config)
                val ready = config.hasApiCredentials()
                _status.value = Status(
                    installed = true,
                    version = version,
                    authenticated = ready,
                    authStatus = if (ready) AntigravityAuthStatus.READY else AntigravityAuthStatus.API_KEY_MISSING,
                    authDetail = null,
                    tierName = null,
                    knownModels = prev.knownModels,
                )
            } else {
                val probe = probeAcpAuth(config)
                val version = probe.agentVersion?.let { "agy $it" } ?: prev.version ?: fetchCliVersion(config)
                _status.value = Status(
                    installed = true,
                    version = version,
                    authenticated = probe.authenticated,
                    authStatus = probe.authStatus,
                    authDetail = probe.detail,
                    tierName = if (probe.authenticated) prev.tierName else null,
                    knownModels = prev.knownModels,
                )
            }
        }
    }

    private suspend fun fetchCliVersion(config: AntigravityConfig): String? = runCatching {
        workspaceRepository.executeCommand(
            id = workspaceId,
            command = "${antigravityUnsetPrefix(config.authMode)}; $ANTIGRAVITY_BIN --version",
            timeoutMillis = VERSION_TIMEOUT_MS,
            env = antigravityEnv(config),
        ).stdout.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
    }.getOrNull()

    /**
     * 准备启动会话所需的环境（返回此次会话应冻结使用的不可变 [AntigravityConfig]）。
     * 会校验二进制存在、原子导出 CA 证书并按严格模式同步 `settings.json`。
     */
    suspend fun prepare(configOverride: AntigravityConfig? = null): AntigravityConfig = withContext(Dispatchers.IO) {
        if (!isInstalled()) {
            throw IllegalStateException("Antigravity CLI is not installed")
        }
        val config = configOverride ?: settingsStore.current().antigravity
        val linux = workspaceRepository.linuxDir()
        ensureCaBundle(linux)
        ensureShellIntegration(linux)
        syncSettingsFile(linux, config).getOrThrow()
        config
    }

    /**
     * 从 Google 官方 release manifest 下载并原子安装/更新 `agy` Linux 原生二进制。
     * 并发点击经 [installMutex] 串行化；全程在宿主私有临时目录完成下载、SHA-512 校验与解压，绝不触碰 `/workspace`。
     */
    suspend fun install(forceUpdate: Boolean = false): Result<String> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            if (!forceUpdate && isInstalled()) {
                refresh()
                return@withLock Result.success(_status.value.version.orEmpty())
            }
            _status.value = _status.value.copy(busy = true, progress = 0.05f, error = null)
            val hostStageDir = createHostPrivateDir("agy-install")
            try {
                val arch = DeviceArch.debianArch
                val manifestUrl = "$ANTIGRAVITY_MANIFEST_BASE/linux_$arch.json"
                val manifestText = httpGetText(manifestUrl)
                val manifest = json.parseToJsonElement(manifestText).jsonObject
                val version = manifest["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: error("Antigravity manifest missing version")
                val downloadUrl = manifest["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: error("Antigravity manifest missing download url")
                val expectedSha512 = manifest["sha512"]?.jsonPrimitive?.contentOrNull?.lowercase()?.takeIf { it.length == 128 }
                    ?: error("Antigravity manifest missing sha512")

                _status.value = _status.value.copy(progress = 0.12f, detail = "agy $version")
                val isTarGz = downloadUrl.contains(".tar.gz", ignoreCase = true)
                val archiveFile = File(hostStageDir, if (isTarGz) "agy.tar.gz" else "agy")
                val actualSha512 = downloadWithSha512(downloadUrl, archiveFile) { frac ->
                    _status.value = _status.value.copy(progress = 0.12f + frac * 0.68f)
                }

                _status.value = _status.value.copy(progress = 0.85f)
                val linux = workspaceRepository.linuxDir()
                val binDir = File(linux, "opt/antigravity/bin")
                val installedVersion = installVerifiedArchive(
                    archiveFile = archiveFile,
                    actualSha512 = actualSha512,
                    expectedSha512 = expectedSha512,
                    binDir = binDir,
                    isTarGz = isTarGz,
                    probeCandidate = { candidateName ->
                        val guestCandidate = "/opt/antigravity/bin/$candidateName"
                        val probeRes = workspaceRepository.executeCommand(
                            id = workspaceId,
                            command = "$guestCandidate --version",
                            timeoutMillis = VERSION_TIMEOUT_MS,
                            env = antigravityEnv(AntigravityConfig()),
                        )
                        if (probeRes.exitCode == 0) {
                            Result.success(probeRes.stdout.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: version)
                        } else {
                            Result.failure(
                                IllegalStateException(
                                    "agy binary probe failed (exit=${probeRes.exitCode}): ${probeRes.stderr.take(200)}",
                                ),
                            )
                        }
                    },
                )
                ensureCaBundle(linux)
                ensureShellIntegration(linux)
                _status.value = _status.value.copy(busy = false, progress = 1f, detail = null, error = null)
                refresh()
                Result.success(installedVersion)
            } catch (e: CancellationException) {
                _status.value = _status.value.copy(busy = false, progress = null)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Antigravity install failed", e)
                _status.value = _status.value.copy(
                    busy = false,
                    progress = null,
                    error = e.message ?: "Install failed",
                )
                Result.failure(e)
            } finally {
                hostStageDir.deleteRecursively()
            }
        }
    }

    /**
     * 启动一个长驻或短命的 `agy acp --stdio` proot 子进程。
     * 调用方必须显式传入本次不可变的 [config]（不再依赖共享可变字段）。
     */
    fun launchAcpServer(
        config: AntigravityConfig,
        extraArgs: List<String> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        extraBindMounts: List<WorkspaceBindMount> = emptyList(),
    ): Process {
        val args = buildList {
            add("acp")
            add("--stdio")
            addAll(extraArgs)
        }.joinToString(" ") { ClaudeCodeManager.shellQuote(it) }
        val command = "${antigravityUnsetPrefix(config.authMode)}; exec $ANTIGRAVITY_BIN $args"
        val env = antigravityEnv(config, extra = extraEnv)
        return launchProotProcess(command, env, extraBindMounts)
    }

    /** 启动交互式终端验证码登录 `agy acp --login`（强制 Google 账号环境，屏蔽所有 API Key）。 */
    fun launchTerminalLogin(
        extraEnv: Map<String, String> = emptyMap(),
        extraBindMounts: List<WorkspaceBindMount> = emptyList(),
    ): Process {
        val oauthConfig = AntigravityConfig(authMode = AntigravityAuthMode.GOOGLE_ACCOUNT)
        val command = "${antigravityUnsetPrefix(oauthConfig.authMode)}; exec $ANTIGRAVITY_BIN acp --login"
        val env = antigravityEnv(oauthConfig, extra = extraEnv)
        return launchProotProcess(command, env, extraBindMounts)
    }

    private fun launchProotProcess(
        command: String,
        env: Map<String, String>,
        extraBindMounts: List<WorkspaceBindMount>,
    ): Process {
        val workspace = workspaceRepository.workspace.value
        return requireNotNull(
            proot.launch(
                WorkspaceShellContext(
                    root = workspace.root,
                    command = command,
                    cwd = "",
                    filesDir = workspaceRepository.filesDir(),
                    linuxDir = workspaceRepository.linuxDir(),
                    tempDir = File(workspaceRepository.workspaceDir(), "tmp"),
                    workingDir = workspaceRepository.filesDir(),
                    timeoutMillis = Long.MAX_VALUE,
                    env = env,
                    bindMounts = bindMounts() + extraBindMounts,
                ),
            ),
        ) { "Unable to launch Antigravity CLI process" }
    }

    /**
     * 通过短命 `agy acp --stdio` 分页拉取全部已保存会话（跟踪 `nextCursor`，防重复游标死循环）。
     * 内置 [SESSION_LIST_CACHE_TTL_MS] TTL 缓存与 [listMutex] 并发合并，避免每轮结束重复拉起 258 MB proot 进程。
     */
    suspend fun listSessions(forceRefresh: Boolean = false): List<AcpSessionInfoItem> = withContext(Dispatchers.IO) {
        if (!isInstalled()) return@withContext emptyList()
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedSessions?.takeIf { now - cachedSessionsAtMs < SESSION_LIST_CACHE_TTL_MS }?.let { return@withContext it }
        }
        listMutex.withLock {
            val insideNow = System.currentTimeMillis()
            if (!forceRefresh) {
                cachedSessions?.takeIf { insideNow - cachedSessionsAtMs < SESSION_LIST_CACHE_TTL_MS }?.let { return@withLock it }
            }
            val config = runCatching { prepare() }.getOrElse { return@withLock cachedSessions.orEmpty() }
            val fetched = runCatching {
                ShortLivedAcpSession.run(
                    timeoutMs = LIST_TIMEOUT_MS,
                    clientVersion = BuildConfig.VERSION_NAME,
                    launch = { launchAcpServer(config) },
                ) { acp ->
                    acp.initialize().getOrThrow()
                    val all = mutableListOf<AcpSessionInfoItem>()
                    val seenIds = HashSet<String>()
                    val seenCursors = HashSet<String>()
                    var cursor: String? = null
                    repeat(MAX_LIST_PAGES) {
                        val pageResp = acp.call { id -> AntigravityAcpProtocol.sessionListRequest(id, cursor = cursor) }
                            as? AcpIncoming.RpcResult ?: return@run all
                        val page = AntigravityAcpProtocol.parseSessionListPage(pageResp.result)
                        for (item in page.sessions) {
                            if (seenIds.add(item.sessionId)) {
                                all += item
                                rememberCwd(item.sessionId, item.cwd)
                            }
                        }
                        val next = page.nextCursor
                        if (next == null || !seenCursors.add(next)) return@run all
                        cursor = next
                    }
                    all
                }
            }.getOrNull()
            if (fetched != null) {
                cachedSessions = fetched
                cachedSessionsAtMs = System.currentTimeMillis()
                fetched
            } else {
                cachedSessions.orEmpty()
            }
        }
    }

    /** 删除一条已保存的 Antigravity 会话（调用官方 `agy conversations clean <id> --yes`）。 */
    suspend fun deleteSession(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        if (!isInstalled()) return@withContext false
        val config = settingsStore.current().antigravity
        val quoted = ClaudeCodeManager.shellQuote(sessionId)
        val res = workspaceRepository.executeCommand(
            id = workspaceId,
            command = "${antigravityUnsetPrefix(config.authMode)}; $ANTIGRAVITY_BIN conversations clean $quoted --yes",
            timeoutMillis = 30_000L,
            env = antigravityEnv(config),
        )
        if (res.exitCode == 0) {
            knownCwds.remove(sessionId)
            cachedSessions = cachedSessions?.filterNot { it.sessionId == sessionId }
            invalidateSessionListCache()
            true
        } else {
            false
        }
    }

    /** 在宿主私有目录（`filesDir` 同级目录，agent 不可访问）下创建本次独占临时目录。 */
    internal fun createHostPrivateDir(prefix: String): File {
        val base = workspaceRepository.filesDir().parentFile ?: workspaceRepository.filesDir()
        val dir = File(base, ".min-$prefix-${UUID.randomUUID()}")
        dir.mkdirs()
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
        return dir
    }

    private data class AcpAuthProbeResult(
        val authenticated: Boolean,
        val authStatus: AntigravityAuthStatus,
        val detail: String?,
        val agentVersion: String? = null,
    )

    private suspend fun probeAcpAuth(config: AntigravityConfig): AcpAuthProbeResult {
        val linux = workspaceRepository.linuxDir()
        ensureCaBundle(linux)
        val syncRes = syncSettingsFile(linux, config)
        if (syncRes.isFailure) {
            return AcpAuthProbeResult(false, AntigravityAuthStatus.SETTINGS_CORRUPT, syncRes.exceptionOrNull()?.message)
        }
        return try {
            ShortLivedAcpSession.run(
                timeoutMs = PROBE_TIMEOUT_MS,
                clientVersion = BuildConfig.VERSION_NAME,
                launch = { launchAcpServer(config) },
            ) { acp ->
                val init = acp.initialize()
                if (init.isFailure) {
                    return@run AcpAuthProbeResult(false, AntigravityAuthStatus.PROBE_FAILED, init.exceptionOrNull()?.message)
                }
                val ver = init.getOrNull()?.agentVersion
                when (val resp = acp.call { id -> AntigravityAcpProtocol.sessionListRequest(id) }) {
                    is AcpIncoming.RpcResult -> {
                        // 顺带复用这次 session/list 结果刷新会话缓存，免得抽屉再拉一遍进程
                        val page = AntigravityAcpProtocol.parseSessionListPage(resp.result)
                        if (page.nextCursor == null) {
                            page.sessions.forEach { rememberCwd(it.sessionId, it.cwd) }
                            cachedSessions = page.sessions
                            cachedSessionsAtMs = System.currentTimeMillis()
                        }
                        AcpAuthProbeResult(true, AntigravityAuthStatus.READY, null, ver)
                    }
                    is AcpIncoming.RpcError -> {
                        if (resp.code == AntigravityAcpProtocol.ERROR_AUTH_REQUIRED) {
                            AcpAuthProbeResult(false, AntigravityAuthStatus.NOT_LOGGED_IN, null, ver)
                        } else {
                            AcpAuthProbeResult(false, AntigravityAuthStatus.PROBE_FAILED, resp.message, ver)
                        }
                    }
                    else -> AcpAuthProbeResult(false, AntigravityAuthStatus.PROBE_FAILED, acp.stderrSummary().takeIf { it.isNotBlank() }, ver)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AcpAuthProbeResult(false, AntigravityAuthStatus.PROBE_FAILED, e.message)
        }
    }

    internal fun syncSettingsFile(linuxDir: File, config: AntigravityConfig): Result<Unit> = synchronized(settingsLock) {
        val settingsFile = File(linuxDir, ANTIGRAVITY_SETTINGS_REL)
        val existing = if (!settingsFile.exists()) {
            null
        } else {
            runCatching { settingsFile.readText(Charsets.UTF_8) }
                .getOrElse { return@synchronized Result.failure(IllegalStateException("Failed to read settings.json: ${it.message}", it)) }
        }
        val patched = patchAntigravitySettingsJsonStrict(existing, config.authMode)
            .getOrElse { return@synchronized Result.failure(it) }
        runCatching {
            settingsFile.parentFile?.mkdirs()
            atomicWriteText(settingsFile, patched)
        }
    }

    /**
     * 让交互终端和 `!` shell 也能直接敲 `agy`：
     * 1. 写入 `/etc/profile.d/antigravity.sh` 把 `/opt/antigravity/bin` 加入登录 shell 的 `PATH`；
     * 2. 维护 `/usr/local/bin/agy -> /opt/antigravity/bin/agy` 软链（已有用户自装文件时不覆盖）。
     */
    internal fun ensureShellIntegration(linuxDir: File) {
        runCatching {
            val profileScript = File(linuxDir, "etc/profile.d/antigravity.sh")
            val content = "# Managed by Min\nexport PATH=\"/opt/antigravity/bin:\$PATH\"\n"
            val existing = profileScript.takeIf { it.isFile }?.readText(Charsets.UTF_8)
            if (existing != content) {
                atomicWriteText(profileScript, content)
                profileScript.setReadable(true, false)
            }
        }
        runCatching {
            val binDir = File(linuxDir, "usr/local/bin").apply { mkdirs() }
            val link = File(binDir, "agy").toPath()
            val target = java.nio.file.Paths.get(ANTIGRAVITY_BIN)
            if (Files.isSymbolicLink(link)) {
                if (Files.readSymbolicLink(link) != target) {
                    Files.deleteIfExists(link)
                    Files.createSymbolicLink(link, target)
                }
            } else if (!Files.exists(link)) {
                Files.createSymbolicLink(link, target)
            }
        }
    }

    /**
     * 合并 Ubuntu 系统 CA（若有）与 Android 信任根（`AndroidCAStore`）到专用文件 `/etc/ssl/certs/min-antigravity-ca.crt`，
     * 原子写入，避免系统自带 bundle 掩盖 Android 企业根证书或半截写入残留。
     */
    internal fun ensureCaBundle(linuxDir: File, force: Boolean = false): Boolean = synchronized(caLock) {
        val target = File(linuxDir, ANTIGRAVITY_CA_BUNDLE.removePrefix("/"))
        val targetPath = target.absolutePath
        if (!force && caBundleSyncedPath == targetPath && target.isFile && target.length() > 0L) {
            return@synchronized true
        }
        val androidPems = runCatching { exportAndroidCaPems() }.getOrDefault(emptyList())
        val systemBundle = File(linuxDir, "etc/ssl/certs/ca-certificates.crt")
            .takeIf { it.isFile && it.length() > 0L }
            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            .orEmpty()
        val combined = buildString {
            if (systemBundle.isNotBlank()) {
                append(systemBundle.trimEnd())
                append('\n')
            }
            for (pem in androidPems) {
                append(pem)
            }
        }
        if (combined.isBlank()) return@synchronized target.isFile && target.length() > 0L
        runCatching {
            target.parentFile?.mkdirs()
            atomicWriteText(target, combined)
            caBundleSyncedPath = targetPath
            true
        }.getOrDefault(false)
    }

    private fun exportAndroidCaPems(): List<String> {
        val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val encoder = Base64.getMimeEncoder(64, "\n".toByteArray())
        val out = mutableListOf<String>()
        val aliases = ks.aliases()
        while (aliases.hasMoreElements()) {
            val cert = ks.getCertificate(aliases.nextElement()) as? X509Certificate ?: continue
            val pem = buildString {
                append("-----BEGIN CERTIFICATE-----\n")
                append(encoder.encodeToString(cert.encoded))
                append("\n-----END CERTIFICATE-----\n")
            }
            out += pem
        }
        return out
    }

    private fun httpGetText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Min/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code fetching $urlStr")
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadWithSha512(urlStr: String, target: File, onProgress: (Float) -> Unit): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Min/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code downloading agy")
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-512")
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        if (total > 0) onProgress((downloaded.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
            if (total > 0 && downloaded != total) {
                error("Incomplete download: got $downloaded of $total bytes")
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "AntigravityRuntime"
        private const val VERSION_TIMEOUT_MS = 30_000L
        private const val PROBE_TIMEOUT_MS = 20_000L
        private const val LIST_TIMEOUT_MS = 20_000L
        private const val SESSION_LIST_CACHE_TTL_MS = 30_000L
        private const val MAX_LIST_PAGES = 20
        private const val MAX_BINARY_BYTES = 1024L * 1024 * 1024

        internal fun atomicWriteText(target: File, content: String) {
            val parent = target.parentFile ?: error("Missing parent directory for $target")
            parent.mkdirs()
            val tmp = File(parent, ".${target.name}.tmp.${UUID.randomUUID()}")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.fd.sync()
                }
                moveAtomically(tmp, target)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

        internal fun moveAtomically(src: File, dst: File) {
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /**
         * 校验已下载的宿主私有归档并原子安装到 [binDir]/agy：
         * 1. 核对 SHA-512；
         * 2. 纯 Kotlin 流式解压出 `agy` 二进制到同目录临时文件 `.agy.tmp.<uuid>`；
         * 3. 设置 `0755` 可执行权限；
         * 4. 调用 [probeCandidate] 验证可执行性与架构匹配；
         * 5. 全部成功后才原子覆盖 `agy`，任何一步失败都清理临时文件并完整保留旧版。
         */
        internal suspend fun installVerifiedArchive(
            archiveFile: File,
            actualSha512: String,
            expectedSha512: String,
            binDir: File,
            isTarGz: Boolean = true,
            probeCandidate: suspend (candidateFileName: String) -> Result<String>,
        ): String {
            if (!actualSha512.equals(expectedSha512, ignoreCase = true)) {
                error("Antigravity SHA-512 mismatch")
            }
            binDir.mkdirs()
            val candidateName = ".agy.tmp.${UUID.randomUUID()}"
            val candidate = File(binDir, candidateName)
            try {
                if (isTarGz) {
                    extractAgyBinaryFromTarGz(archiveFile, candidate)
                } else {
                    if (archiveFile.length() <= 0L || archiveFile.length() > MAX_BINARY_BYTES) {
                        error("Invalid agy binary size: ${archiveFile.length()}")
                    }
                    FileInputStream(archiveFile).use { input ->
                        FileOutputStream(candidate).use { out ->
                            input.copyTo(out, 64 * 1024)
                            out.fd.sync()
                        }
                    }
                }
                if (!candidate.setReadable(true, false) || !candidate.setExecutable(true, false)) {
                    error("Failed to set executable permissions on agy binary")
                }
                val verifiedVersion = probeCandidate(candidateName).getOrThrow()
                moveAtomically(candidate, File(binDir, "agy"))
                return verifiedVersion
            } finally {
                if (candidate.exists()) candidate.delete()
            }
        }

        /**
         * 从已校验的 `.tar.gz` 归档中提取官方二进制（Google 官方包内名为 `antigravity`，兼容 `agy`）到 [dest]。
         * 纯流式读取，不信任归档中的相对/绝对路径，也不往外部解压无关文件。
         */
        internal fun extractAgyBinaryFromTarGz(archiveFile: File, dest: File) {
            val foundNames = mutableListOf<String>()
            GZIPInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { tar ->
                val header = ByteArray(512)
                var nextLongName: String? = null
                while (true) {
                    val read = readFullyOrEof(tar, header)
                    if (read == 0 || header.all { it == 0.toByte() }) break
                    if (read < 512) throw EOFException("Truncated tar header")

                    val rawName = parseTarString(header, 0, 100)
                    val prefix = parseTarString(header, 345, 155)
                    val sizeStr = parseTarString(header, 124, 12).trim()
                    val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLong(8)
                    val typeFlag = header[156].toInt().toChar()

                    val fullName = nextLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                    nextLongName = null

                    if (typeFlag == 'L') {
                        val nameBytes = readExactBytes(tar, size.toInt())
                        nextLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000')
                        skipTarPadding(tar, size)
                        continue
                    }

                    val isRegular = typeFlag == '0' || typeFlag == '\u0000'
                    val baseName = fullName.substringAfterLast('/')
                    if (isRegular && foundNames.size < 10) foundNames += fullName
                    if (isRegular && (baseName == "antigravity" || baseName == "agy") && size > 0L) {
                        if (size > MAX_BINARY_BYTES) error("agy binary exceeds size limit: $size")
                        FileOutputStream(dest).use { out ->
                            copyExact(tar, out, size)
                            out.fd.sync()
                        }
                        return
                    }
                    skipExact(tar, size)
                    skipTarPadding(tar, size)
                }
            }
            error("Archive does not contain antigravity/agy binary (entries=${foundNames.joinToString()})")
        }

        private fun parseTarString(buf: ByteArray, offset: Int, len: Int): String {
            var end = offset
            val limit = offset + len
            while (end < limit && buf[end] != 0.toByte()) end++
            return String(buf, offset, end - offset, Charsets.UTF_8)
        }

        private fun readFullyOrEof(input: InputStream, buf: ByteArray): Int {
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n < 0) return total
                total += n
            }
            return total
        }

        private fun readExactBytes(input: InputStream, size: Int): ByteArray {
            val out = ByteArray(size)
            val got = readFullyOrEof(input, out)
            if (got != size) throw EOFException("Unexpected EOF in tar entry")
            return out
        }

        private fun copyExact(input: InputStream, out: FileOutputStream, size: Long) {
            val buf = ByteArray(64 * 1024)
            var remaining = size
            while (remaining > 0L) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) throw EOFException("Truncated tar entry payload")
                out.write(buf, 0, n)
                remaining -= n
            }
        }

        private fun skipExact(input: InputStream, size: Long) {
            val buf = ByteArray(8 * 1024)
            var remaining = size
            while (remaining > 0L) {
                val n = input.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                if (n < 0) throw EOFException("Truncated tar entry payload")
                remaining -= n
            }
        }

        private fun skipTarPadding(input: InputStream, size: Long) {
            val rem = (size % 512L).toInt()
            if (rem != 0) skipExact(input, (512 - rem).toLong())
        }
    }
}
