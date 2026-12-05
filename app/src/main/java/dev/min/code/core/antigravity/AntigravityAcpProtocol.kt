package dev.min.code.core.antigravity

import dev.min.code.core.json.arr
import dev.min.code.core.json.bool
import dev.min.code.core.json.int
import dev.min.code.core.json.long
import dev.min.code.core.json.obj
import dev.min.code.core.json.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Antigravity CLI (`agy acp --stdio`) 的 ACP v1 JSON-RPC 2.0 线协议编解码。
 *
 * 纯 Kotlin，无 Android 依赖。字段名逐一核对自 `agy acp` 1.5.x 实测握手与官方 ACP v1 schema。
 */
object AntigravityAcpProtocol {

    const val PROTOCOL_VERSION = 1
    const val ERROR_AUTH_REQUIRED = -32000

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ---------------------------------------------------------------- 出站请求 / 通知

    fun initializeRequest(id: Long, clientVersion: String): String = encode(
        rpcRequest(id, "initialize") {
            put("protocolVersion", PROTOCOL_VERSION)
            put("clientCapabilities", buildJsonObject {
                put("fs", buildJsonObject {
                    put("readTextFile", false)
                    put("writeTextFile", false)
                })
                put("terminal", false)
                put("elicitation", buildJsonObject {
                    put("form", buildJsonObject {})
                })
            })
            put("clientInfo", buildJsonObject {
                put("name", "Min")
                put("version", clientVersion)
            })
        },
    )

    fun authenticateRequest(id: Long, methodId: String): String = encode(
        rpcRequest(id, "authenticate") {
            put("methodId", methodId)
        },
    )

    fun logoutRequest(id: Long): String = encode(rpcRequest(id, "auth/logout") {})

    fun sessionNewRequest(
        id: Long,
        cwd: String,
        additionalDirectories: List<String> = emptyList(),
        mcpServers: List<AcpMcpServer> = emptyList(),
    ): String = encode(
        rpcRequest(id, "session/new") {
            put("cwd", cwd)
            put("mcpServers", encodeMcpServers(mcpServers))
            if (additionalDirectories.isNotEmpty()) {
                put("additionalDirectories", buildJsonArray { additionalDirectories.forEach { add(JsonPrimitive(it)) } })
            }
        },
    )

    fun sessionLoadRequest(
        id: Long,
        sessionId: String,
        cwd: String,
        additionalDirectories: List<String> = emptyList(),
        mcpServers: List<AcpMcpServer> = emptyList(),
    ): String = encode(
        rpcRequest(id, "session/load") {
            put("sessionId", sessionId)
            put("cwd", cwd)
            put("mcpServers", encodeMcpServers(mcpServers))
            if (additionalDirectories.isNotEmpty()) {
                put("additionalDirectories", buildJsonArray { additionalDirectories.forEach { add(JsonPrimitive(it)) } })
            }
        },
    )

    fun sessionResumeRequest(
        id: Long,
        sessionId: String,
        cwd: String,
        mcpServers: List<AcpMcpServer> = emptyList(),
    ): String = encode(
        rpcRequest(id, "session/resume") {
            put("sessionId", sessionId)
            put("cwd", cwd)
            put("mcpServers", encodeMcpServers(mcpServers))
        },
    )

    private fun encodeMcpServers(servers: List<AcpMcpServer>): JsonArray = buildJsonArray {
        for (s in servers) {
            add(buildJsonObject {
                put("name", s.name)
                if (s.type == "http" || s.type == "sse") {
                    put("type", s.type)
                    put("url", s.url.orEmpty())
                    put("headers", buildJsonArray {
                        for ((k, v) in s.headers) {
                            add(buildJsonObject { put("name", k); put("value", v) })
                        }
                    })
                } else {
                    put("command", s.command.orEmpty())
                    put("args", buildJsonArray { s.args.forEach { add(JsonPrimitive(it)) } })
                    put("env", buildJsonArray {
                        for ((k, v) in s.env) {
                            add(buildJsonObject { put("name", k); put("value", v) })
                        }
                    })
                }
            })
        }
    }

    fun sessionListRequest(id: Long, cwd: String? = null, cursor: String? = null): String = encode(
        rpcRequest(id, "session/list") {
            cwd?.takeIf { it.isNotBlank() }?.let { put("cwd", it) }
            cursor?.takeIf { it.isNotBlank() }?.let { put("cursor", it) }
        },
    )

