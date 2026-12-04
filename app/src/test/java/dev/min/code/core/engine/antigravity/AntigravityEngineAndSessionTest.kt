package dev.min.code.core.engine.antigravity

import dev.min.code.core.antigravity.AcpElicitationField
import dev.min.code.core.antigravity.AcpIncoming
import dev.min.code.core.antigravity.AcpPermissionOption
import dev.min.code.core.antigravity.AntigravityConfig
import dev.min.code.core.antigravity.AntigravitySessionManager
import dev.min.code.core.antigravity.AntigravityTurnEnd
import dev.min.code.core.engine.ApprovalOption
import dev.min.code.core.engine.CloseReason
import dev.min.code.core.engine.CommandResult
import dev.min.code.core.engine.DeleteResult
import dev.min.code.core.engine.EngineAvailability
import dev.min.code.core.engine.EngineKind
import dev.min.code.core.engine.InteractionAnswer
import dev.min.code.core.engine.PendingInteraction
import dev.min.code.core.engine.QuestionAnswerInput
import dev.min.code.core.engine.ResumeMode
import dev.min.code.core.engine.SessionCatalog
import dev.min.code.core.engine.SessionCommand
import dev.min.code.core.engine.SessionRef
import dev.min.code.core.engine.SessionSummary
import dev.min.code.core.engine.StartOptions
import dev.min.code.core.session.ChatItem
import dev.min.code.core.session.SessionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AntigravityEngineAndSessionTest {

    private class FakeEngineProcess(
        private val holdHandshake: Boolean = false,
        private val sessionIdForNew: String = "s-new",
        private val onLoadCwd: (String) -> Unit = {},
    ) : Process() {
        private val c2sIn = PipedInputStream(32 * 1024)
        private val c2sOut = PipedOutputStream(c2sIn)
        private val s2cIn = PipedInputStream(32 * 1024)
        private val s2cOut = PipedOutputStream(s2cIn)
        private val errIn = PipedInputStream(4 * 1024)
        private val errOut = PipedOutputStream(errIn)

        val alive = AtomicBoolean(true)
        private val exitLatch = CountDownLatch(1)
        private val writer = BufferedWriter(OutputStreamWriter(s2cOut, Charsets.UTF_8))
        val receivedMethods = CopyOnWriteArrayList<String>()

        init {
            Thread {
                try {
                    BufferedReader(InputStreamReader(c2sIn, Charsets.UTF_8)).use { r ->
                        while (alive.get()) {
                            val line = r.readLine() ?: break
                            val obj = Json.parseToJsonElement(line).jsonObject
                            val id = obj["id"]?.jsonPrimitive?.content ?: continue
                            val method = obj["method"]?.jsonPrimitive?.content ?: continue
                            receivedMethods.add(method)
                            if (holdHandshake && method == "initialize") continue
                            when (method) {
                                "initialize" -> send("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true}}}}""")
                                "session/new" -> send("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"$sessionIdForNew","modes":{"currentModeId":"default","availableModes":[{"id":"default","name":"Default"}]},"configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"gemini-2.5-pro","options":[{"value":"gemini-2.5-pro","name":"Gemini 2.5 Pro"},{"value":"gemini-2.5-flash","name":"Gemini 2.5 Flash"}]}]}}""")
                                "session/load" -> {
                                    val sid = obj["params"]!!.jsonObject["sessionId"]?.jsonPrimitive?.content.orEmpty()
                                    val cwd = obj["params"]!!.jsonObject["cwd"]?.jsonPrimitive?.content.orEmpty()
                                    onLoadCwd(cwd)
                                    send("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"$sid","modes":{"currentModeId":"default","availableModes":[{"id":"default","name":"Default"}]}}}""")
                                }
                                "session/set_config_option" -> {
                                    val valStr = obj["params"]!!.jsonObject["value"]?.jsonPrimitive?.content.orEmpty()
                                    send("""{"jsonrpc":"2.0","id":$id,"result":{"configOptions":[{"id":"model","name":"Model","category":"model","currentValue":"$valStr","options":[{"value":"gemini-2.5-pro","name":"Gemini 2.5 Pro"},{"value":"gemini-2.5-flash","name":"Gemini 2.5 Flash"}]}]}}""")
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
        }

        private fun send(line: String) {
            synchronized(writer) {
                writer.write(line)
                writer.newLine()
                writer.flush()
            }
        }

        override fun getOutputStream(): OutputStream = c2sOut
        override fun getInputStream(): InputStream = s2cIn
        override fun getErrorStream(): InputStream = errIn
        override fun waitFor(): Int { exitLatch.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exitLatch.await(timeout, unit)
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
        override fun isAlive(): Boolean = alive.get()
        override fun destroy() { alive.set(false); runCatching { writer.close() }; runCatching { errOut.close() }; exitLatch.countDown() }
        override fun destroyForcibly(): Process { destroy(); return this }
    }

    private val emptyCatalog = object : SessionCatalog {
        override val engine = EngineKind.Antigravity
        override suspend fun list(): List<SessionSummary> = emptyList()
        override suspend fun delete(id: String) = DeleteResult.Deleted
        override suspend fun export(id: String, out: OutputStream) = Result.failure<Unit>(UnsupportedOperationException())
    }

    @Test
    fun `SessionRef storageKey round-trips Antigravity prefix`() {
        val ref = SessionRef(EngineKind.Antigravity, "conv-123")
        assertEquals("agy:conv-123", ref.storageKey)
        assertEquals(ref, SessionRef.fromStorageKey(ref.storageKey))
    }

    @Test
    fun `permission option mapping is bijective and immune to opaque server ID collisions`() {
        // Server maliciously or coincidentally gives allow_always the opaque ID "allow"!
        val perm = AcpIncoming.PermissionRequest(
            rpcId = JsonPrimitive("7"),
            sessionId = "s1",
            toolCallId = "tc1",
            title = "Run git status",
            kind = "execute",
            toolName = "run_command",
            rawInput = JsonObject(mapOf("CommandLine" to JsonPrimitive("git status"))),
            locations = listOf("/workspace"),
            options = listOf(
                AcpPermissionOption(optionId = "allow", name = "Always allow", kind = "allow_always"),
                AcpPermissionOption(optionId = "once_token", name = "Allow once", kind = "allow_once"),
                AcpPermissionOption(optionId = "deny", name = "Always reject", kind = "reject_always"),
                AcpPermissionOption(optionId = "reject_once_token", name = "Reject once", kind = "reject_once"),
            ),
        )
        val rawState = AntigravitySessionManager.State(
            status = SessionStatus.Failed,
            sessionId = "s1",
            items = listOf(ChatItem.UserText("u1", "hello")),
            pendingPermissions = listOf(perm),
            lastTurnEnd = AntigravityTurnEnd(AntigravityTurnEnd.Kind.EngineExited, "exit 137", 1000L),
        )

        val mapped = AntigravityStateMapper.map(AntigravityStateMapper.agyRef("s1"), rawState)
        assertEquals(ResumeMode.RelaunchThenPrompted, mapped.resume!!.mode)

        val card = mapped.headInteraction as PendingInteraction.Approval
        // Clicking primary "Allow once" MUST resolve to "once_token", NEVER to the colliding "allow" (allow_always)!
        assertEquals("once_token", AntigravityStateMapper.acpPermissionOptionId(perm, ApprovalOption.ALLOW))
        assertEquals("reject_once_token", AntigravityStateMapper.acpPermissionOptionId(perm, ApprovalOption.DENY))
        // Clicking the AllowAlways button resolves to its own opaque ID "allow"
        val alwaysUiOpt = card.options.first { it.kind == ApprovalOption.Kind.AllowAlways }
        assertEquals("allow", AntigravityStateMapper.acpPermissionOptionId(perm, alwaysUiOpt.id))

        // Empty options must NOT synthesize un-answerable fake Allow/Deny buttons
        val emptyPerm = perm.copy(options = emptyList())
        val emptyMapped = AntigravityStateMapper.map(
            AntigravityStateMapper.agyRef("s1"),
            rawState.copy(pendingPermissions = listOf(emptyPerm)),
        )
        assertTrue((emptyMapped.headInteraction as PendingInteraction.Approval).options.isEmpty())
        assertNull(AntigravityStateMapper.acpPermissionOptionId(emptyPerm, ApprovalOption.ALLOW))
    }

    @Test
    fun `buildElicitationContent validates required fields, omits blank optional booleans, and rejects invalid numbers`() {
        val req = AcpIncoming.ElicitationRequest(
            rpcId = JsonPrimitive("9"),
            sessionId = "s1",
            toolCallId = null,
            mode = "form",
            message = "Deploy settings",
            url = null,
            fields = listOf(
                AcpElicitationField("env", "Environment", null, "string", false, true, listOf("prod" to "Production")),
                AcpElicitationField("dryRun", "Dry run", null, "boolean", false, false, emptyList()),
                AcpElicitationField("replicas", "Replicas", null, "integer", false, false, emptyList()),
            ),
        )
        // Missing required field -> fails
        assertTrue(
            AntigravityStateMapper.buildElicitationContent(req, InteractionAnswer.Answer(emptyList())).isFailure,
        )
        // Invalid integer -> fails instead of sending a string
        assertTrue(
            AntigravityStateMapper.buildElicitationContent(
                req,
                InteractionAnswer.Answer(
                    listOf(
                        QuestionAnswerInput("Environment", listOf("Production")),
                        QuestionAnswerInput("Dry run", emptyList()),
                        QuestionAnswerInput("Replicas", emptyList(), other = "not-a-number"),
                    ),
                ),
            ).isFailure,
        )
        // Valid required + omitted optional boolean -> boolean is NOT fabricated as false!
        val ok = AntigravityStateMapper.buildElicitationContent(
            req,
            InteractionAnswer.Answer(
                listOf(
                    QuestionAnswerInput("Environment", listOf("Production")),
                    QuestionAnswerInput("Dry run", emptyList()),
                    QuestionAnswerInput("Replicas", emptyList(), other = "3"),
                ),
            ),
        ).getOrThrow()
        assertEquals("prod", ok["env"]?.jsonPrimitive?.content)
        assertFalse("Unset optional boolean must be omitted", "dryRun" in ok)
        assertEquals("3", ok["replicas"]?.jsonPrimitive?.content)
    }

    @Test
    fun `production AntigravityEngine enforces 3-session cap, deduplicates concurrent open, and reaps in-flight handshake on closeAll`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val seq = AtomicInteger(0)
        val spawned = CopyOnWriteArrayList<FakeEngineProcess>()
        val savedDefaults = CopyOnWriteArrayList<String>()
        val loadedCwds = CopyOnWriteArrayList<String>()

        val engine = AntigravityEngine(
            runtime = null,
            scope = scope,
            availability = MutableStateFlow(EngineAvailability.Ready),
            prepareConfig = { AntigravityConfig() },
            saveDefaultModel = { savedDefaults.add(it) },
            knownCwdOf = { id -> if (id == "shared-id") "/workspace/project-x" else null },
            managerFactory = {
                AntigravitySessionManager(
                    processLauncher = {
                        val n = seq.incrementAndGet()
                        FakeEngineProcess(sessionIdForNew = "agy-$n", onLoadCwd = { loadedCwds.add(it) }).also(spawned::add)
                    },
                )
            },
            catalogOverride = emptyCatalog,
        )

        try {
            // 1. Concurrent open of the same ID deduplicates into 1 process & preserves known cwd
            val d1 = async { engine.open("shared-id") }
            val d2 = async { engine.open("shared-id") }
            val s1 = d1.await().getOrThrow()
            val s2 = d2.await().getOrThrow()
            assertSame(s1, s2)
            assertEquals(1, spawned.size)
            assertEquals(listOf("/workspace/project-x"), loadedCwds)

            // 2. Create 2 more sessions -> hits cap of 3; 4th create/open MUST fail
            val c2 = engine.create(StartOptions(cwd = "/workspace")).getOrThrow()
            val c3 = engine.create(StartOptions(cwd = "/workspace")).getOrThrow()
            assertTrue("4th session must be rejected by cap=3", engine.create(StartOptions(cwd = "/workspace")).isFailure)
            assertTrue("4th open must be rejected by cap=3", engine.open("another-id").isFailure)

            // 3. SetModel with asDefault=true persists ONLY after server confirms; empty modelId clears default
            assertEquals(CommandResult.Accepted, c2.submit(SessionCommand.SetModel("m1", "gemini-2.5-flash", asDefault = true)))
            assertEquals(listOf("gemini-2.5-flash"), savedDefaults)
            assertEquals(CommandResult.Accepted, c2.submit(SessionCommand.SetModel("m2", "", asDefault = true)))
            assertEquals(listOf("gemini-2.5-flash", ""), savedDefaults)

            // 4. SetCwd actually relaunches session/load with the new cwd
            assertEquals(CommandResult.Accepted, c3.submit(SessionCommand.SetCwd("cwd-1", "/workspace/sub-b")))
            assertTrue(loadedCwds.contains("/workspace/sub-b"))

            engine.closeAll(CloseReason.StopAll)
            assertTrue("All processes must be dead after closeAll", spawned.none { it.isAlive })
        } finally {
            scope.cancel()
        }

        // 5. In-flight handshake process is reaped when closeAll fires mid-handshake
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stuckProcs = CopyOnWriteArrayList<FakeEngineProcess>()
        val engine2 = AntigravityEngine(
            runtime = null,
            scope = scope2,
            availability = MutableStateFlow(EngineAvailability.Ready),
            prepareConfig = { AntigravityConfig() },
            managerFactory = {
                AntigravitySessionManager(
                    processLauncher = { FakeEngineProcess(holdHandshake = true).also(stuckProcs::add) },
                )
            },
            catalogOverride = emptyCatalog,
        )
        try {
            val pending = launch { engine2.create(StartOptions(cwd = "/workspace")) }
            val deadline = System.currentTimeMillis() + 2_000L
            while (stuckProcs.isEmpty() && System.currentTimeMillis() < deadline) delay(15)
            assertEquals(1, stuckProcs.size)
            assertTrue(stuckProcs.first().isAlive)

            engine2.closeAll(CloseReason.StopAll)
            pending.join()
            assertFalse("In-flight handshake process must be reaped by closeAll", stuckProcs.first().isAlive)
        } finally {
            scope2.cancel()
        }
    }
}
