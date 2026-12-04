package dev.min.code.ui.session

import dev.min.code.core.antigravity.AntigravityConfigStore
import dev.min.code.core.antigravity.AntigravitySessionManager
import dev.min.code.core.engine.Choice
import dev.min.code.core.engine.EngineCapabilities
import dev.min.code.core.engine.SlashCommandView
import dev.min.code.core.json.int
import dev.min.code.core.json.str
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AntigravitySlashAndConfigTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `activeSlashToken closes after space, supports chained commands, and ignores paths`() {
        assertEquals(ActiveSlashToken(0, ""), activeSlashToken("/"))
        assertEquals(ActiveSlashToken(0, "go"), activeSlashToken("/go"))
        // Typing space after command closes the slash menu so arguments can be typed cleanly
        assertNull(activeSlashToken("/goal "))
        assertNull(activeSlashToken("/goal refactor login"))
        // Chained Antigravity commands like `/plan /grill-me`
        assertEquals(ActiveSlashToken(6, "gr"), activeSlashToken("/plan /gr"))
        assertEquals("/plan /grill-me ", applySlashSuggestion("/plan /gr", "grill-me"))
        // Filesystem paths or mid-sentence slash never trigger the popup
        assertNull(activeSlashToken("/workspace/src"))
        assertNull(activeSlashToken("check /etc/hosts"))
        assertNull(activeSlashToken("hello /plan"))
    }

    @Test
    fun `resolveSessionModel matches Antigravity ACP model catalog and routeSubmit routes local config commands`() {
        val models = listOf(
            Choice("gemini-4-neon", "Gemini 4 Neon"),
            Choice("gemini-4-carbon", "Gemini 4 Carbon"),
            Choice("claude-opus-5-5", "Claude Opus 5.5"),
        )
        assertEquals("gemini-4-neon", resolveSessionModel("neon", models, emptyList()))
        assertEquals("claude-opus-5-5", resolveSessionModel("opus", models, emptyList()))
        assertEquals("gemini-4-carbon", resolveSessionModel("Gemini 4 Carbon", models, emptyList()))

        val agyCommands = listOf("goal", "plan", "swarm", "compact", "mode", "mcp", "memory", "skills", "login")
            .map { SlashCommandView(it, null) }
        assertEquals(
            SubmitRoute.SendMessage,
            routeSubmit("/goal build feature", EngineCapabilities.Antigravity, agyCommands, emptyList(), models),
        )
        assertEquals(
            SubmitRoute.Local(LocalSlash.PERMISSION),
            routeSubmit("/mode", EngineCapabilities.Antigravity, agyCommands, emptyList(), models),
        )
        assertEquals(
            SubmitRoute.Local(LocalSlash.MCP),
            routeSubmit("/mcp", EngineCapabilities.Antigravity, agyCommands, emptyList(), models),
        )
        assertEquals(
            SubmitRoute.Local(LocalSlash.LOGIN),
            routeSubmit("/login", EngineCapabilities.Antigravity, agyCommands, emptyList(), models),
        )
        assertEquals(
            SubmitRoute.SetModel("gemini-4-neon"),
            routeSubmit("/model neon", EngineCapabilities.Antigravity, agyCommands, emptyList(), models),
        )
    }

    @Test
    fun `AntigravitySessionManager normalizes PascalCase tool inputs to standard Min tool view keys`() {
        val bashIn = AntigravitySessionManager.mergeToolInput(
            existing = null,
            rawInput = buildJsonObject {
                put("CommandLine", JsonPrimitive("ls -la"))
                put("toolSummary", JsonPrimitive("List workspace files"))
            },
            locations = null,
            diffs = emptyList(),
            title = null,
            canonicalName = "Bash",
        )
        assertEquals("ls -la", bashIn.str("command"))
        assertEquals("List workspace files", bashIn.str("description"))

        val readIn = AntigravitySessionManager.mergeToolInput(
            existing = null,
            rawInput = buildJsonObject {
                put("Path", JsonPrimitive("/workspace/Main.kt"))
                put("StartLine", JsonPrimitive(11))
                put("EndLine", JsonPrimitive(20))
            },
            locations = null,
            diffs = emptyList(),
            title = null,
            canonicalName = "Read",
        )
        assertEquals("/workspace/Main.kt", readIn.str("file_path"))
        assertEquals(10, readIn.int("offset"))
        assertEquals(10, readIn.int("limit"))
    }

    @Test
    fun `AntigravityConfigStore manages MCP, memory, skills, and enforces path confinement on revert`() = runBlocking {
        val linux = temp.newFolder("linux")
        val store = AntigravityConfigStore { linux }

        // 1. MCP CRUD preserves unrelated keys
        val mcpFile = File(linux, AntigravityConfigStore.MCP_CONFIG_REL).apply {
            parentFile?.mkdirs()
            writeText("""{"extraTopKey":"keep","mcpServers":{}}""")
        }
        assertTrue(
            store.saveMcpServer(
                AntigravityConfigStore.McpServerEntry(
                    name = "fs",
                    type = AntigravityConfigStore.TYPE_STDIO,
                    command = "npx",
                    args = listOf("-y", "server-fs"),
                ),
            ).isSuccess,
        )
        val loaded = store.loadMcpServers()
        assertEquals(1, loaded.size)
        assertEquals("fs", loaded.first().name)
        assertTrue(mcpFile.readText().contains("\"extraTopKey\""))
        assertTrue(store.deleteMcpServer("fs").isSuccess)
        assertTrue(store.loadMcpServers().isEmpty())

        // 2. Memory read/write
        assertTrue(store.writeMemory(AntigravityConfigStore.MemoryTarget.PROJECT_AGENTS, "/workspace/demo", "# Rules").isSuccess)
        assertEquals("# Rules", store.readMemory(AntigravityConfigStore.MemoryTarget.PROJECT_AGENTS, "/workspace/demo"))

        // 3. Skill frontmatter discovery
        val skillFile = File(linux, "root/.agents/skills/my-skill/SKILL.md").apply {
            parentFile?.mkdirs()
            writeText("---\nname: my-skill\ndescription: Does magic\n---\nBody")
        }
        assertTrue(skillFile.isFile)
        val skills = store.listSkills("/workspace/demo")
        assertEquals(1, skills.size)
        assertEquals("my-skill", skills.first().name)
        assertEquals("Does magic", skills.first().description)

        // 4. Revert restores old content, deletes newly created file, and rejects path traversal
        val target = File(linux, "workspace/demo/a.txt").apply {
            parentFile?.mkdirs()
            writeText("modified")
        }
        assertTrue(store.restoreGuestFile("/workspace/demo/a.txt", "original"))
        assertEquals("original", target.readText())
        assertTrue(store.restoreGuestFile("/workspace/demo/a.txt", null))
        assertFalse(target.exists())

        val outside = temp.newFile("outside_secret.txt").apply { writeText("do-not-touch") }
        assertFalse(store.restoreGuestFile("/../../${outside.name}", "pwned"))
        assertEquals("do-not-touch", outside.readText())
    }
}