    fun sessionCloseRequest(id: Long, sessionId: String): String = encode(
        rpcRequest(id, "session/close") {
            put("sessionId", sessionId)
        },
    )

    fun sessionPromptRequest(
        id: Long,
        sessionId: String,
        text: String,
        images: List<PromptImage> = emptyList(),
    ): String = encode(
        rpcRequest(id, "session/prompt") {
            put("sessionId", sessionId)
            put("prompt", buildJsonArray {
                for (img in images) {
                    add(buildJsonObject {
                        put("type", "image")
                        put("mimeType", img.mimeType)
                        put("data", img.base64Data)
                    })
                }
                if (text.isNotEmpty() || images.isEmpty()) {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", text)
                    })
                }
            })
        },
    )

    fun sessionCancelNotification(sessionId: String): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/cancel")
            put("params", buildJsonObject { put("sessionId", sessionId) })
        },
    )

    fun setModeRequest(id: Long, sessionId: String, modeId: String): String = encode(
        rpcRequest(id, "session/set_mode") {
            put("sessionId", sessionId)
            put("modeId", modeId)
        },
    )

    fun setConfigOptionRequest(id: Long, sessionId: String, configId: String, value: String): String = encode(
        rpcRequest(id, "session/set_config_option") {
            put("sessionId", sessionId)
            put("configId", configId)
            put("value", value)
        },
    )

    // ---------------------------------------------------------------- 出站应答（回复服务端请求）

    fun permissionSelectedResponse(requestId: JsonPrimitive, optionId: String): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("result", buildJsonObject {
                put("outcome", buildJsonObject {
                    put("outcome", "selected")
                    put("optionId", optionId)
                })
            })
        },
    )

    fun permissionCancelledResponse(requestId: JsonPrimitive): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("result", buildJsonObject {
                put("outcome", buildJsonObject {
                    put("outcome", "cancelled")
                })
            })
        },
    )

    fun elicitationAcceptResponse(requestId: JsonPrimitive, content: JsonObject): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("result", buildJsonObject {
                put("action", "accept")
                put("content", content)
            })
        },
    )

    fun elicitationActionResponse(requestId: JsonPrimitive, action: String): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("result", buildJsonObject { put("action", action) })
        },
    )

    fun methodNotFoundResponse(requestId: JsonPrimitive, method: String): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", requestId)
            put("error", buildJsonObject {
                put("code", -32601)
                put("message", "Method not supported by client: $method")
            })
        },
    )

    // ---------------------------------------------------------------- 入站解码

    fun rpcErrorResponse(id: JsonPrimitive, code: Int, message: String): String = encode(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        },
    )

    fun parseLine(line: String): AcpIncoming? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val root = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
        val id = root["id"] as? JsonPrimitive
        val method = root.str("method")
        if (method != null) {
            val params = root.obj("params") ?: JsonObject(emptyMap())
            return if (id != null) parseServerRequest(id, method, params) else parseNotification(method, params)
        }
        if (id != null) {
            val error = root.obj("error")
            if (error != null) {
                return AcpIncoming.RpcError(
                    id = id.content,
                    code = error.int("code") ?: -1,
                    message = error.str("message") ?: "Unknown RPC error",
                )
            }
            return AcpIncoming.RpcResult(
                id = id.content,
                result = root.obj("result") ?: JsonObject(emptyMap()),
            )
        }
        return null
    }

    private fun parseServerRequest(id: JsonPrimitive, method: String, params: JsonObject): AcpIncoming = when (method) {
        "session/request_permission" -> parsePermissionRequest(id, params)
        "elicitation/create" -> parseElicitationRequest(id, params)
        else -> AcpIncoming.UnsupportedRequest(id, method)
    }

    private fun parsePermissionRequest(id: JsonPrimitive, params: JsonObject): AcpIncoming.PermissionRequest {
        val toolCall = params.obj("toolCall") ?: JsonObject(emptyMap())
        val options = params.arr("options").orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val optId = o.str("optionId") ?: return@mapNotNull null
            AcpPermissionOption(
                optionId = optId,
                name = o.str("name") ?: optId,
                kind = o.str("kind") ?: "allow_once",
            )
        }
        val locations = toolCall.arr("locations").orEmpty().mapNotNull { (it as? JsonObject)?.str("path") }
        val rawInput = toolCall.obj("rawInput") ?: JsonObject(emptyMap())
        return AcpIncoming.PermissionRequest(
            rpcId = id,
            sessionId = params.str("sessionId").orEmpty(),
            toolCallId = toolCall.str("toolCallId"),
            toolName = toolCall.str("name") ?: toolCall.str("kind") ?: "Tool",
            title = toolCall.str("title").orEmpty(),
            kind = toolCall.str("kind"),
            rawInput = rawInput,
            locations = locations,
            options = options,
        )
    }

    private fun parseElicitationRequest(id: JsonPrimitive, params: JsonObject): AcpIncoming.ElicitationRequest {
        val mode = params.str("mode") ?: "form"
        val message = params.str("message").orEmpty()
        val url = params.str("url")
        val schema = params.obj("requestedSchema")
        val fields = parseSchemaFields(schema)
        return AcpIncoming.ElicitationRequest(
            rpcId = id,
            sessionId = params.str("sessionId").orEmpty(),
            toolCallId = params.str("toolCallId"),
            mode = mode,
            message = message,
            url = url,
            fields = fields,
        )
    }

    private fun parseSchemaFields(schema: JsonObject?): List<AcpElicitationField> {
        val props = schema?.obj("properties") ?: return emptyList()
        val requiredSet = schema.arr("required").orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.toSet()
        return props.entries.map { (key, rawDef) ->
            val def = rawDef as? JsonObject ?: JsonObject(emptyMap())
            val type = def.str("type") ?: "string"
            val enumValues = def.arr("enum").orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            val itemsEnum = def.obj("items")?.arr("enum").orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
            val oneOfChoices = (def.arr("oneOf") ?: def.obj("items")?.arr("oneOf")).orEmpty().mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val constVal = obj.str("const") ?: return@mapNotNull null
                constVal to (obj.str("title") ?: constVal)
            }
            val options = when {
                oneOfChoices.isNotEmpty() -> oneOfChoices
                enumValues.isNotEmpty() -> enumValues.map { it to it }
                itemsEnum.isNotEmpty() -> itemsEnum.map { it to it }
                else -> emptyList()
            }
            AcpElicitationField(
                key = key,
                title = def.str("title") ?: key,
                description = def.str("description"),
                type = type,
                multiSelect = type == "array",
                required = key in requiredSet,
                options = options,
            )
        }
    }

    private fun parseNotification(method: String, params: JsonObject): AcpIncoming {
        if (method != "session/update") return AcpIncoming.Ignored
        val sessionId = params.str("sessionId").orEmpty()
        val update = params.obj("update") ?: return AcpIncoming.Ignored
        val kind = update.str("sessionUpdate") ?: return AcpIncoming.Ignored
        val parsed: AcpSessionUpdate = when (kind) {
            "user_message_chunk" -> AcpSessionUpdate.UserMessageChunk(extractChunkText(update))
            "agent_message_chunk" -> AcpSessionUpdate.AgentMessageChunk(extractChunkText(update))
            "agent_thought_chunk" -> AcpSessionUpdate.AgentThoughtChunk(extractChunkText(update))
            "tool_call" -> parseToolCall(update, isUpdate = false)
            "tool_call_update" -> parseToolCall(update, isUpdate = true)
            "plan" -> AcpSessionUpdate.Plan(
                entries = update.arr("entries").orEmpty().mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    AcpPlanEntry(
                        content = o.str("content") ?: return@mapNotNull null,
                        status = o.str("status") ?: "pending",
                        priority = o.str("priority"),
                    )
                },
            )
            "available_commands_update" -> AcpSessionUpdate.AvailableCommands(
                commands = update.arr("availableCommands").orEmpty().mapNotNull { el ->
                    val o = el as? JsonObject ?: return@mapNotNull null
                    val name = o.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    AcpSlashCommand(name = name, description = o.str("description"))
                },
            )
            "usage_update" -> {
                val costObj = update.obj("cost")
                AcpSessionUpdate.Usage(
                    used = update.long("used")?.toInt(),
                    size = update.long("size")?.toInt(),
                    costAmount = costObj?.get("amount")?.jsonPrimitive?.doubleOrNull,
                    costCurrency = costObj?.str("currency"),
                )
            }
            "session_info_update" -> AcpSessionUpdate.SessionInfo(
                title = update.str("title"),
                updatedAt = update.str("updatedAt"),
            )
            "current_mode_update" -> AcpSessionUpdate.CurrentMode(
                modeId = update.str("currentModeId").orEmpty(),
            )
            "config_option_update" -> AcpSessionUpdate.ConfigOptions(
                options = parseConfigOptions(update.arr("configOptions")),
            )
            else -> return AcpIncoming.Ignored
        }
        return AcpIncoming.SessionUpdate(sessionId, parsed)
    }

    private fun extractChunkText(update: JsonObject): String {
        val content = update.obj("content") ?: return ""
        return when (content.str("type")) {
            "text" -> content.str("text").orEmpty()
            "image" -> "[Image${content.str("mimeType")?.let { ": $it" }.orEmpty()}]"
            "resource_link" -> content.str("name")?.let { "[Attachment: $it]" } ?: content.str("uri").orEmpty()
            else -> content.str("text").orEmpty()
        }
    }

    private fun parseToolCall(update: JsonObject, isUpdate: Boolean): AcpSessionUpdate.ToolCallEvent {
        val contentArr = update.arr("content")
        val textParts = mutableListOf<String>()
        val diffs = mutableListOf<AcpDiff>()
        contentArr?.forEach { el ->
            val obj = el as? JsonObject ?: return@forEach
            when (obj.str("type")) {
                "content" -> {
                    val inner = obj.obj("content")
                    inner?.str("text")?.takeIf { it.isNotEmpty() }?.let(textParts::add)
                }
                "diff" -> {
                    val path = obj.str("path")
                    val newText = obj.str("newText")
                    if (path != null && newText != null) {
                        diffs += AcpDiff(path = path, oldText = obj.str("oldText"), newText = newText)
                    }
                }
            }
        }
        val locations = update.arr("locations")?.mapNotNull { (it as? JsonObject)?.str("path") }
        val rawOutput = update["rawOutput"]?.let(::renderJsonOutput)
        return AcpSessionUpdate.ToolCallEvent(
            isUpdate = isUpdate,
            toolCallId = update.str("toolCallId").orEmpty(),
            title = update.str("title"),
            name = update.str("name"),
            kind = update.str("kind"),
            status = update.str("status"),
            rawInput = update.obj("rawInput"),
            textOutput = textParts.takeIf { it.isNotEmpty() }?.joinToString("\n") ?: rawOutput,
            diffs = diffs,
            locations = locations,
        )
    }

    // ---------------------------------------------------------------- 结果解码

    fun parseInitializeResult(result: JsonObject): AcpInitializeResult {
        val caps = result.obj("agentCapabilities")
        val agentVersion = result.obj("agentInfo")?.str("version")?.takeIf { it.isNotBlank() }
        return AcpInitializeResult(
            protocolVersion = result.int("protocolVersion") ?: 0,
            loadSession = caps?.bool("loadSession") ?: false,
            supportsImage = caps?.obj("promptCapabilities")?.bool("image") ?: false,
            agentVersion = agentVersion,
        )
    }

    fun parseSessionListPage(result: JsonObject): AcpSessionListPage = AcpSessionListPage(
        sessions = parseSessionList(result),
        nextCursor = result.str("nextCursor")?.takeIf { it.isNotBlank() },
    )

    fun parseSessionSetup(result: JsonObject): AcpSessionSetup {
        val sessionId = result.str("sessionId").orEmpty()
        val configOptions = parseConfigOptions(result.arr("configOptions"))
        val modesObj = result.obj("modes")
        val modes = modesObj?.arr("availableModes").orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            AcpSelectChoice(id = id, name = o.str("name") ?: id, description = o.str("description"))
        }
        val modelsObj = result.obj("models")
        val models = modelsObj?.arr("availableModels").orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("modelId") ?: return@mapNotNull null
            AcpSelectChoice(id = id, name = o.str("name") ?: id, description = o.str("description"))
        }
        val tierName = parseTierName(result)
        return AcpSessionSetup(
            sessionId = sessionId,
            currentModeId = modesObj?.str("currentModeId"),
            availableModes = modes,
            currentModelId = modelsObj?.str("currentModelId"),
            availableModels = models,
            configOptions = configOptions,
            tierName = tierName,
        )
    }

    fun parseTierName(result: JsonObject): String? =
        result.obj("_meta")?.obj("antigravity")?.obj("tier")?.str("name")?.takeIf { it.isNotBlank() }

    fun parseConfigOptions(arr: JsonArray?): List<AcpConfigOption> = arr.orEmpty().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val choices = o.arr("options").orEmpty().mapNotNull { opt ->
            val optObj = opt as? JsonObject ?: return@mapNotNull null
            val value = optObj.str("value") ?: return@mapNotNull null
            AcpSelectChoice(id = value, name = optObj.str("name") ?: value, description = optObj.str("description"))
        }
        AcpConfigOption(
            id = id,
            name = o.str("name") ?: id,
            category = o.str("category"),
            currentValue = o.str("currentValue"),
            options = choices,
        )
    }

    fun parseSessionList(result: JsonObject): List<AcpSessionInfoItem> =
        result.arr("sessions").orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = o.str("sessionId") ?: return@mapNotNull null
            AcpSessionInfoItem(
                sessionId = id,
                cwd = o.str("cwd").orEmpty(),
                title = o.str("title"),
                updatedAt = o.str("updatedAt"),
            )
        }

    fun parsePromptStopReason(result: JsonObject): String = result.str("stopReason") ?: "end_turn"

    fun parsePromptResult(result: JsonObject): AcpPromptResult {
        val usage = result.obj("usage")
        return AcpPromptResult(
            stopReason = parsePromptStopReason(result),
            inputTokens = usage?.long("inputTokens")?.toInt(),
            outputTokens = usage?.long("outputTokens")?.toInt(),
            cachedReadTokens = usage?.long("cachedReadTokens")?.toInt(),
            cachedWriteTokens = usage?.long("cachedWriteTokens")?.toInt(),
            thoughtTokens = usage?.long("thoughtTokens")?.toInt(),
            totalTokens = usage?.long("totalTokens")?.toInt(),
        )
    }

    /**
     * 把 ACP 的 `Diff(path, oldText, newText)` 计算成真正的行级最小 unified diff（带 3 行上下文 hunk 折叠）：
     * - `oldText == null` 视为新建文件，输出 `new file mode 100644` 与 `--- /dev/null`，供改动浮层正确识别；
     * - 常规文件走 LCS 最小编辑序列，避免修改 1 行时整文件 `+500 −500`；
     * - 超大文件（`old * new > 400_000`）自动退回公共前后缀折叠，确保手机端不 OOM 不卡顿。
     */
    fun formatUnifiedDiff(diff: AcpDiff): String {
        val relPath = diff.path.removePrefix("/")
        val newLines = splitDiffLines(diff.newText)
        if (diff.oldText == null) {
            return buildString {
                append("new file mode 100644\n")
                append("--- /dev/null\n")
                append("+++ b/").append(relPath).append('\n')
                append("@@ -0,0 +1,").append(newLines.size).append(" @@\n")
                for (line in newLines) append('+').append(line).append('\n')
            }.trimEnd('\n')
        }
        val oldLines = splitDiffLines(diff.oldText)
        val ops = computeLineDiffOps(oldLines, newLines)
        val hunks = groupIntoHunks(ops, contextLines = DIFF_CONTEXT_LINES)
        if (hunks.isEmpty()) {
            return "--- a/$relPath\n+++ b/$relPath"
        }
        return buildString {
            append("--- a/").append(relPath).append('\n')
            append("+++ b/").append(relPath).append('\n')
            for (hunk in hunks) {
                append("@@ -").append(hunk.oldStart).append(',').append(hunk.oldCount)
                    .append(" +").append(hunk.newStart).append(',').append(hunk.newCount)
                    .append(" @@\n")
                for (op in hunk.ops) {
                    append(op.prefix).append(op.line).append('\n')
                }
            }
        }.trimEnd('\n')
    }

    private const val DIFF_CONTEXT_LINES = 3
    private const val MAX_LCS_CELLS = 400_000

    private data class DiffOp(val prefix: Char, val line: String)
    private data class DiffHunk(
        val oldStart: Int,
        val oldCount: Int,
        val newStart: Int,
        val newCount: Int,
        val ops: List<DiffOp>,
    )

    private fun splitDiffLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val trimmed = if (normalized.endsWith('\n')) normalized.dropLast(1) else normalized
        return if (trimmed.isEmpty()) listOf("") else trimmed.split('\n')
    }

    private fun computeLineDiffOps(oldLines: List<String>, newLines: List<String>): List<DiffOp> {
        var prefix = 0
        val minLen = minOf(oldLines.size, newLines.size)
        while (prefix < minLen && oldLines[prefix] == newLines[prefix]) prefix++
        var suffix = 0
        while (
            suffix < oldLines.size - prefix &&
            suffix < newLines.size - prefix &&
            oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
        ) {
            suffix++
        }

        val midOld = oldLines.subList(prefix, oldLines.size - suffix)
        val midNew = newLines.subList(prefix, newLines.size - suffix)
        val out = ArrayList<DiffOp>(oldLines.size + newLines.size)
        for (i in 0 until prefix) out += DiffOp(' ', oldLines[i])

        if (midOld.isEmpty()) {
            midNew.forEach { out += DiffOp('+', it) }
        } else if (midNew.isEmpty()) {
            midOld.forEach { out += DiffOp('-', it) }
        } else if (midOld.size.toLong() * midNew.size.toLong() <= MAX_LCS_CELLS) {
            val m = midOld.size
            val n = midNew.size
            val dp = Array(m + 1) { IntArray(n + 1) }
            for (i in m - 1 downTo 0) {
                for (j in n - 1 downTo 0) {
                    dp[i][j] = if (midOld[i] == midNew[j]) dp[i + 1][j + 1] + 1
                    else maxOf(dp[i + 1][j], dp[i][j + 1])
                }
            }
            var i = 0
            var j = 0
            while (i < m && j < n) {
                when {
                    midOld[i] == midNew[j] -> {
                        out += DiffOp(' ', midOld[i])
                        i++; j++
                    }
                    dp[i + 1][j] >= dp[i][j + 1] -> {
                        out += DiffOp('-', midOld[i])
                        i++
                    }
                    else -> {
                        out += DiffOp('+', midNew[j])
                        j++
                    }
                }
            }
            while (i < m) { out += DiffOp('-', midOld[i]); i++ }
            while (j < n) { out += DiffOp('+', midNew[j]); j++ }
        } else {
            midOld.forEach { out += DiffOp('-', it) }
            midNew.forEach { out += DiffOp('+', it) }
        }

        for (i in oldLines.size - suffix until oldLines.size) out += DiffOp(' ', oldLines[i])
        return out
    }

    private fun groupIntoHunks(ops: List<DiffOp>, contextLines: Int): List<DiffHunk> {
        val changeIndices = ops.indices.filter { ops[it].prefix != ' ' }
        if (changeIndices.isEmpty()) return emptyList()

        // 预先记录每条 op 对应的 1-based 旧/新行号起点
        val oldLineAt = IntArray(ops.size)
        val newLineAt = IntArray(ops.size)
        var oldCur = 1
        var newCur = 1
        for (idx in ops.indices) {
            oldLineAt[idx] = oldCur
            newLineAt[idx] = newCur
            when (ops[idx].prefix) {
                ' ' -> { oldCur++; newCur++ }
                '-' -> oldCur++
                '+' -> newCur++
            }
        }

        val ranges = mutableListOf<IntRange>()
        var curStart = (changeIndices.first() - contextLines).coerceAtLeast(0)
        var curEnd = (changeIndices.first() + contextLines).coerceAtMost(ops.lastIndex)
        for (ci in changeIndices.drop(1)) {
            val s = (ci - contextLines).coerceAtLeast(0)
            val e = (ci + contextLines).coerceAtMost(ops.lastIndex)
            if (s <= curEnd + 1) {
                curEnd = maxOf(curEnd, e)
            } else {
                ranges += curStart..curEnd
                curStart = s
                curEnd = e
            }
        }
        ranges += curStart..curEnd

        return ranges.map { range ->
            val slice = ops.subList(range.first, range.last + 1)
            val oldCount = slice.count { it.prefix != '+' }
            val newCount = slice.count { it.prefix != '-' }
            DiffHunk(
                oldStart = oldLineAt[range.first],
                oldCount = oldCount,
                newStart = newLineAt[range.first],
                newCount = newCount,
                ops = slice,
            )
        }
    }

    private fun renderJsonOutput(el: JsonElement): String? = when (el) {
        is JsonPrimitive -> el.contentOrNull
        is JsonObject -> el.str("output") ?: el.str("stdout") ?: el.str("text") ?: el.toString()
        else -> el.toString()
    }

    private fun rpcRequest(id: Long, method: String, params: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", buildJsonObject(params))
        }

    private fun encode(obj: JsonObject): String = json.encodeToString(JsonObject.serializer(), obj)
}

