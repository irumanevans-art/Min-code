package dev.min.code.core.antigravity

import dev.min.code.core.session.ChatItem
import dev.min.code.core.session.SessionStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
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

/**
 * 注入假 `Process` 管道，端到端验证 `AntigravitySessionManager` 的全部关键协议状态机：
 * 握手与初始权限门控、流式输出与 Diff、steering 双 prompt 交错结算、取消竞态、
 * 权限/模型拒绝回滚、`session/load` 完整历史回放（含 Plan/图片）、连接代次隔离、IOException 断流结算。
 */
class AntigravitySessionManagerTest {

    private class FakeAcpProcess(
        private val throwOnReadAfter: AtomicBoolean = AtomicBoolean(false),
    ) : Process() {
        private val clientToServerIn = PipedInputStream(64 * 1024)
        private val clientToServerOut = PipedOutputStream(clientToServerIn)
        private val serverToClientIn = PipedInputStream(64 * 1024)
        private val serverToClientOut = PipedOutputStream(serverToClientIn)
        private val stderrIn = PipedInputStream(8 * 1024)
        private val stderrOut = PipedOutputStream(stderrIn)

        private val alive = AtomicBoolean(true)
        private val exited = CountDownLatch(1)
        val received = CopyOnWriteArrayList<String>()

        private val serverReader = BufferedReader(InputStreamReader(clientToServerIn, Charsets.UTF_8))
        private val serverWriter = BufferedWriter(OutputStreamWriter(serverToClientOut, Charsets.UTF_8))

        private val wrappedInput = object : InputStream() {
            override fun read(): Int {
                if (throwOnReadAfter.get()) throw IOException("Simulated pipe reset")
                return serverToClientIn.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (throwOnReadAfter.get()) throw IOException("Simulated pipe reset")
                return serverToClientIn.read(b, off, len)
            }

            override fun close() = serverToClientIn.close()
        }

        fun startLoop(onClientLine: (String, (String) -> Unit) -> Unit) {
            Thread {
                try {
                    while (true) {
                        val line = serverReader.readLine() ?: break
                        received.add(line)
                        onClientLine(line, ::sendToClient)
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
        }

        fun sendToClient(jsonLine: String) {
            synchronized(serverWriter) {
                serverWriter.write(jsonLine)
                serverWriter.newLine()
                serverWriter.flush()
            }
        }

        fun crashWithIoError() {
            throwOnReadAfter.set(true)
            crash()
        }

        fun crash() {
            alive.set(false)
            runCatching { serverWriter.close() }
            runCatching { stderrOut.close() }
            exited.countDown()
        }

        override fun getOutputStream(): OutputStream = clientToServerOut
        override fun getInputStream(): InputStream = wrappedInput
        override fun getErrorStream(): InputStream = stderrIn
        override fun waitFor(): Int { exited.await(); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)
        override fun exitValue(): Int = if (alive.get()) throw IllegalThreadStateException() else 0
        override fun isAlive(): Boolean = alive.get()
        override fun destroy() { crash() }
        override fun destroyForcibly(): Process { crash(); return this }
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(15)
        }
        assertTrue("Timed out waiting for condition", predicate())
    }

    private fun handleHandshake(line: String, send: (String) -> Unit, sessionId: String = "agy-sess-1"): Boolean {
        val obj = Json.parseToJsonElement(line).jsonObject
        val id = obj["id"]?.jsonPrimitive?.content ?: return false
        return when (obj["method"]?.jsonPrimitive?.content) {
            "initialize" -> {
                send("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true}}}}""")
                true
            }
            "session/new" -> {
                send(
                    """
                    {"jsonrpc":"2.0","id":$id,"result":{
                      "sessionId":"$sessionId",
                      "modes":{
                        "currentModeId":"default",
                        "availableModes":[
                          {"id":"default","name":"Default"},
                          {"id":"accept-edits","name":"Accept edits"},
                          {"id":"auto","name":"Auto"},
                          {"id":"plan","name":"Plan"}
                        ]
                      },
                      "configOptions":[
                        {"id":"model","name":"Model","category":"model","currentValue":"gemini-2.5-pro","options":[
                          {"value":"gemini-2.5-pro","name":"Gemini 2.5 Pro"},
                          {"value":"gemini-2.5-flash","name":"Gemini 2.5 Flash"}
                        ]},
                        {"id":"thought_level","name":"Thinking","category":"thought_level","currentValue":"high","options":[
                          {"value":"low","name":"Low"},
                          {"value":"high","name":"High"},
                          {"value":"max","name":"Max"}
                        ]}
                      ]
                    }}
                    """.trimIndent().replace("\n", ""),
                )
                true
            }
            else -> false
        }
    }

    @Test
    fun `handshake, streaming text and thinking, tool diff, and turn completion work end-to-end`() = runBlocking {
        val proc = FakeAcpProcess()
        proc.startLoop { line, send ->
            if (handleHandshake(line, send)) return@startLoop
            val obj = Json.parseToJsonElement(line).jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@startLoop
            if (obj["method"]?.jsonPrimitive?.content == "session/prompt") {
                send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Analyzing..."}}}}""")
                send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call","toolCallId":"tc-1","title":"Edit Main.kt","kind":"edit","status":"in_progress","rawInput":{"file_path":"/workspace/Main.kt"}}}}""")
                send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call_update","toolCallId":"tc-1","status":"completed","content":[{"type":"diff","path":"/workspace/Main.kt","oldText":"old","newText":"new"}]}}}""")
                send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done editing."}}}}""")
                send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"usage_update","used":4096,"size":1048576,"cost":{"amount":0.012,"currency":"USD"}}}}""")
                send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }
        }

        val manager = AntigravitySessionManager(processLauncher = { proc })
        try {
            manager.startNew(AntigravitySessionManager.Options(cwd = "/workspace"))
            waitUntil { manager.state.value.status == SessionStatus.Running && manager.state.value.sessionId == "agy-sess-1" }

            assertTrue(manager.sendPrompt("Fix Main.kt"))
            waitUntil { !manager.state.value.busy && manager.state.value.lastTurnEnd?.kind == AntigravityTurnEnd.Kind.Completed }

            val state = manager.state.value
            assertEquals(4096, state.contextUsed)
            assertEquals(1_048_576, state.contextLimit)
            assertTrue(state.items.any { it is ChatItem.Thinking && it.text.contains("Analyzing") })
            val tool = state.items.filterIsInstance<ChatItem.ToolCall>().firstOrNull()
            assertNotNull(tool)
            val diff = tool!!.editDiff.orEmpty()
            assertTrue(diff.contains("-old") && diff.contains("+new"))
            assertTrue(state.items.any { it is ChatItem.AssistantText && it.text == "Done editing." })
        } finally {
            manager.close()
        }
    }

    @Test
    fun `steering keeps stable turnId and does not finish turn until both prompts settle`() = runBlocking {
        val proc = FakeAcpProcess()
        val promptIds = CopyOnWriteArrayList<String>()
        proc.startLoop { line, send ->
            if (handleHandshake(line, send)) return@startLoop
            val obj = Json.parseToJsonElement(line).jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@startLoop
            if (obj["method"]?.jsonPrimitive?.content == "session/prompt") {
                promptIds.add(id)
            }
        }

        val manager = AntigravitySessionManager(processLauncher = { proc })
        try {
            manager.startNew(AntigravitySessionManager.Options(cwd = "/workspace"))
            waitUntil { manager.state.value.status == SessionStatus.Running }

            assertTrue(manager.sendPrompt("Primary task"))
            waitUntil { promptIds.size == 1 && manager.state.value.busy }
            val originalTurnId = manager.state.value.turnId
            assertNotNull(originalTurnId)

            // Send steering while busy -> turnId MUST stay unchanged
            assertTrue(manager.sendPrompt("Also check edge cases"))
            waitUntil { promptIds.size == 2 }
            assertEquals(originalTurnId, manager.state.value.turnId)

            // Steering prompt returns first (or errors) -> primary turn MUST stay busy!
            proc.sendToClient("""{"jsonrpc":"2.0","id":${promptIds[1]},"error":{"code":-32001,"message":"Steering busy"}}""")
            delay(80)
            assertTrue("Primary turn must still be busy after steering settles", manager.state.value.busy)
            assertEquals(originalTurnId, manager.state.value.turnId)
            assertTrue(manager.state.value.items.any { it is ChatItem.Note && it.isError && it.text == "Steering busy" })

            // Now primary prompt completes -> turn settles once
            proc.sendToClient("""{"jsonrpc":"2.0","id":${promptIds[0]},"result":{"stopReason":"end_turn"}}""")
            waitUntil { !manager.state.value.busy }
            assertEquals(AntigravityTurnEnd.Kind.Completed, manager.state.value.lastTurnEnd?.kind)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `cancelTurn cancels queued cards and auto-cancels late-arriving cards and rejects url elicitation with -32601`() = runBlocking {
        val proc = FakeAcpProcess()
        proc.startLoop { line, send ->
            if (handleHandshake(line, send)) return@startLoop
            val obj = Json.parseToJsonElement(line).jsonObject
            if (obj["method"]?.jsonPrimitive?.content == "session/prompt") {
                send("""{"jsonrpc":"2.0","id":99,"method":"session/request_permission","params":{"sessionId":"agy-sess-1","toolCall":{"toolCallId":"tc-p","title":"Run rm","kind":"execute"},"options":[{"optionId":"allow_once","name":"Allow","kind":"allow_once"}]}}""")
                send("""{"jsonrpc":"2.0","id":100,"method":"elicitation/create","params":{"sessionId":"agy-sess-1","mode":"form","message":"Confirm?","requestedSchema":{"type":"object","properties":{"ok":{"type":"boolean","title":"OK"}}}}}""")
                send("""{"jsonrpc":"2.0","id":101,"method":"elicitation/create","params":{"sessionId":"agy-sess-1","mode":"url","url":"https://example.com","message":"Open"}}""")
            }
        }

        val manager = AntigravitySessionManager(processLauncher = { proc })
        try {
            manager.startNew(AntigravitySessionManager.Options(cwd = "/workspace"))
            waitUntil { manager.state.value.status == SessionStatus.Running }

            assertTrue(manager.sendPrompt("Do risky thing"))
            waitUntil {
                manager.state.value.pendingPermissions.size == 1 &&
                    manager.state.value.pendingElicitations.size == 1 &&
                    proc.received.any { it.contains(""""id":101""") && it.contains("-32601") }
            }

            assertTrue(manager.cancelTurn())
            // Late-arriving permission during cancel must be immediately answered cancelled
            proc.sendToClient("""{"jsonrpc":"2.0","id":102,"method":"session/request_permission","params":{"sessionId":"agy-sess-1","toolCall":{"toolCallId":"tc-late","title":"Late","kind":"execute"},"options":[{"optionId":"allow_once","name":"Allow","kind":"allow_once"}]}}""")

            waitUntil {
                proc.received.any { it.contains(""""id":99""") && it.contains(""""outcome":"cancelled"""") } &&
                    proc.received.any { it.contains(""""id":100""") && it.contains(""""action":"cancel"""") } &&
                    proc.received.any { it.contains(""""id":102""") && it.contains(""""outcome":"cancelled"""") } &&
                    proc.received.any { it.contains(""""method":"session/cancel"""") }
            }
            assertTrue(manager.state.value.pendingPermissions.isEmpty())
            assertTrue(manager.state.value.pendingElicitations.isEmpty())
        } finally {
            manager.close()
        }
    }

    @Test
    fun `rejected setMode keeps server confirmed mode and does not lie to user`() = runBlocking {
        val proc = FakeAcpProcess()
        proc.startLoop { line, send ->
            if (handleHandshake(line, send)) return@startLoop
            val obj = Json.parseToJsonElement(line).jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@startLoop
            if (obj["method"]?.jsonPrimitive?.content == "session/set_mode") {
                val modeId = obj["params"]!!.jsonObject["modeId"]?.jsonPrimitive?.content
                if (modeId == "auto") {
                    send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                } else {
                    send("""{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"Mode locked"}}""")
                }
            }
        }

        val manager = AntigravitySessionManager(processLauncher = { proc })
        try {
            manager.startNew(AntigravitySessionManager.Options(cwd = "/workspace"))
            waitUntil { manager.state.value.status == SessionStatus.Running }

            assertTrue(manager.setMode("auto"))
            waitUntil { manager.state.value.currentModeId == "auto" && !manager.state.value.applyingSettings }

            // Requesting default is rejected -> UI MUST keep showing "auto"!
            assertTrue(manager.setMode("default"))
            waitUntil { !manager.state.value.applyingSettings && manager.state.value.items.any { it is ChatItem.Note && it.text == "Mode locked" } }
            assertEquals("auto", manager.state.value.currentModeId)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `session load replays mixed history including Plan and image chunks, and IOException still triggers EngineExited`() = runBlocking {
        val launchCount = AtomicInteger(0)
        var firstProc: FakeAcpProcess? = null
        val manager = AntigravitySessionManager(
            processLauncher = {
                val idx = launchCount.incrementAndGet()
                val proc = FakeAcpProcess()
                if (idx == 1) firstProc = proc
                proc.startLoop { line, send ->
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: return@startLoop
                    when (obj["method"]?.jsonPrimitive?.content) {
                        "initialize" -> send("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true}}}}""")
                        "session/load" -> {
                            send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"hist-1","update":{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"Build plan"}}}}""")
                            send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"hist-1","update":{"sessionUpdate":"user_message_chunk","content":{"type":"image","mimeType":"image/png"}}}}""")
                            send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"hist-1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Step by step"}}}}""")
                            send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"hist-1","update":{"sessionUpdate":"plan","entries":[{"content":"Write tests","status":"completed"},{"content":"Ship","status":"pending"}]}}}""")
                            send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"hist-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Plan ready."}}}}""")
                            send("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"hist-1","modes":{"currentModeId":"default","availableModes":[{"id":"default","name":"Default"}]}}}""")
                        }
                    }
                }
                proc
            },
        )
        try {
            manager.loadExisting("hist-1", AntigravitySessionManager.Options(cwd = "/workspace"))
            waitUntil { manager.state.value.status == SessionStatus.Running }

            val loaded = manager.state.value
            assertTrue(loaded.items.any { it is ChatItem.UserText && it.text.contains("Build plan") && it.text.contains("image/png") })
            assertTrue(loaded.items.any { it is ChatItem.Thinking && it.text == "Step by step" })
            assertTrue(loaded.items.any { it is ChatItem.AssistantText && it.text == "Plan ready." })
            assertTrue("Plan must survive history replay", loaded.planMarkdown?.contains("[x] Write tests") == true)

            // Busy + IOException crash -> must still settle EngineExited
            assertTrue(manager.sendPrompt("Keep going"))
            waitUntil { manager.state.value.busy }
            firstProc!!.crashWithIoError()
            waitUntil { manager.state.value.status == SessionStatus.Failed }
            assertEquals(AntigravityTurnEnd.Kind.EngineExited, manager.state.value.lastTurnEnd?.kind)

            // Relaunch second generation -> old process exiting cannot clobber generation 2
            manager.loadExisting("hist-1", AntigravitySessionManager.Options(cwd = "/workspace"), preserveExistingItems = true)
            waitUntil { manager.state.value.status == SessionStatus.Running }
            assertEquals(SessionStatus.Running, manager.state.value.status)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `burst streaming chunks flush losslessly and cap live tool output and revert snapshots`() = runBlocking {
        val proc = FakeAcpProcess()
        val finishTurnGate = java.util.concurrent.CountDownLatch(1)
        proc.startLoop { line, send ->
            if (handleHandshake(line, send)) return@startLoop
            val obj = Json.parseToJsonElement(line).jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: return@startLoop
            if (obj["method"]?.jsonPrimitive?.content == "session/prompt") {
                // 1) Burst 150 tiny thought chunks + 150 tiny text chunks (exercising StringBuilder + 32ms coalescer)
                repeat(150) { i ->
                    send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"t$i "}}}}""")
                }
                repeat(150) { i ->
                    send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"m$i "}}}}""")
                }
                // 2) Oversized live tool output (20 KB -> must stay capped <= 8192 + prefix while running)
                val bigOut = "x".repeat(20_000)
                send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call","toolCallId":"tc-big","title":"Run log","kind":"execute","status":"in_progress","content":[{"type":"content","content":{"type":"text","text":"$bigOut"}}]}}}""")
                // 3) 45 edit tool calls with snapshots -> LRU cap (40) must evict oldest
                repeat(45) { idx ->
                    send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call","toolCallId":"tc-edit-$idx","title":"Edit f$idx.kt","kind":"edit","status":"completed","content":[{"type":"diff","path":"/workspace/f$idx.kt","oldText":"old-$idx","newText":"new-$idx"}]}}}""")
                }
                // Wait until test asserts liveToolOutput cap before completing turn
                finishTurnGate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }
        }

        val manager = AntigravitySessionManager(processLauncher = { proc })
        try {
            manager.startNew(AntigravitySessionManager.Options(cwd = "/workspace"))
            waitUntil { manager.state.value.status == SessionStatus.Running }

            assertTrue(manager.sendPrompt("Burst test"))
            waitUntil { manager.state.value.liveToolOutput["tc-big"] != null }
            val bigLive = manager.state.value.liveToolOutput["tc-big"]
            assertTrue("live tool output must be capped", bigLive != null && bigLive.length <= 8_210)

            finishTurnGate.countDown()
            waitUntil { !manager.state.value.busy && manager.state.value.lastTurnEnd != null }

            val st = manager.state.value
            val expectedThought = (0 until 150).joinToString("") { "t$it " }
            val expectedText = (0 until 150).joinToString("") { "m$it " }
            assertEquals(expectedThought, st.items.filterIsInstance<ChatItem.Thinking>().single().text)
            assertEquals(expectedText, st.items.filterIsInstance<ChatItem.AssistantText>().single().text)
            assertTrue("streaming buffers must be empty after turn end", st.streamingText.isEmpty() && st.streamingThinking.isEmpty())
            assertTrue("liveToolOutput must be cleared on turn end", st.liveToolOutput.isEmpty())

            val allEditIds = (0 until 45).map { "tc-edit-$it" }
            val kept = allEditIds.filter { manager.hasRevertSnapshot(it) }
            assertEquals("LRU snapshot cache must cap at 40 entries", 40, kept.size)
            assertTrue("newest snapshot must be retained", "tc-edit-44" in kept)
            assertTrue("oldest snapshot must be evicted", "tc-edit-0" !in kept)
        } finally {
            finishTurnGate.countDown()
            manager.close()
        }
    }
}
