package dev.min.code.core.antigravity

import dev.min.code.core.settings.SettingsStoreFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

/**
 * 覆盖 `ShortLivedAcpSession` 硬超时与回收、`AntigravityAuth` 登录桥安全边界与取消竞态、
 * `AntigravityRuntime.installVerifiedArchive` 原子安装与失败保旧版。
 */
class AntigravityAuthAndRuntimeTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class ControllableProcess : Process() {
        val stdinIn = PipedInputStream(16 * 1024)
        val stdinOut = PipedOutputStream(stdinIn)
        val stdoutIn = PipedInputStream(16 * 1024)
        val stdoutOut = PipedOutputStream(stdoutIn)
        val stderrIn = PipedInputStream(16 * 1024)
        val stderrOut = PipedOutputStream(stderrIn)

        val alive = AtomicBoolean(true)
        val destroyed = AtomicBoolean(false)
        private val exitLatch = CountDownLatch(1)
        @Volatile var code: Int = 0

        fun finish(exitCode: Int = 0) {
            code = exitCode
            alive.set(false)
            runCatching { stdoutOut.close() }
            runCatching { stderrOut.close() }
            exitLatch.countDown()
        }

        override fun getOutputStream(): OutputStream = stdinOut
        override fun getInputStream(): InputStream = stdoutIn
        override fun getErrorStream(): InputStream = stderrIn
        override fun waitFor(): Int { exitLatch.await(); return code }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exitLatch.await(timeout, unit)
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else code
        override fun isAlive(): Boolean = alive.get()
        override fun destroy() { destroyed.set(true); finish(143) }
        override fun destroyForcibly(): Process { destroyed.set(true); finish(137); return this }
    }

    private fun createTarGzWithEntry(dest: File, entryName: String, content: ByteArray): String {
        val tarBytes = ByteArrayOutputStream().apply {
            val header = ByteArray(512)
            val nameBytes = entryName.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
            val sizeOctal = content.size.toString(8).padStart(11, '0').toByteArray(Charsets.US_ASCII)
            System.arraycopy(sizeOctal, 0, header, 124, sizeOctal.size)
            header[156] = '0'.code.toByte()
            write(header)
            write(content)
            val pad = (512 - (content.size % 512)) % 512
            if (pad > 0) write(ByteArray(pad))
            write(ByteArray(1024))
        }.toByteArray()

        FileOutputStream(dest).use { fos ->
            GZIPOutputStream(BufferedOutputStream(fos)).use { gz -> gz.write(tarBytes) }
        }
        val sha = MessageDigest.getInstance("SHA-512").digest(dest.readBytes())
        return sha.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `ShortLivedAcpSession terminates hanging process on timeout without blocking readLine forever`() = runBlocking {
        val hanging = ControllableProcess()
        val start = System.currentTimeMillis()
        val ex = runCatching {
            ShortLivedAcpSession.run(
                timeoutMs = 150L,
                clientVersion = "2.1.40",
                launch = { hanging },
            ) { acp ->
                acp.initialize().getOrThrow()
            }
        }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - start

        assertTrue("Expected timeout/failure, got $ex", ex != null)
        assertTrue("Should unblock quickly after 150ms timeout, took ${elapsed}ms", elapsed < 2_500L)
        assertFalse("Hanging process must be terminated", hanging.isAlive)
    }

    @Test
    fun `installVerifiedArchive atomically installs valid archive and preserves old binary on every failure`() = runBlocking {
        val binDir = temp.newFolder("opt_bin")
        val existingBin = File(binDir, "agy").apply { writeText("OLD-WORKING-BINARY") }
        val stageDir = temp.newFolder("stage")
        val archive = File(stageDir, "agy.tar.gz")
        // Google 官方 Linux 压缩包内二进制名为 `antigravity`
        val goodSha = createTarGzWithEntry(archive, "antigravity", "NEW-AGY-BINARY-V2".toByteArray())

        // 1. Bad SHA-512 -> fails, old binary intact
        val badHashRes = runCatching {
            AntigravityRuntime.installVerifiedArchive(archive, "0".repeat(128), goodSha, binDir) { Result.success("2.0") }
        }
        assertTrue(badHashRes.isFailure)
        assertEquals("OLD-WORKING-BINARY", existingBin.readText())

        // 2. Failing --version probe -> fails, old binary intact, no temp file left behind
        val badProbeRes = runCatching {
            AntigravityRuntime.installVerifiedArchive(archive, goodSha, goodSha, binDir) {
                Result.failure(IllegalStateException("Exec format error"))
            }
        }
        assertTrue(badProbeRes.isFailure)
        assertEquals("OLD-WORKING-BINARY", existingBin.readText())
        assertTrue(binDir.listFiles().orEmpty().none { it.name.startsWith(".agy.tmp.") })

        // 3. Valid archive (`antigravity` entry) + passing probe -> atomically replaces binary
        val version = AntigravityRuntime.installVerifiedArchive(archive, goodSha, goodSha, binDir) {
            Result.success("agy 1.5.24")
        }
        assertEquals("agy 1.5.24", version)
        assertEquals("NEW-AGY-BINARY-V2", existingBin.readText())
        assertTrue(binDir.listFiles().orEmpty().none { it.name.startsWith(".agy.tmp.") })

        // 4. Bare binary (non-tar.gz) also installs atomically
        val rawBin = File(stageDir, "agy-raw").apply { writeText("RAW-AGY-V3") }
        val rawSha = MessageDigest.getInstance("SHA-512").digest(rawBin.readBytes()).joinToString("") { "%02x".format(it) }
        val rawVer = AntigravityRuntime.installVerifiedArchive(rawBin, rawSha, rawSha, binDir, isTarGz = false) {
            Result.success("agy 1.5.25")
        }
        assertEquals("agy 1.5.25", rawVer)
        assertEquals("RAW-AGY-V3", existingBin.readText())
    }

    @Test
    fun `AntigravityAuth code login buffers split URL chunks, checks exit code, and cleans up cancelled attempts`() = runBlocking {
        val fx = SettingsStoreFixture()
        val settingsStore = fx.store
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val launched = AtomicInteger(0)
        val procs = mutableListOf<ControllableProcess>()
        val receivedCodes = mutableListOf<String>()

        val auth = AntigravityAuth(
            runtime = null,
            settingsStore = settingsStore,
            scope = scope,
            codeProcessLauncher = { _, _ ->
                launched.incrementAndGet()
                val p = ControllableProcess()
                procs += p
                Thread {
                    // Emit Google OAuth URL split across two chunks without newline between them!
                    val part1 = "Open https://accounts.google.com/o/oauth2/v2/auth?client_id=test123"
                    val part2 = "&response_type=code&redirect_uri=urn:ietf:wg:oauth:2.0:oob\n"
                    p.stdoutOut.write(part1.toByteArray())
                    p.stdoutOut.flush()
                    Thread.sleep(60)
                    p.stdoutOut.write(part2.toByteArray())
                    p.stdoutOut.flush()
                    val codeLine = runCatching { BufferedReader(InputStreamReader(p.stdinIn)).readLine() }.getOrNull()
                    if (codeLine != null) {
                        synchronized(receivedCodes) { receivedCodes += codeLine }
                        p.finish(0)
                    }
                }.apply { isDaemon = true; start() }
                p
            },
            verifyAuth = { true },
            createBridgeDir = { temp.newFolder("bridge_${System.nanoTime()}") },
            isCliInstalled = { true },
            prepareConfig = { it },
        )

        try {
            auth.startCodeLogin()
            val deadline = System.currentTimeMillis() + 3_000L
            while (auth.login.value !is AntigravityLoginState.CodeEntry && System.currentTimeMillis() < deadline) {
                delay(15)
            }
            val codeState = auth.login.value as AntigravityLoginState.CodeEntry
            assertTrue(
                "URL must not be truncated at chunk boundary: ${codeState.url}",
                codeState.url.endsWith("redirect_uri=urn:ietf:wg:oauth:2.0:oob"),
            )

            auth.submitAuthCode("4/0A-sample-code")
            val doneDeadline = System.currentTimeMillis() + 3_000L
            while (auth.login.value != AntigravityLoginState.Done && System.currentTimeMillis() < doneDeadline) {
                delay(15)
            }
            assertEquals(AntigravityLoginState.Done, auth.login.value)
            assertEquals(listOf("4/0A-sample-code"), receivedCodes)

            // Start another login and immediately cancel -> process must be reaped with zero survivors
            auth.startCodeLogin()
            delay(40)
            auth.cancelLogin()
            delay(100)
            assertEquals(AntigravityLoginState.Idle, auth.login.value)
            assertTrue("All processes must be dead after cancel", procs.none { it.isAlive })
        } finally {
            scope.cancel()
        }
    }
}