data class AcpInitializeResult(
    val protocolVersion: Int,
    val loadSession: Boolean,
    val supportsImage: Boolean,
    val agentVersion: String? = null,
)

data class AcpSessionListPage(
    val sessions: List<AcpSessionInfoItem>,
    val nextCursor: String?,
)

data class PromptImage(val mimeType: String, val base64Data: String)

data class AcpMcpServer(
    val name: String,
    val type: String = "http",
    val url: String? = null,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val env: Map<String, String> = emptyMap(),
)

data class AcpPromptResult(
    val stopReason: String,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cachedReadTokens: Int? = null,
    val cachedWriteTokens: Int? = null,
    val thoughtTokens: Int? = null,
    val totalTokens: Int? = null,
)

data class AcpSelectChoice(val id: String, val name: String, val description: String? = null)

data class AcpConfigOption(
    val id: String,
    val name: String,
    val category: String?,
    val currentValue: String?,
    val options: List<AcpSelectChoice>,
)

data class AcpSessionSetup(
    val sessionId: String,
    val currentModeId: String?,
    val availableModes: List<AcpSelectChoice>,
    val currentModelId: String?,
    val availableModels: List<AcpSelectChoice>,
    val configOptions: List<AcpConfigOption>,
    val tierName: String? = null,
)

