package dev.min.code.core.antigravity

import android.util.Log
import dev.min.code.BuildConfig
import dev.min.code.core.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.workspace.ProcessTreeKill
import me.rerere.workspace.WorkspaceBindMount
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Antigravity Google 账号登录状态机。 */
sealed interface AntigravityLoginState {
    data object Idle : AntigravityLoginState
    data object Starting : AntigravityLoginState

    /** 浏览器 OAuth 回调模式：已拿到官方 Google 授权页，等用户在外部浏览器完成登录。 */
    data class Browser(val url: String) : AntigravityLoginState

    /** 验证码模式（`agy acp --login`）：用户在外部浏览器完成授权后，把页面显示的一次性验证码粘回这里。 */
    data class CodeEntry(val url: String, val submitting: Boolean = false) : AntigravityLoginState

    data object Verifying : AntigravityLoginState
    data object Done : AntigravityLoginState
    data class Failed(val reason: AntigravityLoginFailure, val detail: String? = null) : AntigravityLoginState
}

enum class AntigravityLoginFailure {
    CLI_MISSING,
    NO_URL,
    TIMEOUT,
    NOT_LOGGED_IN,
    ERROR,
}

/**
 * Antigravity Google 账号登录 / 登出控制器（单例）。
 *
 * 严格安全边界与生命周期隔离：
 * 1. Min 绝不解析、保存、转发 Google 订阅凭证；
 * 2. 浏览器登录桥使用**宿主私有、每次独占**的临时目录（`0700`）+ 只读脚本（`0555`）bind-mount 到本次子进程，
 *    脚本把 URL 加上 128-bit 随机 nonce 打到该子进程自己的 `stderr` 管道，宿主**不读任何 guest 写入的文件**，
 *    从根源杜绝符号链接劫持与跨进程伪造 URL；
 * 3. 每次登录封装成独立 [LoginAttempt]，切换方式或取消时先回收旧尝试再启新尝试，旧任务绝不覆盖新状态或新 writer；
 * 4. 验证码模式按完整行缓冲后再匹配 URL（防止跨 chunk 截断 query string），校验 CLI 退出码为 0 并完成 ACP 探活后才提交认证模式。
 */
