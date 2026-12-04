package dev.min.code.core.antigravity

import dev.min.code.core.json.arr
import dev.min.code.core.json.obj
import dev.min.code.core.json.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Antigravity（`agy` CLI）在共享 rootfs 里的原生配置读写层：
 * - MCP 服务器：`~/.gemini/antigravity/mcp_config.json`（与官方 `agy mcp` 命令兼容，原子写入、保留未知键）；
 * - 规则与记忆：全局 `~/.gemini/GEMINI.md`，工作区 `<cwd>/AGENTS.md`、`<cwd>/GEMINI.md`；
 * - Skills 扫描：`~/.agents/skills/`、`~/.gemini/antigravity/skills/`、`<cwd>/.agents/skills/`。
 *
 * 所有文件读写都经过 canonical 路径边界校验，确保不会越出 `linuxDir`。
 */
class AntigravityConfigStore(
    private val linuxDirProvider: () -> File,
) {
    data class McpServerEntry(
        val name: String,
        /** `"stdio"` 或 `"http"` */
        val type: String = TYPE_STDIO,
        val command: String = "",
        val args: List<String> = emptyList(),
        val url: String = "",
        val env: Map<String, String> = emptyMap(),
        val headers: Map<String, String> = emptyMap(),
        val disabled: Boolean = false,
    ) {
        val summary: String
            get() = when (type) {
                TYPE_HTTP -> url.ifBlank { "(empty url)" }
                else -> (listOf(command) + args).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "(empty command)" }
            }
    }

    data class SkillEntry(
        val name: String,
        val description: String,
        val scope: String,
    )

    enum class MemoryTarget {
        GLOBAL_GEMINI,
        PROJECT_AGENTS,
        PROJECT_GEMINI,
    }

    private val lock = Any()
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    // ---------------------------------------------------------------- MCP

    suspend fun loadMcpServers(): List<McpServerEntry> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val file = mcpConfigFile()
            if (!file.isFile) return@synchronized emptyList()
            val root = runCatching { json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject }
                .getOrNull() ?: return@synchronized emptyList()
            val serversObj = root.obj("mcpServers") ?: return@synchronized emptyList()
            serversObj.entries.mapNotNull { (name, el) ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val url = obj.str("serverUrl") ?: obj.str("url").orEmpty()
                val cmd = obj.str("command").orEmpty()
                val type = if (url.isNotBlank() && cmd.isBlank()) TYPE_HTTP else TYPE_STDIO
                val args = obj.arr("args").orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
                val env = obj.obj("env")?.entries?.mapNotNull { (k, v) ->
                    v.jsonPrimitive.contentOrNull?.let { k to it }
                }?.toMap().orEmpty()
                val headers = obj.obj("headers")?.entries?.mapNotNull { (k, v) ->
                    v.jsonPrimitive.contentOrNull?.let { k to it }
                }?.toMap().orEmpty()
                val disabled = obj["disabled"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
                McpServerEntry(
                    name = name,
                    type = type,
                    command = cmd,
                    args = args,
                    url = url,
                    env = env,
                    headers = headers,
                    disabled = disabled,
                )
            }.sortedBy { it.name.lowercase() }
        }
    }

    suspend fun saveMcpServer(entry: McpServerEntry, originalName: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val cleanName = entry.name.trim()
        if (cleanName.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Server name cannot be blank"))
        synchronized(lock) {
            runCatching {
                val file = mcpConfigFile()
                val root = if (file.isFile) {
                    json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
                } else {
                    JsonObject(emptyMap())
                }
                val existingServers = root.obj("mcpServers") ?: JsonObject(emptyMap())
                val updatedServers = buildJsonObject {
                    for ((k, v) in existingServers) {
                        if (k == cleanName || (originalName != null && k == originalName)) continue
                        put(k, v)
                    }
                    put(cleanName, encodeServerEntry(entry))
                }
                val updatedRoot = buildJsonObject {
                    for ((k, v) in root) {
                        if (k == "mcpServers") continue
                        put(k, v)
                    }
                    put("mcpServers", updatedServers)
                }
                AntigravityRuntime.atomicWriteText(file, json.encodeToString(JsonObject.serializer(), updatedRoot) + "\n")
            }
        }
    }

    suspend fun deleteMcpServer(name: String): Result<Unit> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching {
                val file = mcpConfigFile()
                if (!file.isFile) return@runCatching
                val root = json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
                val existingServers = root.obj("mcpServers") ?: return@runCatching
                if (name !in existingServers) return@runCatching
                val updatedServers = buildJsonObject {
                    for ((k, v) in existingServers) {
                        if (k != name) put(k, v)
                    }
                }
                val updatedRoot = buildJsonObject {
                    for ((k, v) in root) {
                        if (k == "mcpServers") continue
                        put(k, v)
                    }
                    put("mcpServers", updatedServers)
                }
                AntigravityRuntime.atomicWriteText(file, json.encodeToString(JsonObject.serializer(), updatedRoot) + "\n")
            }
        }
    }

    private fun encodeServerEntry(entry: McpServerEntry): JsonObject = buildJsonObject {
        if (entry.type == TYPE_HTTP) {
            put("serverUrl", JsonPrimitive(entry.url.trim()))
            if (entry.headers.isNotEmpty()) {
                put("headers", buildJsonObject { entry.headers.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
            }
        } else {
            put("command", JsonPrimitive(entry.command.trim()))
            if (entry.args.isNotEmpty()) {
                put("args", buildJsonArray { entry.args.forEach { add(JsonPrimitive(it)) } })
            }
            if (entry.env.isNotEmpty()) {
                put("env", buildJsonObject { entry.env.forEach { (k, v) -> put(k, JsonPrimitive(v)) } })
            }
        }
        if (entry.disabled) {
            put("disabled", JsonPrimitive(true))
        }
    }

    // ---------------------------------------------------------------- Memory / Rules

    suspend fun readMemory(target: MemoryTarget, cwd: String): String = withContext(Dispatchers.IO) {
        val file = resolveMemoryFile(target, cwd) ?: return@withContext ""
        if (!file.isFile) return@withContext ""
        runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
    }

    suspend fun writeMemory(target: MemoryTarget, cwd: String, content: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val file = resolveMemoryFile(target, cwd) ?: error("Invalid memory path for $target")
            AntigravityRuntime.atomicWriteText(file, content)
        }
    }

    // ---------------------------------------------------------------- Skills discovery

    suspend fun listSkills(cwd: String): List<SkillEntry> = withContext(Dispatchers.IO) {
        val linux = linuxDirProvider()
        val roots = buildList {
            resolveSafeGuestFile(linux, "/root/.agents/skills")?.let { add("Global" to it) }
            resolveSafeGuestFile(linux, "/root/.gemini/antigravity/skills")?.let { add("Antigravity" to it) }
            val cleanCwd = cwd.trim().trimEnd('/')
            if (cleanCwd.isNotBlank()) {
                resolveSafeGuestFile(linux, "$cleanCwd/.agents/skills")?.let { add("Project" to it) }
            }
        }
        val seen = HashSet<String>()
        val result = mutableListOf<SkillEntry>()
        for ((scopeLabel, dir) in roots) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { sub ->
                val skillFile = File(sub, "SKILL.md")
                if (!skillFile.isFile) return@forEach
                val parsed = parseSkillFrontmatter(skillFile, fallbackName = sub.name)
                if (seen.add(parsed.first.lowercase())) {
                    result += SkillEntry(name = parsed.first, description = parsed.second, scope = scopeLabel)
                }
            }
        }
        result
    }

    // ---------------------------------------------------------------- File Revert (Checkpoint)

    /**
     * 安全地把某个 guest 路径还原到编辑前的 [oldText]（`null` 表示删除新建文件）。
     * 严格限制在 `linuxDir` 边界之内，拒绝越界路径。
     */
    suspend fun restoreGuestFile(guestPath: String, oldText: String?): Boolean = withContext(Dispatchers.IO) {
        val target = resolveSafeGuestFile(linuxDirProvider(), guestPath) ?: return@withContext false
        runCatching {
            if (oldText == null) {
                !target.exists() || target.delete()
            } else {
                AntigravityRuntime.atomicWriteText(target, oldText)
                true
            }
        }.getOrDefault(false)
    }

    private fun mcpConfigFile(): File = File(linuxDirProvider(), MCP_CONFIG_REL)

    private fun resolveMemoryFile(target: MemoryTarget, cwd: String): File? {
        val linux = linuxDirProvider()
        val guestPath = when (target) {
            MemoryTarget.GLOBAL_GEMINI -> "/root/.gemini/GEMINI.md"
            MemoryTarget.PROJECT_AGENTS -> "${cwd.trim().trimEnd('/').ifBlank { "/workspace" }}/AGENTS.md"
            MemoryTarget.PROJECT_GEMINI -> "${cwd.trim().trimEnd('/').ifBlank { "/workspace" }}/GEMINI.md"
        }
        return resolveSafeGuestFile(linux, guestPath)
    }

    companion object {
        const val TYPE_STDIO = "stdio"
        const val TYPE_HTTP = "http"
        const val MCP_CONFIG_REL = "root/.gemini/antigravity/mcp_config.json"

        internal fun resolveSafeGuestFile(linuxDir: File, guestPath: String): File? {
            val cleaned = guestPath.trim().replace('\\', '/').removePrefix("/")
            if (cleaned.isEmpty()) return null
            val rootCanonical = runCatching { linuxDir.canonicalFile }.getOrNull() ?: return null
            val candidate = File(rootCanonical, cleaned)
            val candidateCanonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
            val rootPath = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
            if (!candidateCanonical.path.startsWith(rootPath)) return null
            return candidateCanonical
        }

        internal fun parseSkillFrontmatter(file: File, fallbackName: String): Pair<String, String> {
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            if (!text.startsWith("---")) return fallbackName to ""
            val end = text.indexOf("\n---", startIndex = 3)
            if (end < 0) return fallbackName to ""
            val block = text.substring(3, end)
            var name = fallbackName
            var desc = ""
            for (line in block.lineSequence()) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("name:") -> name = trimmed.removePrefix("name:").trim().trim('"', '\'')
                    trimmed.startsWith("description:") -> desc = trimmed.removePrefix("description:").trim().trim('"', '\'')
                }
            }
            return name.ifBlank { fallbackName } to desc
        }
    }
}