data class AcpSessionInfoItem(
    val sessionId: String,
    val cwd: String,
    val title: String?,
    val updatedAt: String?,
)

data class AcpPermissionOption(
    val optionId: String,
    val name: String,
    /** `allow_once` | `allow_always` | `reject_once` | `reject_always` */
    val kind: String,
)

data class AcpElicitationField(
    val key: String,
    val title: String,
    val description: String?,
    val type: String,
    val multiSelect: Boolean,
    val required: Boolean,
    /** `(wireValue, displayLabel)` */
    val options: List<Pair<String, String>>,
)

data class AcpPlanEntry(val content: String, val status: String, val priority: String?)
data class AcpSlashCommand(val name: String, val description: String?)
data class AcpDiff(val path: String, val oldText: String?, val newText: String)

sealed interface AcpIncoming {
    data class RpcResult(val id: String, val result: JsonObject) : AcpIncoming
    data class RpcError(val id: String, val code: Int, val message: String) : AcpIncoming
    data class SessionUpdate(val sessionId: String, val update: AcpSessionUpdate) : AcpIncoming
    data class PermissionRequest(
        val rpcId: JsonPrimitive,
        val sessionId: String,
        val toolCallId: String?,
        val toolName: String,
        val title: String,
        val kind: String?,
        val rawInput: JsonObject,
        val locations: List<String>,
        val options: List<AcpPermissionOption>,
    ) : AcpIncoming

