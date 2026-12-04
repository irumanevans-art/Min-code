package dev.min.code.core.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AntigravityAcpProtocolTest {

    @Test
    fun `initializeRequest encodes ACP protocolVersion 1 and elicitation form capability`() {
        val raw = AntigravityAcpProtocol.initializeRequest(1L, "2.1.40")
        val obj = Json.parseToJsonElement(raw).jsonObject
        assertEquals("2.0", obj["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals("initialize", obj["method"]?.jsonPrimitive?.content)
        val params = obj["params"]!!.jsonObject
        assertEquals("1", params["protocolVersion"]?.jsonPrimitive?.content)
        assertNotNull(params["clientCapabilities"]?.jsonObject?.get("elicitation")?.jsonObject?.get("form"))
        assertEquals("Min", params["clientInfo"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
    }

    @Test
    fun `parseInitializeResult and parseSessionListPage decode capabilities and nextCursor`() {
        val initObj = Json.parseToJsonElement(
            """{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"promptCapabilities":{"image":true}}}""",
        ).jsonObject
        val init = AntigravityAcpProtocol.parseInitializeResult(initObj)
        assertEquals(1, init.protocolVersion)
        assertTrue(init.loadSession)
        assertTrue(init.supportsImage)

        val pageObj = Json.parseToJsonElement(
            """{"sessions":[{"sessionId":"s1","cwd":"/workspace/a","title":"First"}],"nextCursor":"cur-2"}""",
        ).jsonObject
        val page = AntigravityAcpProtocol.parseSessionListPage(pageObj)
        assertEquals(1, page.sessions.size)
        assertEquals("cur-2", page.nextCursor)
    }

    @Test
    fun `sessionPromptRequest encodes images before text and image replay chunk preserves placeholder`() {
        val raw = AntigravityAcpProtocol.sessionPromptRequest(
            id = 7L,
            sessionId = "sess-1",
            text = "inspect this",
            images = listOf(PromptImage("image/png", "QUFB")),
        )
        val prompt = Json.parseToJsonElement(raw).jsonObject["params"]!!.jsonObject["prompt"]!!.jsonArray
        assertEquals(2, prompt.size)
        assertEquals("image", prompt[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("text", prompt[1].jsonObject["type"]?.jsonPrimitive?.content)

        val replayImg = """
            {"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"user_message_chunk","content":{"type":"image","mimeType":"image/png"}}}}
        """.trimIndent()
        val parsed = AntigravityAcpProtocol.parseLine(replayImg) as AcpIncoming.SessionUpdate
        val chunk = parsed.update as AcpSessionUpdate.UserMessageChunk
        assertTrue(chunk.text.contains("image/png"))
    }

    @Test
    fun `decodes permission request and encodes selected or cancelled outcome`() {
        val incoming = """
            {
              "jsonrpc": "2.0",
              "id": 42,
              "method": "session/request_permission",
              "params": {
                "sessionId": "s-1",
                "toolCall": {
                  "toolCallId": "tc-1",
                  "title": "Run pytest",
                  "kind": "execute",
                  "rawInput": { "CommandLine": "pytest -q" },
                  "locations": [{ "path": "/workspace/test_a.py" }]
                },
                "options": [
                  { "optionId": "allow_once", "name": "Allow once", "kind": "allow_once" },
                  { "optionId": "allow_always", "name": "Always allow", "kind": "allow_always" },
                  { "optionId": "reject_once", "name": "Reject", "kind": "reject_once" }
                ]
              }
            }
        """.trimIndent()

        val parsed = AntigravityAcpProtocol.parseLine(incoming) as AcpIncoming.PermissionRequest
        assertEquals("42", parsed.rpcId.content)
        assertEquals("tc-1", parsed.toolCallId)
        assertEquals(3, parsed.options.size)

        val selectedRaw = AntigravityAcpProtocol.permissionSelectedResponse(parsed.rpcId, "allow_always")
        val selectedOutcome = Json.parseToJsonElement(selectedRaw).jsonObject["result"]!!.jsonObject["outcome"]!!.jsonObject
        assertEquals("selected", selectedOutcome["outcome"]?.jsonPrimitive?.content)
        assertEquals("allow_always", selectedOutcome["optionId"]?.jsonPrimitive?.content)

        val cancelledRaw = AntigravityAcpProtocol.permissionCancelledResponse(parsed.rpcId)
        val cancelledOutcome = Json.parseToJsonElement(cancelledRaw).jsonObject["result"]!!.jsonObject["outcome"]!!.jsonObject
        assertEquals("cancelled", cancelledOutcome["outcome"]?.jsonPrimitive?.content)
    }

    @Test
    fun `decodes form elicitation request and formats tool call diff`() {
        val incoming = """
            {
              "jsonrpc": "2.0",
              "id": "el-9",
              "method": "elicitation/create",
              "params": {
                "sessionId": "s-1",
                "mode": "form",
                "message": "Choose target environment",
                "requestedSchema": {
                  "type": "object",
                  "required": ["env"],
                  "properties": {
                    "env": {
                      "type": "string",
                      "title": "Environment",
                      "oneOf": [
                        { "const": "staging", "title": "Staging" },
                        { "const": "prod", "title": "Production" }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val parsed = AntigravityAcpProtocol.parseLine(incoming) as AcpIncoming.ElicitationRequest
        assertEquals("el-9", parsed.rpcId.content)
        assertEquals(1, parsed.fields.size)
        assertTrue(parsed.fields.first().required)
        assertEquals(listOf("staging" to "Staging", "prod" to "Production"), parsed.fields.first().options)

        val reply = AntigravityAcpProtocol.elicitationAcceptResponse(
            parsed.rpcId,
            buildJsonObject { put("env", JsonPrimitive("staging")) },
        )
        assertEquals("accept", Json.parseToJsonElement(reply).jsonObject["result"]!!.jsonObject["action"]?.jsonPrimitive?.content)

        val diff = AcpDiff("/workspace/Main.kt", "val x = 1\n", "val x = 2\n")
        val formatted = AntigravityAcpProtocol.formatUnifiedDiff(diff)
        assertTrue(formatted.contains("-val x = 1") && formatted.contains("+val x = 2"))

        val errResp = AntigravityAcpProtocol.rpcErrorResponse(JsonPrimitive(5), -32601, "Unsupported")
        assertEquals("-32601", Json.parseToJsonElement(errResp).jsonObject["error"]!!.jsonObject["code"]?.jsonPrimitive?.content)
        assertFalse(errResp.contains("\"result\""))
    }

    @Test
    fun `formatUnifiedDiff computes minimal line-level hunk diff and marks new files`() {
        val oldLines = (1..20).joinToString("\n") { "line $it" } + "\n"
        val newLines = (1..20).joinToString("\n") { if (it == 10) "line 10 EDITED" else "line $it" } + "\n"
        val unified = AntigravityAcpProtocol.formatUnifiedDiff(AcpDiff("/workspace/a.kt", oldLines, newLines))

        assertTrue("Must contain only the single changed removal", unified.contains("-line 10\n"))
        assertTrue("Must contain only the single changed addition", unified.contains("+line 10 EDITED"))
        assertFalse("Unchanged distant lines must be elided", unified.contains("line 1\n"))
        assertFalse("Unchanged distant lines must be elided", unified.contains("line 20"))
        assertTrue("Context around line 10 must be preserved", unified.contains(" line 9\n") && unified.contains(" line 11"))

        val created = AntigravityAcpProtocol.formatUnifiedDiff(AcpDiff("/workspace/new.kt", null, "hello\nworld\n"))
        assertTrue(created.startsWith("new file mode 100644\n--- /dev/null\n+++ b/workspace/new.kt"))
        assertTrue(created.contains("+hello\n+world"))
    }

    @Test
    fun `parses prompt usage, tier metadata, and encodes session mcpServers`() {
        val promptResp = Json.parseToJsonElement(
            """{"stopReason":"end_turn","usage":{"inputTokens":18900,"outputTokens":1170,"cachedReadTokens":31338,"cachedWriteTokens":0,"thoughtTokens":808,"totalTokens":51408}}""",
        ).jsonObject
        val parsed = AntigravityAcpProtocol.parsePromptResult(promptResp)
        assertEquals("end_turn", parsed.stopReason)
        assertEquals(18900, parsed.inputTokens)
        assertEquals(1170, parsed.outputTokens)
        assertEquals(31338, parsed.cachedReadTokens)
        assertEquals(808, parsed.thoughtTokens)

        val setupObj = Json.parseToJsonElement(
            """{"sessionId":"s-9","_meta":{"antigravity":{"tier":{"name":"Google AI Ultra","id":"g1-ultra-tier"}}}}""",
        ).jsonObject
        assertEquals("Google AI Ultra", AntigravityAcpProtocol.parseSessionSetup(setupObj).tierName)

        val newReq = AntigravityAcpProtocol.sessionNewRequest(
            id = 2L,
            cwd = "/workspace",
            mcpServers = listOf(AcpMcpServer(name = "min-device", type = "http", url = "http://127.0.0.1:9999/mcp")),
        )
        val servers = Json.parseToJsonElement(newReq).jsonObject["params"]!!.jsonObject["mcpServers"]!!.jsonArray
        assertEquals(1, servers.size)
        assertEquals("min-device", servers[0].jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("http://127.0.0.1:9999/mcp", servers[0].jsonObject["url"]?.jsonPrimitive?.content)
    }
}
