package dev.min.code.core.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * 把设计 §3.8 的能力位表钉住：32 项 × 3 引擎，一格不差。
 * 改一格要同时改这里，审查时一眼看得到「谁的什么能力变了」。
 */
class EngineCapabilitiesTest {
    /** 行 = 能力位；列 = Claude Code / Codex（现状） / Min Agent */
    private val table: List<Pair<String, Triple<String, String, String>>> = listOf(
        "maxConcurrent" to Triple("3", "1", "6"),
        "images" to Triple("true", "false", "true"),
        "busySend" to Triple("Steer", "Queue", "Steer"),
        "withdrawQueued" to Triple("true", "true", "true"),
        "withdrawInFlight" to Triple("true", "false", "false"),
        "interruptTurn" to Triple("true", "true", "true"),
        "resume" to Triple("Prompted", "Prompted", "Native"),
        "approvalAlways" to Triple("true", "true", "true"),
        "questions" to Triple("true", "false", "true"),
        "planMode" to Triple("true", "false", "true"),
        "modelHotSwap" to Triple("true", "true", "true"),
        "effortHotSwap" to Triple("false", "true", "true"),
        "cwdChange" to Triple("true", "true", "true"),
        "userShell" to Triple("true", "false", "false"),
        "checkpointRevert" to Triple("true", "false", "true"),
        "subagents" to Triple("true", "false", "true"),
        "subagentDirectMessage" to Triple("false", "false", "true"),
        "backgroundTasks" to Triple("true", "false", "true"),
        "cost" to Triple("true", "false", "true"),
        "cacheStats" to Triple("false", "false", "true"),
        "liveTitle" to Triple("true", "false", "false"),
        "exportImport" to Triple("true", "false", "false"),
        "processOutput" to Triple("true", "true", "false"),
        "resumeAdvice" to Triple("false", "false", "true"),
        "recap" to Triple("false", "false", "true"),
        "rewind" to Triple("false", "false", "true"),
        "mcpServers" to Triple("false", "false", "true"),
        "workspaceTrust" to Triple("false", "false", "true"),
        "team" to Triple("false", "false", "true"),
        "autoReview" to Triple("false", "false", "true"),
        "schedule" to Triple("false", "false", "true"),
        "claudeConfigFiles" to Triple("Full", "None", "Partial"),
        "advisor" to Triple("false", "false", "true"),
        // 会话分支（内核 SessionHub.branch）：抽屉行菜单的「从这里分支」
        "branch" to Triple("false", "false", "true"),
        "addDirectory" to Triple("false", "false", "true"),
    )