class AntigravityAuth(
    private val runtime: AntigravityRuntime? = null,
    private val settingsStore: SettingsStore,
    private val scope: CoroutineScope,
    private val browserProcessLauncher: (
        config: AntigravityConfig,
        extraEnv: Map<String, String>,
        extraBindMounts: List<WorkspaceBindMount>,
    ) -> Process = { cfg, env, mounts ->
        requireNotNull(runtime) { "AntigravityRuntime required" }
            .launchAcpServer(config = cfg, extraEnv = env, extraBindMounts = mounts)
    },
    private val codeProcessLauncher: (
        extraEnv: Map<String, String>,
        extraBindMounts: List<WorkspaceBindMount>,
    ) -> Process = { env, mounts ->
        requireNotNull(runtime) { "AntigravityRuntime required" }
            .launchTerminalLogin(extraEnv = env, extraBindMounts = mounts)
    },
    private val verifyAuth: suspend (AntigravityConfig) -> Boolean = {
        val rt = requireNotNull(runtime) { "AntigravityRuntime required" }
        rt.refresh()
        rt.status.value.authenticated
    },
    private val createBridgeDir: () -> File = {
        requireNotNull(runtime) { "AntigravityRuntime required" }.createHostPrivateDir("agy-auth")
    },
    private val isCliInstalled: () -> Boolean = {
        requireNotNull(runtime) { "AntigravityRuntime required" }.isInstalled()
    },
    private val prepareConfig: suspend (AntigravityConfig) -> AntigravityConfig = { cfg ->
        requireNotNull(runtime) { "AntigravityRuntime required" }.prepare(cfg)
    },
) {
    private val _login = MutableStateFlow<AntigravityLoginState>(AntigravityLoginState.Idle)
    val login: StateFlow<AntigravityLoginState> = _login.asStateFlow()

    val active: StateFlow<Boolean> = _login.map { state ->
        state is AntigravityLoginState.Starting ||
            state is AntigravityLoginState.Browser ||
            state is AntigravityLoginState.CodeEntry ||
            state is AntigravityLoginState.Verifying
    }.stateIn(scope, SharingStarted.Eagerly, false)

    private val attemptSeq = AtomicLong(0)
    private val attemptLock = Any()

    @Volatile
    private var currentAttempt: LoginAttempt? = null

    private class LoginAttempt(
        val id: Long,
        val bridgeDir: File?,
    ) {
        val cancelled = AtomicBoolean(false)
        private val procLock = Any()
        var job: Job? = null
        private var process: Process? = null
        private var codeWriter: BufferedWriter? = null

        /** 登记子进程；若在创建期间已被取消则立刻回收并返回 false。 */
        fun attachProcess(proc: Process, withCodeWriter: Boolean = false): Boolean {
            val shouldKill = synchronized(procLock) {
                if (cancelled.get()) {
                    true
                } else {
                    process = proc
                    if (withCodeWriter) {
                        codeWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
                    }
                    false
                }
            }
            if (shouldKill) {
                reapProcess(proc)
                return false
            }
            return true
        }

        fun writeCode(code: String): Boolean {
            val w = synchronized(procLock) { if (cancelled.get()) null else codeWriter } ?: return false
            return runCatching {
                w.write(code)
                w.newLine()
                w.flush()
                true
            }.getOrDefault(false)
        }

        fun cancelAndReap() {
            cancelled.set(true)
            val proc: Process?
            val w: BufferedWriter?
            synchronized(procLock) {
                proc = process
                process = null
                w = codeWriter
                codeWriter = null
            }
            runCatching { w?.close() }
            if (proc != null) reapProcess(proc)
            job?.cancel()
        }

        fun cleanup() {
            val proc: Process?
            val w: BufferedWriter?
            synchronized(procLock) {
                proc = process
                process = null
                w = codeWriter
                codeWriter = null
            }
            runCatching { w?.close() }
            if (proc != null) reapProcess(proc)
            runCatching { bridgeDir?.deleteRecursively() }
        }
    }

    /** 浏览器 OAuth 回调登录（个人 Google 账号 / Gemini Enterprise）。 */
    fun startBrowserLogin(enterprise: Boolean = false) {
        val targetMode = if (enterprise) AntigravityAuthMode.GOOGLE_ENTERPRISE else AntigravityAuthMode.GOOGLE_ACCOUNT
        launchExclusiveAttempt(needsBridge = true) { attempt ->
            if (!isCliInstalled()) {
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.CLI_MISSING))
                return@launchExclusiveAttempt
            }
            val targetConfig = settingsStore.current().antigravity.copy(authMode = targetMode)
            val prepared = runCatching { prepareConfig(targetConfig) }.getOrElse { err ->
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.ERROR, err.message))
                return@launchExclusiveAttempt
            }

            val nonce = randomNonceHex()
            val prefix = "MIN_AGY_AUTH_$nonce="
            val bridgeDir = attempt.bridgeDir ?: error("Missing bridge directory")
            val (guestDir, guestScript, mount) = writeReadOnlyBridgeDir(bridgeDir, nonce)

            val urlReceived = AtomicBoolean(false)
            val urlGuardJob = scope.launch(Dispatchers.IO) {
                delay(URL_TIMEOUT_MS)
                if (!urlReceived.get() && !attempt.cancelled.get()) {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.NO_URL))
                    attempt.cancelAndReap()
                }
            }

            try {
                val authRes = ShortLivedAcpSession.run(
                    timeoutMs = LOGIN_TIMEOUT_MS,
                    clientVersion = BuildConfig.VERSION_NAME,
                    launch = {
                        val proc = browserProcessLauncher(
                            prepared,
                            mapOf(
                                "BROWSER" to guestScript,
                                "PATH" to "$guestDir:$ANTIGRAVITY_PATH",
                                "DISPLAY" to ":0",
                            ),
                            listOf(mount),
                        )
                        if (!attempt.attachProcess(proc)) throw CancellationException("Login attempt cancelled")
                        proc
                    },
                    onStderrLine = { line ->
                        if (line.startsWith(prefix)) {
                            val rawUrl = line.removePrefix(prefix).trim()
                            if (isGoogleAuthorizeUrl(rawUrl) && urlReceived.compareAndSet(false, true)) {
                                setStateIfCurrent(attempt, AntigravityLoginState.Browser(rawUrl))
                            }
                        }
                    },
                ) { acp ->
                    acp.initialize().getOrThrow()
                    acp.call { id -> AntigravityAcpProtocol.authenticateRequest(id, targetMode.acpMethodId) }.toResult()
                }

                if (attempt.cancelled.get()) return@launchExclusiveAttempt
                if (authRes.isFailure) {
                    val err = authRes.exceptionOrNull()
                    val msg = err?.message.orEmpty()
                    // 若当前环境仍被 agy 判为无图形浏览器（且为个人账号），自动无感切到官方验证码登录
                    if (!enterprise && !urlReceived.get() && msg.contains("No browser is available", ignoreCase = true)) {
                        urlGuardJob.cancel()
                        startCodeLogin()
                        return@launchExclusiveAttempt
                    }
                    val reason = if (err is AcpTimeoutException) AntigravityLoginFailure.TIMEOUT else AntigravityLoginFailure.ERROR
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(reason, err?.message))
                    return@launchExclusiveAttempt
                }

                setStateIfCurrent(attempt, AntigravityLoginState.Verifying)
                // 仅在探活验证通过后再提交认证模式，失败绝不写脏配置
                if (verifyAuth(prepared)) {
                    settingsStore.updateAntigravity { it.copy(authMode = targetMode) }
                    setStateIfCurrent(attempt, AntigravityLoginState.Done)
                } else {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.NOT_LOGGED_IN))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AcpTimeoutException) {
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.TIMEOUT))
            } catch (e: Exception) {
                Log.w(TAG, "Antigravity browser login failed", e)
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.ERROR, e.message))
            } finally {
                urlGuardJob.cancel()
            }
        }
    }

    /**
     * 备选无回调验证码登录（`agy acp --login`，仅用于个人 Google 账号）。
     * 按完整换行缓冲输出后再解析 URL，杜绝跨 chunk 截断查询串。
     */
    fun startCodeLogin() {
        val targetMode = AntigravityAuthMode.GOOGLE_ACCOUNT
        launchExclusiveAttempt(needsBridge = true) { attempt ->
            if (!isCliInstalled()) {
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.CLI_MISSING))
                return@launchExclusiveAttempt
            }
            val targetConfig = settingsStore.current().antigravity.copy(authMode = targetMode)
            val prepared = runCatching { prepareConfig(targetConfig) }.getOrElse { err ->
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.ERROR, err.message))
                return@launchExclusiveAttempt
            }

            // 用只读空操作替身盖住 xdg-open / BROWSER，避免 agy acp --login 顺手触发全局 GuestBrowserBridge 重复弹窗
            val bridgeDir = attempt.bridgeDir ?: error("Missing bridge directory")
            val (guestDir, guestNoop, mount) = writeReadOnlyNoopBrowserDir(bridgeDir, randomNonceHex())

            val proc = try {
                codeProcessLauncher(
                    mapOf(
                        "BROWSER" to guestNoop,
                        "PATH" to "$guestDir:$ANTIGRAVITY_PATH",
                    ),
                    listOf(mount),
                )
            } catch (e: Exception) {
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.ERROR, e.message))
                return@launchExclusiveAttempt
            }
            if (!attempt.attachProcess(proc, withCodeWriter = true)) return@launchExclusiveAttempt

            val urlFound = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val lastOutputDetail = AtomicReference<String?>(null)
            val urlTimer = scope.launch(Dispatchers.IO) {
                delay(URL_TIMEOUT_MS)
                if (!urlFound.get() && !attempt.cancelled.get()) {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.NO_URL))
                    attempt.cancelAndReap()
                }
            }
            val totalTimer = scope.launch(Dispatchers.IO) {
                delay(LOGIN_TIMEOUT_MS)
                if (!attempt.cancelled.get()) {
                    timedOut.set(true)
                    attempt.cancelAndReap()
                }
            }
            val stderrDrain = scope.launch(Dispatchers.IO) {
                runCatching {
                    BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { err ->
                        while (!attempt.cancelled.get()) {
                            val line = err.readLine() ?: break
                            val trimmed = line.trim()
                            if (trimmed.isNotEmpty() && !trimmed.contains("accounts.google.com")) {
                                lastOutputDetail.set(trimmed.take(240))
                            }
                            if (!urlFound.get()) {
                                extractGoogleAuthorizeUrl(line)?.let { url ->
                                    if (urlFound.compareAndSet(false, true)) {
                                        setStateIfCurrent(attempt, AntigravityLoginState.CodeEntry(url))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            try {
                withContext(Dispatchers.IO) {
                    BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8)).use { reader ->
                        val lineBuf = StringBuilder()
                        val charBuf = CharArray(512)
                        fun handleCompletedLine(raw: String) {
                            val trimmed = raw.trim()
                            if (trimmed.isEmpty()) return
                            val matched = if (!urlFound.get()) extractGoogleAuthorizeUrl(trimmed) else null
                            if (matched != null && urlFound.compareAndSet(false, true)) {
                                setStateIfCurrent(attempt, AntigravityLoginState.CodeEntry(matched))
                            } else if (urlFound.get() && !trimmed.contains("accounts.google.com") && !trimmed.startsWith("Then paste", ignoreCase = true)) {
                                lastOutputDetail.set(trimmed.take(240))
                            }
                        }
                        while (!attempt.cancelled.get()) {
                            val n = reader.read(charBuf)
                            if (n < 0) {
                                // EOF 时检查最后未换行的残余缓冲
                                if (lineBuf.isNotEmpty()) handleCompletedLine(lineBuf.toString())
                                break
                            }
                            for (i in 0 until n) {
                                val ch = charBuf[i]
                                if (ch == '\n' || ch == '\r') {
                                    if (lineBuf.isNotEmpty()) handleCompletedLine(lineBuf.toString())
                                    lineBuf.setLength(0)
                                } else if (lineBuf.length < MAX_LINE_CHARS) {
                                    lineBuf.append(ch)
                                }
                            }
                        }
                    }
                }
                val exitCode = withContext(Dispatchers.IO) { runCatching { proc.waitFor() }.getOrDefault(-1) }
                if (timedOut.get()) {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.TIMEOUT))
                    return@launchExclusiveAttempt
                }
                if (attempt.cancelled.get()) return@launchExclusiveAttempt
                if (exitCode != 0) {
                    setStateIfCurrent(
                        attempt,
                        AntigravityLoginState.Failed(
                            AntigravityLoginFailure.ERROR,
                            lastOutputDetail.get() ?: "agy --login exited with $exitCode",
                        ),
                    )
                    return@launchExclusiveAttempt
                }
                setStateIfCurrent(attempt, AntigravityLoginState.Verifying)
                if (verifyAuth(prepared)) {
                    settingsStore.updateAntigravity { it.copy(authMode = targetMode) }
                    setStateIfCurrent(attempt, AntigravityLoginState.Done)
                } else {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.NOT_LOGGED_IN))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (timedOut.get()) {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.TIMEOUT))
                } else if (!attempt.cancelled.get()) {
                    setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.ERROR, e.message))
                }
            } finally {
                urlTimer.cancel()
                totalTimer.cancel()
                stderrDrain.cancel()
            }
        }
    }

    /** 把用户在浏览器拿到的授权验证码原样写入当前尝试的 `agy acp --login` stdin。 */
    fun submitAuthCode(code: String) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return
        val attempt = synchronized(attemptLock) { currentAttempt } ?: return
        val cur = _login.value as? AntigravityLoginState.CodeEntry ?: return
        setStateIfCurrent(attempt, cur.copy(submitting = true))
        scope.launch(Dispatchers.IO) {
            if (!attempt.writeCode(trimmed)) {
                setStateIfCurrent(attempt, AntigravityLoginState.Failed(AntigravityLoginFailure.ERROR, "Failed to submit code"))
            }
        }
    }

    fun cancelLogin() {
        val previous = synchronized(attemptLock) {
            val old = currentAttempt
            currentAttempt = null
            old
        }
        previous?.cancelAndReap()
        _login.value = AntigravityLoginState.Idle
    }

    fun acknowledge() {
        val s = _login.value
        if (s is AntigravityLoginState.Done || s is AntigravityLoginState.Failed) {
            _login.value = AntigravityLoginState.Idle
        }
    }

    /** 通过短命 ACP `auth/logout` 登出本地 Google 凭证（带硬超时与 stderr 排空），不动已存 API Key。 */
    suspend fun logout(): Boolean = withContext(Dispatchers.IO) {
        if (!isCliInstalled()) return@withContext false
        val config = settingsStore.current().antigravity
        val ok = runCatching {
            ShortLivedAcpSession.run(
                timeoutMs = LOGOUT_TIMEOUT_MS,
                clientVersion = BuildConfig.VERSION_NAME,
                launch = { browserProcessLauncher(config, emptyMap(), emptyList()) },
            ) { acp ->
                acp.initialize().getOrThrow()
                acp.call { id -> AntigravityAcpProtocol.logoutRequest(id) } is AcpIncoming.RpcResult
            }
        }.getOrDefault(false)
        runtime?.refresh()
        ok
    }

    private fun launchExclusiveAttempt(
        needsBridge: Boolean,
        body: suspend (LoginAttempt) -> Unit,
    ) {
        val previous: LoginAttempt?
        val next: LoginAttempt
        synchronized(attemptLock) {
            previous = currentAttempt
            val id = attemptSeq.incrementAndGet()
            next = LoginAttempt(id = id, bridgeDir = if (needsBridge) createBridgeDir() else null)
            currentAttempt = next
            _login.value = AntigravityLoginState.Starting
        }
        previous?.cancelAndReap()
        next.job = scope.launch(Dispatchers.IO) {
            // 等待旧任务彻底退出再起新进程，避免同目录/同状态竞争
            runCatching { previous?.job?.join() }
            if (next.cancelled.get()) return@launch
            try {
                body(next)
            } finally {
                next.cleanup()
                synchronized(attemptLock) {
                    if (currentAttempt === next) currentAttempt = null
                }
            }
        }
    }

    private fun setStateIfCurrent(attempt: LoginAttempt, state: AntigravityLoginState) {
        synchronized(attemptLock) {
            if (currentAttempt === attempt && !attempt.cancelled.get()) {
                _login.value = state
            }
        }
    }

    /**
     * 在宿主私有目录写入只读可执行（0555）的 `open.sh` 以及 `xdg-open` / `sensible-browser` / `www-browser` 替身：
     * Linux 上的官方 `agy` 直接调 `xdg-open`（不看 `$BROWSER`），把该目录排在 `PATH` 最前即可 100% 接管且绑定本次随机 nonce。
     */
    private fun writeReadOnlyBridgeDir(hostDir: File, nonce: String): Triple<String, String, WorkspaceBindMount> {
        val body = "#!/bin/sh\nprintf 'MIN_AGY_AUTH_%s=%s\\n' '$nonce' \"\$1\" >&2\n"
        return writeReadOnlyBrowserShims(hostDir, nonce, body)
    }

    /** 验证码模式专用只读空操作替身，防止 `agy acp --login` 触发全局 `GuestBrowserBridge` 弹窗。 */
    private fun writeReadOnlyNoopBrowserDir(hostDir: File, nonce: String): Triple<String, String, WorkspaceBindMount> {
        return writeReadOnlyBrowserShims(hostDir, nonce, "#!/bin/sh\nexit 0\n")
    }

    private fun writeReadOnlyBrowserShims(
        hostDir: File,
        nonce: String,
        scriptBody: String,
    ): Triple<String, String, WorkspaceBindMount> {
        for (name in BRIDGE_SHIM_NAMES) {
            val script = File(hostDir, name)
            script.writeText(scriptBody, Charsets.UTF_8)
            script.setWritable(false, false)
            script.setReadable(true, false)
            script.setExecutable(true, false)
        }
        val guestDir = "/tmp/.min-agy-auth-$nonce"
        return Triple(guestDir, "$guestDir/open.sh", WorkspaceBindMount(source = hostDir, target = guestDir))
    }

    private fun randomNonceHex(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "AntigravityAuth"
        private const val URL_TIMEOUT_MS = 60_000L
        private const val LOGIN_TIMEOUT_MS = 300_000L
        private const val LOGOUT_TIMEOUT_MS = 20_000L
        private const val MAX_LINE_CHARS = 8_192
        private val BRIDGE_SHIM_NAMES = listOf("open.sh", "xdg-open", "sensible-browser", "www-browser")

        private fun reapProcess(process: Process) {
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching {
                if (!process.waitFor(1, TimeUnit.SECONDS)) ProcessTreeKill.reap(process)
            }
        }
    }
}