    data class ElicitationRequest(
        val rpcId: JsonPrimitive,
        val sessionId: String,
        val toolCallId: String?,
        val mode: String,
        val message: String,
        val url: String?,
        val fields: List<AcpElicitationField>,
    ) : AcpIncoming

    data class UnsupportedRequest(val rpcId: JsonPrimitive, val method: String) : AcpIncoming
    data object Ignored : AcpIncoming
}

sealed interface AcpSessionUpdate {
    data class UserMessageChunk(val text: String) : AcpSessionUpdate
    data class AgentMessageChunk(val text: String) : AcpSessionUpdate
    data class AgentThoughtChunk(val text: String) : AcpSessionUpdate
    data class ToolCallEvent(
        val isUpdate: Boolean,
        val toolCallId: String,
        val title: String?,
        val name: String?,
        val kind: String?,
        val status: String?,
        val rawInput: JsonObject?,
        val textOutput: String?,
        val diffs: List<AcpDiff>,
        val locations: List<String>?,
    ) : AcpSessionUpdate

    data class Plan(val entries: List<AcpPlanEntry>) : AcpSessionUpdate
    data class AvailableCommands(val commands: List<AcpSlashCommand>) : AcpSessionUpdate
    data class Usage(
        val used: Int?,
        val size: Int?,
        val costAmount: Double?,
        val costCurrency: String?,
    ) : AcpSessionUpdate

    data class SessionInfo(val title: String?, val updatedAt: String?) : AcpSessionUpdate
    data class CurrentMode(val modeId: String) : AcpSessionUpdate
    data class ConfigOptions(val options: List<AcpConfigOption>) : AcpSessionUpdate
}