    @Test
    fun `the table has the 35 rows the design lists and covers every field`() {
        assertEquals(35, table.size)
        val fields = EngineCapabilities::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) }
            .map { it.name }
        assertEquals("toTable 要和字段一一对应：加了字段不加行会在这里挂", fields, EngineCapabilities.ClaudeCode.toTable().map { it.first })
        assertEquals(table.map { it.first }, EngineCapabilities.ClaudeCode.toTable().map { it.first })
    }

    @Test
    fun `Claude Code column`() = assertColumn(EngineCapabilities.ClaudeCode) { it.first }

    @Test
    fun `Codex column is the B8 end state - turn interrupt wired, resume by continue prompt`() =
        assertColumn(EngineCapabilities.Codex) { it.second }

    @Test
    fun `Min Agent column`() = assertColumn(EngineCapabilities.MinAgent) { it.third }

    private fun assertColumn(caps: EngineCapabilities, cell: (Triple<String, String, String>) -> String) {
        val actual = caps.toTable().toMap()
        for ((row, cells) in table) assertEquals("能力位 $row", cell(cells), actual[row])
    }

    @Test
    fun `the pre-B8 Codex differs from today's only in the two cells the design marks B8`() {
        val before = EngineCapabilities.CodexWithoutInterrupt.toTable().toMap()
        val after = EngineCapabilities.Codex.toTable().toMap()
        val changed = after.filter { (k, v) -> before[k] != v }
        assertEquals(mapOf("interruptTurn" to "true", "resume" to "Prompted"), changed)
    }

    @Test
    fun `of maps every engine kind to its column`() {
        assertEquals(EngineCapabilities.ClaudeCode, EngineCapabilities.of(EngineKind.ClaudeCode))
        assertEquals(EngineCapabilities.Codex, EngineCapabilities.of(EngineKind.Codex))
        assertEquals(EngineCapabilities.MinAgent, EngineCapabilities.of(EngineKind.MinAgent))
        assertEquals(EngineCapabilities.Antigravity, EngineCapabilities.of(EngineKind.Antigravity))
    }

    @Test
    fun `Antigravity column covers full ACP capabilities`() {
        val agy = EngineCapabilities.Antigravity
        assertEquals(3, agy.maxConcurrent)
        assertTrue(agy.images)
        assertEquals(BusySend.Steer, agy.busySend)
        assertTrue(agy.interruptTurn)
        assertEquals(ResumeSupport.Prompted, agy.resume)
        assertTrue(agy.approvalAlways && agy.questions && agy.planMode)
        assertTrue(agy.modelHotSwap && agy.effortHotSwap && agy.cwdChange && agy.userShell)
        assertTrue(agy.cost && agy.cacheStats && agy.checkpointRevert && agy.liveTitle && agy.processOutput && agy.addDirectory)
        assertEquals(ConfigFiles.Partial, agy.claudeConfigFiles)
    }

    // ---------------------------------------------------------------- 能力位与命令一一对应

    private fun cmd(c: SessionCommand) = c

    @Test
    fun `commands tied to a capability bit are gated by it`() {
        val min = EngineCapabilities.MinAgent
        val codex = EngineCapabilities.Codex
        assertTrue("Min 经内核 changeSettings(cwd) 换会话目录", min.supports(SessionCommand.SetCwd("1", "/x")))
        assertTrue(codex.supports(SessionCommand.SetCwd("1", "/x")))
        assertTrue("Min 的内核有 /add-dir（附加目录，只授予文件访问）", min.supports(SessionCommand.AddDirectory("1", "/x")))
        assertFalse("CC 的 /add-dir 在它自己的 CLI 里", EngineCapabilities.ClaudeCode.supports(SessionCommand.AddDirectory("1", "/x")))
        assertFalse(codex.supports(SessionCommand.AddDirectory("1", "/x")))
        assertFalse(min.supports(SessionCommand.RunShell("1", "ls")))
        assertFalse(codex.supports(SessionCommand.Revert("1", "tu")))
        assertTrue("Min 的撤销走内核编辑记录", min.supports(SessionCommand.Revert("1", "tu")))
        assertTrue(EngineCapabilities.ClaudeCode.supports(SessionCommand.Revert("1", "tu")))
        assertFalse(codex.supports(SessionCommand.StopSubagent("1", "th")))
        assertTrue(min.supports(SessionCommand.StopSubagent("1", "th")))
        assertFalse(codex.supports(SessionCommand.StopTask("1", "t")))
        assertFalse(EngineCapabilities.CodexWithoutInterrupt.supports(SessionCommand.Resume("1", "o")))
        assertTrue(min.supports(SessionCommand.Resume("1", "o")))
        assertTrue(codex.supports(SessionCommand.Resume("1", "o")))
    }

    @Test
    fun `send is gated by images and by subagent support`() {
        val pic = UserInput("看这个", listOf(ImageInput("image/png", "AAAA")))
        assertFalse(EngineCapabilities.Codex.supports(SessionCommand.Send("1", pic)))
        assertTrue(EngineCapabilities.MinAgent.supports(SessionCommand.Send("1", pic)))
        val toThread = SessionCommand.Send("1", UserInput("hi"), SendTarget.Subagent("th"))
        assertFalse(EngineCapabilities.Codex.supports(toThread))
        assertTrue(EngineCapabilities.ClaudeCode.supports(toThread))
    }

    @Test
    fun `question answers need question support but approvals never do`() {
        val ans = SessionCommand.Answer("1", "q", InteractionAnswer.Answer(emptyList()))
        val decline = SessionCommand.Answer("1", "q", InteractionAnswer.Decline)
        val choose = SessionCommand.Answer("1", "a", InteractionAnswer.Choose(ApprovalOption.ALLOW))
        assertFalse(EngineCapabilities.Codex.supports(ans))
        assertFalse(EngineCapabilities.Codex.supports(decline))
        assertTrue(EngineCapabilities.Codex.supports(choose))
        assertTrue(EngineCapabilities.MinAgent.supports(ans))
    }

    @Test
    fun `stop, rename, refresh and the restart-path settings are accepted by every engine`() {
        for (caps in listOf(EngineCapabilities.ClaudeCode, EngineCapabilities.Codex, EngineCapabilities.MinAgent, EngineCapabilities.Antigravity)) {
            assertTrue(caps.supports(SessionCommand.Interrupt("1")))
            assertTrue(caps.supports(SessionCommand.Rename("1", "t")))
            assertTrue(caps.supports(SessionCommand.Refresh("1", setOf(RefreshTarget.Models))))
            assertTrue(caps.supports(cmd(SessionCommand.SetEffort("1", "high"))))
            assertTrue(caps.supports(SessionCommand.SetMode("1", "default")))
        }
    }
}
