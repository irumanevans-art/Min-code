package dev.min.code.core.antigravity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.workspace.ProcessTreeKill
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 短命 ACP 交互的统一执行器（认证探测、`session/list` 分页、`authenticate` 浏览器登录、`auth/logout` 共用）。
 *
 * 解决三类生产故障：
 * 1. 并行排空 `stderr`（有界截断），防止子进程把管道写满死锁；
 * 2. 硬性截止时间与协程取消都主动关闭管道并 `ProcessTreeKill.reap()`，立即解除阻塞的 `readLine()`；
 * 3. `initialize` 校验协议版本，退出时统一回收进程树，不留僵尸。
 */
internal class ShortLivedAcpSession(
    private val process: Process,
    private val clientVersion: String,
    private val onStderrLine: ((String) -> Unit)? = null,
) {
    private val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
    private val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
    private val nextId = AtomicLong(0)
    private val terminated = AtomicBoolean(false)
    private val stderrLines = ArrayDeque<String>(MAX_STDERR_LINES)

    fun stderrSummary(): String = synchronized(stderrLines) { stderrLines.joinToString("\n") }

    fun terminate() {
        if (!terminated.compareAndSet(false, true)) return
        runCatching { writer.close() }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching {
            if (!process.waitFor(1, TimeUnit.SECONDS)) ProcessTreeKill.reap(process)
        }
    }

    fun initialize(): Result<AcpInitializeResult> {
        val resp = call { id -> AntigravityAcpProtocol.initializeRequest(id, clientVersion) }
        return when (resp) {
            is AcpIncoming.RpcResult -> {
                val init = AntigravityAcpProtocol.parseInitializeResult(resp.result)
                if (init.protocolVersion != AntigravityAcpProtocol.PROTOCOL_VERSION) {
                    Result.failure(IllegalStateException("Unsupported ACP protocolVersion=${init.protocolVersion}"))
                } else {
                    Result.success(init)
                }
            }
            is AcpIncoming.RpcError -> Result.failure(AcpRpcException(resp.code, resp.message))
            null -> Result.failure(IllegalStateException("ACP initialize closed before response"))
            else -> Result.failure(IllegalStateException("Unexpected initialize response"))
        }
    }

    fun call(buildPayload: (Long) -> String): AcpIncoming? {
        val id = nextId.incrementAndGet()
        val idStr = id.toString()
        try {
            writer.write(buildPayload(id))
            writer.newLine()
            writer.flush()
        } catch (_: Exception) {
            return null
        }
        while (!terminated.get()) {
            val line = try {
                reader.readLine()
            } catch (_: Exception) {
                return null
            } ?: return null
            val incoming = AntigravityAcpProtocol.parseLine(line) ?: continue
            when (incoming) {
                is AcpIncoming.RpcResult -> if (incoming.id == idStr) return incoming
                is AcpIncoming.RpcError -> if (incoming.id == idStr) return incoming
                else -> Unit
            }
        }
        return null
    }

    fun drainStderrBlocking() {
        runCatching {
            BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { err ->
                while (!terminated.get()) {
                    val line = err.readLine() ?: break
                    onStderrLine?.invoke(line)
                    synchronized(stderrLines) {
                        if (stderrLines.size >= MAX_STDERR_LINES) stderrLines.removeFirst()
                        stderrLines.addLast(line.take(240))
                    }
                }
            }
        }
    }

    companion object {
        private const val MAX_STDERR_LINES = 20

        /**
         * 启动一个受超时和协程取消严格约束的短命 ACP 会话。
         * 超时或取消时立刻关闭管道并回收进程树，避免 `readLine()` 永久挂死。
         */
        suspend fun <T> run(
            timeoutMs: Long,
            clientVersion: String,
            launch: () -> Process,
            onStderrLine: ((String) -> Unit)? = null,
            block: (ShortLivedAcpSession) -> T,
        ): T = withContext(Dispatchers.IO) {
            val proc = launch()
            val session = ShortLivedAcpSession(proc, clientVersion, onStderrLine)
            val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val timedOut = AtomicBoolean(false)
            val stderrJob = guardScope.launch { session.drainStderrBlocking() }
            val timeoutJob = guardScope.launch {
                delay(timeoutMs)
                timedOut.set(true)
                session.terminate()
            }
            try {
                coroutineScope {
                    val cancelWatcher = launch {
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            session.terminate()
                        }
                    }
                    try {
                        val result = block(session)
                        if (timedOut.get()) throw AcpTimeoutException("ACP operation timed out after ${timeoutMs}ms")
                        result
                    } finally {
                        cancelWatcher.cancel()
                    }
                }
            } catch (e: CancellationException) {
                session.terminate()
                throw e
            } finally {
                timeoutJob.cancel()
                session.terminate()
                stderrJob.cancel()
                guardScope.cancel()
            }
        }
    }
}

internal class AcpRpcException(val code: Int, override val message: String) : Exception(message)

internal class AcpTimeoutException(message: String) : Exception(message)

internal fun AcpIncoming?.toResult(): Result<JsonObject> = when (this) {
    is AcpIncoming.RpcResult -> Result.success(result)
    is AcpIncoming.RpcError -> Result.failure(AcpRpcException(code, message))
    else -> Result.failure(IllegalStateException("ACP channel closed without response"))
}
