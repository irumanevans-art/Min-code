package dev.min.code.ui.session

import dev.min.agent.tools.FindingRow
import dev.min.agent.tools.FindingSeverity
import dev.min.agent.tools.ReportFindings
import dev.min.code.core.engine.min.monitorWsAddress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.min.code.R
import dev.min.code.core.claudecode.asBooleanOrNull
import dev.min.code.core.claudecode.asIntOrNull
import dev.min.code.core.claudecode.asJsonArrayOrNull
import dev.min.code.core.claudecode.asJsonObjectOrNull
import dev.min.code.core.claudecode.asStringOrNull
import dev.min.code.core.claudecode.parseAskUserQuestions
import dev.min.code.ui.components.InkTextButton
import dev.min.code.ui.richtext.DiffView
import dev.min.code.ui.richtext.HighlightCodeBlock
import dev.min.code.ui.richtext.MarkdownBlock
import dev.min.code.ui.richtext.parseDiffStats
import dev.min.code.ui.theme.JetbrainsMono
import dev.min.code.ui.theme.sea
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FileEdit
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Search01
import dev.min.code.core.device.DEVICE_MCP_SERVER_NAME
import dev.min.code.core.session.ChatItem

/**
 * 工具调用的类型化渲染。
 *
 * 工具调用是这个页面**内容量最大**的一类条目，之前却渲染得最差：折叠只有一行工具名，
 * 展开是 `input.toString()` —— 一个 Edit 调用就是几十行 `old_string`/`new_string`
 * 挤成一坨裸 JSON，完全读不出改了什么。
 *
 * 这里按工具分派到合适的渲染器（diff / 语法高亮 / 待办列表），全部复用仓库里已有的
 * [DiffView] 和 [HighlightCodeBlock]。
 *
 * 字段名取自 CLI 自带的类型声明 `@anthropic-ai/claude-code/sdk-tools.d.ts`
 * （`BashInput` / `FileEditInput` / `FileReadInput` / `FileWriteInput` / `TodoWriteInput` …），
 * 不是照直觉写的。升级 CLI 时拿那个文件复核。
 */

/** 展开态里单块内容的行数上限，超出交给各自渲染器折叠 */
private const val MAX_DETAIL_LINES = 60

/** 工具结果最多显示多少行（manager 侧已经截到 8KB，这里再限行数） */
private const val MAX_RESULT_LINES = 24

/**
 * 权限面板里入参预览的行数上限。比展开态的工具卡片收得更紧：
 * 面板是模态的，内容太长会把「允许 / 拒绝」按钮顶到屏幕外，而这两个按钮是必须够得着的。
 */
private const val MAX_PERMISSION_LINES = 40

/**
 * 兜底 JSON 的字符上限。Write 的权限请求里带着整份文件内容，几十 KB 丢进单个 Text
 * 会让 StaticLayout 在主线程上算很久 —— 而权限面板必须当场应答，卡住等于会话卡死。
 */
private const val MAX_PERMISSION_CHARS = 4000

private val prettyJson = Json { prettyPrint = true }

// ---------------------------------------------------------------------------
// 纯函数（可单测）
// ---------------------------------------------------------------------------

/**
 * 把 Edit 的 `old_string`/`new_string` 拼成 unified diff 喂给 [DiffView]。
 *
 * 主体仍是「整块删、整块增」而不是逐行 LCS —— CLI 给的本来就是整段换整段，
 * 做全局 LCS 会把一次有意的重写拆成一堆零碎的增删，读起来更糟。
 *
 * 但**公共前后缀要折成上下文行**。Claude 为了让 `old_string` 唯一，习惯把目标行连同
 * 上下十几行一起带上；不折的话，改一行会渲染成「删 30 行 + 加 30 行」，手机上要滑好几屏
 * 才能找到真正变了的那一处，`+30 −30` 的角标也完全是噪声。折完之后同一次修改是
 * 「3 行上下文 + 1 删 1 增 + 3 行上下文」，一眼就看得到。
 *
 * 上下文只保留 [DIFF_CONTEXT_LINES] 行，多余的用 `@@` 标出省略了多少行 ——
 * `@@` 是 unified diff 的标准 hunk 头，[DiffView] 已经会把它渲染成提示色。
 * 头里的说明文字跟界面语言走（[TranscriptLabels]），`@@` 前缀本身两种语言都不能动。
 */
internal fun buildUnifiedDiff(
    path: String?,
    old: String,
    new: String,
    labels: TranscriptLabels,
): String {
    val oldLines = if (old.isEmpty()) emptyList() else old.lines()
    val newLines = if (new.isEmpty()) emptyList() else new.lines()

    // 前缀：从头数有多少行完全相同
    var prefix = 0
    while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) {
        prefix++
    }
    // 后缀：从尾数有多少行完全相同，且不能和前缀重叠
    var suffix = 0
    while (
        suffix < oldLines.size - prefix &&
        suffix < newLines.size - prefix &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) {
        suffix++
    }

    val removed = oldLines.subList(prefix, oldLines.size - suffix)
    val added = newLines.subList(prefix, newLines.size - suffix)

    return buildString {
        path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let {
            appendLine("--- $it")
            appendLine("+++ $it")
        }

        val headContext = oldLines.take(prefix)
        val hiddenHead = (headContext.size - DIFF_CONTEXT_LINES).coerceAtLeast(0)
        if (hiddenHead > 0) appendLine(labels.diffElidedAbove.format(hiddenHead))
        headContext.takeLast(DIFF_CONTEXT_LINES).forEach { appendLine(" $it") }

        removed.forEach { appendLine("-$it") }
        added.forEach { appendLine("+$it") }

        val tailContext = oldLines.takeLast(suffix)
        tailContext.take(DIFF_CONTEXT_LINES).forEach { appendLine(" $it") }
        val hiddenTail = (tailContext.size - DIFF_CONTEXT_LINES).coerceAtLeast(0)
        if (hiddenTail > 0) appendLine(labels.diffElidedBelow.format(hiddenTail))
    }.trimEnd('\n')
}

/** 折叠公共前后缀时，两侧各保留几行上下文 */
private const val DIFF_CONTEXT_LINES = 3

/** 扩展名 → 语法高亮语言名；认不出就当纯文本，不要瞎猜 */
internal fun languageOf(path: String?): String = when (path?.substringAfterLast('.', "")?.lowercase()) {
    "kt", "kts" -> "kotlin"
    "java" -> "java"
    "js", "mjs", "cjs" -> "javascript"
    "ts" -> "typescript"
    "tsx", "jsx" -> "jsx"
    "py" -> "python"
    "rb" -> "ruby"
    "go" -> "go"
    "rs" -> "rust"
    "c", "h" -> "c"
    "cpp", "cc", "cxx", "hpp" -> "cpp"
    "cs" -> "csharp"
    "php" -> "php"
    "swift" -> "swift"
    "sh", "bash", "zsh" -> "bash"
    "json" -> "json"
    "xml" -> "xml"
    "html", "htm" -> "html"
    "css" -> "css"
    "scss", "sass" -> "scss"
    "yml", "yaml" -> "yaml"
    "toml" -> "toml"
    "sql" -> "sql"
    "md", "markdown" -> "markdown"
    "gradle" -> "groovy"
    "properties", "ini", "cfg", "conf" -> "ini"
    "diff", "patch" -> "diff"
    else -> "text"
}

/** 路径只留文件名——手机上显示不下绝对路径，而且前缀全是重复的 /workspace/… */
internal fun fileName(path: String?): String =
    path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "?"

/**
 * 折叠态那一行摘要。目标是"不展开也知道它在干什么"。
 *
 * Bash 优先用 `description` —— CLI 的工具 schema 明确要求模型为每条命令写一句
 * 主动语态的说明（"Show working tree status"），比原始命令好读得多。
 *
 * 工具名和入参是协议事实，不翻；文案里人读的那几个字（行数、处数、兜底）从
 * [labels] 取，跟界面语言走。Codex 侧的对齐靠 [dev.min.code.core.codex.CodexChatMapping]
 * 把它的工具改成这套名字，这里不感知引擎。
 *
 * 段落之间用 [SEP] 而不是空格：最后那步空白归一化会把连续空格压成一个，
 * 拿空格当分隔符是留不住的。
 */
/**
 * 设备操控那六把工具的 MCP 前缀。
 *
 * 它们经 MCP 挂进来，CLI 报上来的名字是 `mcp__min-device__device_tap` 这种全名——
 * 在 360dp 的一行里这个前缀就吃掉小半行，而它每一条都一样，等于没有信息。
 */
private const val DEVICE_TOOL_PREFIX = "mcp__" + DEVICE_MCP_SERVER_NAME + "__"

/**
 * 工具名那一列显示什么。
 *
 * 设备工具剥掉 MCP 前缀；其余 MCP 工具只去掉 `mcp__`、保留 `服务器__工具` ——
 * 别家服务器的工具重名是常事（两个 server 都有 `search`），去掉服务器名就分不出来了。
 */
internal fun toolDisplayName(name: String): String = when {
    name.startsWith(DEVICE_TOOL_PREFIX) -> name.removePrefix(DEVICE_TOOL_PREFIX)
    name.startsWith("mcp__") -> name.removePrefix("mcp__")
    else -> name
}

internal fun toolSummary(name: String, input: JsonObject, labels: TranscriptLabels): String {
    fun str(key: String) = input[key].asStringOrNull()
    fun int(key: String) = input[key].asIntOrNull()
    // 设备工具单独一段：它们的入参是 index / direction 这种裸值，走不到下面那套
    // 按文件名、按命令的摘要逻辑上去，落到 else 分支就只会显示一句 "index: 3"
    if (name.startsWith(DEVICE_TOOL_PREFIX)) {
        val target = int("index")?.let { "[$it]" }
        return when (name.removePrefix(DEVICE_TOOL_PREFIX)) {
            "device_ui_tree" -> labels.deviceUiTree
            "device_back" -> labels.deviceBack
            "device_tap" -> labels.deviceTap.format(target ?: "")
            "device_input" -> labels.deviceInput.format(target ?: "")
            "device_swipe" -> labels.deviceSwipe.format(str("direction") ?: "")
            "device_open_app" -> labels.deviceOpenApp.format(str("package_name") ?: "")
            else -> ""
        }.trim()
    }
    val raw = when (name) {
        // Monitor（2.1.277+）是一条一直盯着的命令，入参和 Bash 同形：description + command
        "Bash", "Monitor" -> str("description") ?: str("command") ?: ""
        "BashOutput" -> str("shell_id") ?: str("bash_id") ?: ""
        // 2.1.277 起停止工具叫 TaskStop（KillShell / KillBash 是它的别名），入参 task_id，旧的 shell_id 仍收
        "TaskStop", "KillShell", "KillBash" -> str("task_id") ?: str("shell_id") ?: ""
        // 2.1.277 已移除；旧会话回放里还会出现
        "TaskOutput" -> str("task_id") ?: ""

        "Read", "NotebookRead" -> {
            val offset = int("offset")
            val limit = int("limit")
            val range = when {
                offset != null && limit != null -> labels.readRange.format(offset + 1, offset + limit)
                offset != null -> labels.readFrom.format(offset + 1)
                limit != null -> labels.readFirst.format(limit)
                else -> null
            }
            listOfNotNull(fileName(str("file_path")), range, str("pages")?.let { "p.$it" }).joinToString(SEP)
        }

        "Edit" -> listOfNotNull(
            fileName(str("file_path")),
            labels.replaceAll.takeIf { input["replace_all"].asBooleanOrNull() == true },
        ).joinToString(SEP)

        "Write" -> listOfNotNull(
            fileName(str("file_path")),
            str("content")?.lines()?.size?.takeIf { it > 0 }?.let { labels.nLines.format(it) },
        ).joinToString(SEP)

        "MultiEdit", "NotebookEdit" -> listOfNotNull(
            fileName(str("file_path")),
            input["edits"].asJsonArrayOrNull()?.size?.takeIf { it > 0 }?.let { labels.nEdits.format(it) },
        ).joinToString(SEP)

        "Glob" -> listOfNotNull(str("pattern"), str("path")).joinToString(SEP)
        "Grep" -> listOfNotNull(str("pattern"), str("path"), str("glob")).joinToString(SEP)
        "WebFetch" -> str("url") ?: ""
        "WebSearch" -> str("query") ?: ""

        "TodoWrite" -> {
            val todos = input["todos"].asJsonArrayOrNull().orEmpty()
            val done = todos.count { it.asJsonObjectOrNull()?.get("status").asStringOrNull() == "completed" }
            if (todos.isEmpty()) "" else labels.todoDone.format(done, todos.size)
        }

        "Task", "Agent" -> str("description") ?: str("subagent_type") ?: ""
        // 入参是复数 `questions` 数组，不是单个 `question` 字段 ——
        // 读错字段的话每次都只显示兜底文案，等于这张卡片什么都没说
        "AskUserQuestion" -> parseAskUserQuestions(input)
            .joinToString(" / ") { it.header?.takeIf(String::isNotBlank) ?: it.question }
            .ifBlank { labels.askUser }
        "ExitPlanMode", "EnterPlanMode" -> str("plan")?.lines()?.firstOrNull() ?: labels.planMode
        "SlashCommand" -> str("command") ?: ""
        "Skill" -> str("skill") ?: ""

        else -> input.entries.firstOrNull()?.let { (k, v) -> "$k: ${v.asStringOrNull() ?: v}" } ?: ""
    }
    return raw.replace(WHITESPACE_REGEX, " ").trim().take(120)
}

/** 摘要各段之间的分隔符 */
private const val SEP = " · "
private val WHITESPACE_REGEX = Regex("\\s+")

/** 折叠态右侧那个小角标：diff 给 `+12 −3`，其它给结果行数 */
internal fun toolBadge(item: ChatItem.ToolCall, labels: TranscriptLabels): String? = when {
    // 子任务优先报步数：Task 的"结果行数"是那份最终报告的长度，
    // 而人想知道的是"它跑了多少步"——那才是决定要不要点开的信息
    item.subItems.isNotEmpty() -> labels.nSteps.format(item.subItems.size)
    else -> toolResultBadge(item, labels)
}

private fun toolResultBadge(item: ChatItem.ToolCall, labels: TranscriptLabels): String? = when (item.name) {
    "Edit", "Write", "MultiEdit" -> {
        // 优先用引擎已经提供的真实 unified diff（Antigravity / Codex / CC structuredPatch），
        // 再退回到按入参现算的 boundedDiffOf，避免入参字段形态不同时丢掉 `+N −M` 角标
        val diff = item.editDiff?.takeIf { it.isNotBlank() } ?: boundedDiffOf(item.name, item.input, labels)
        if (diff.isBlank()) null else parseDiffStats(diff).let { "+${it.additions} −${it.deletions}" }
    }

    else -> item.result?.takeIf { it.isNotBlank() }?.lines()?.size?.let { labels.nLines.format(it) }
}

/** 把一次编辑类调用折成一段 unified diff；非编辑类返回空串 */
internal fun diffOf(name: String, input: JsonObject, labels: TranscriptLabels): String {
    val path = input["file_path"].asStringOrNull()
    return when (name) {
        "Edit" -> buildUnifiedDiff(
            path,
            input["old_string"].asStringOrNull().orEmpty(),
            input["new_string"].asStringOrNull().orEmpty(),
            labels,
        )

        "Write" -> buildUnifiedDiff(path, "", input["content"].asStringOrNull().orEmpty(), labels)

        "MultiEdit" -> input["edits"].asJsonArrayOrNull()
            ?.mapNotNull { it.asJsonObjectOrNull() }
            ?.joinToString("\n") { edit ->
                buildUnifiedDiff(
                    null,
                    edit["old_string"].asStringOrNull().orEmpty(),
                    edit["new_string"].asStringOrNull().orEmpty(),
                    labels,
                )
            }
            .orEmpty()

        else -> ""
    }
}

/**
 * 和 [diffOf] 一样，但先把过长的内容截掉再拼 diff。
 *
 * `Write` 的入参里带着**整份文件内容**。一次写 200KB 的文件是常事，而 [diffOf] 会
 * 逐行拼出一个同样大小的字符串 —— 在权限面板里这发生在必须立刻响应的路径上，
 * 在聊天流里则是每次重组都来一遍。[DiffView] 只渲染前若干行，超出的部分从一开始就不该产生。
 */
internal fun boundedDiffOf(name: String, input: JsonObject, labels: TranscriptLabels): String {
    val clipped = JsonObject(
        input.mapValues { (key, value) ->
            val text = (value as? kotlinx.serialization.json.JsonPrimitive)
                ?.takeIf { it.isString }?.content
            if (key in DIFF_BULK_KEYS && text != null && text.length > MAX_DIFF_SOURCE_CHARS) {
                kotlinx.serialization.json.JsonPrimitive(
                    // 标记独占一行：take 是按字符切的，尾巴可能停在半行内容上
                    text.take(MAX_DIFF_SOURCE_CHARS) + "\n" + labels.diffTruncated.format(text.length)
                )
            } else {
                value
            }
        }
    )
    return diffOf(name, clipped, labels)
}

/** 可能装着整份文件内容的入参键 */
private val DIFF_BULK_KEYS = setOf("old_string", "new_string", "content", "new_source")

/** 拼 diff 之前单个字段保留的最大字符数 */
private const val MAX_DIFF_SOURCE_CHARS = 20_000

internal fun toolIcon(name: String): ImageVector = when (name) {
    "Bash", "BashOutput", "KillShell", "KillBash", "TaskStop", "TaskOutput", "Monitor" -> HugeIcons.ComputerTerminal01
    "Read", "NotebookRead" -> HugeIcons.FileView
    "Edit", "MultiEdit", "Write", "NotebookEdit" -> HugeIcons.FileEdit
    "Glob", "Grep" -> HugeIcons.Search01
    "WebSearch" -> HugeIcons.GlobalSearch
    "WebFetch" -> HugeIcons.Link01
    "TodoWrite", "ExitPlanMode", "EnterPlanMode" -> HugeIcons.LeftToRightListBullet
    "Task", "Agent", "Skill" -> HugeIcons.AiBrain01
    else -> HugeIcons.File02
}

// ---------------------------------------------------------------------------
// 展开态
// ---------------------------------------------------------------------------

/**
 * 工具调用的展开内容：入参按类型渲染 + 结果。
 *
 * @param onRevert 非空时在编辑类工具下方给一个「撤销此修改」。传 null 表示这条没有可用快照
 *   （历史回放的会话、或者快照已被清掉）。
 */
@Composable
internal fun ToolCallDetail(
    item: ChatItem.ToolCall,
    labels: TranscriptLabels,
    onRevert: (() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (item.name) {
            "Bash", "Monitor" -> {
                item.input["command"].asStringOrNull()?.let {
                    HighlightCodeBlock(code = it, language = "bash")
                }
                monitorWsAddress(item.input)?.let { HighlightCodeBlock(code = it, language = "text") }
                // CLI 2.1.269+：Bash 改文件时 tool_use_result.bashEditDiff 带来的 unified diff
                val editDiff = item.editDiff?.takeIf { it.isNotBlank() }
                if (editDiff != null) {
                    DiffView(diff = editDiff, maxLines = MAX_DETAIL_LINES, showFileHeader = true)
                }
                ToolResultText(item)
            }

            "Edit", "Write", "MultiEdit" -> {
                // Claude 把 old_string/new_string 给我们，diff 是现算的；Codex 的 fileChange
                // 直接给现成的 unified diff（editDiff）。有现成的就别再算一遍——
                // 算出来的那份只会是空的，因为入参里根本没有 old_string
                val diff = remember(item.name, item.input, item.editDiff, labels) {
                    item.editDiff?.takeIf { it.isNotBlank() } ?: boundedDiffOf(item.name, item.input, labels)
                }
                if (diff.isNotBlank()) {
                    DiffView(diff = diff, maxLines = MAX_DETAIL_LINES, showFileHeader = false)
                }
                // 编辑成功时的结果只是一句确认，没必要占地方；失败时才有诊断价值
                if (item.isError) ToolResultText(item)
                // 只在真的改过之后给撤销：Running 状态下文件还没变，按了只会得到一句
                // "已还原"，而实际上什么都没发生
                if (onRevert != null && item.status == ChatItem.ToolCall.Status.Done) {
                    InkTextButton(onClick = onRevert, icon = HugeIcons.ArrowTurnBackward) {
                        Text(stringResource(R.string.transcript_revert), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            "Read", "NotebookRead" -> {
                item.result?.takeIf { it.isNotBlank() }?.let {
                    HighlightCodeBlock(
                        code = it.lines().take(MAX_DETAIL_LINES).joinToString("\n"),
                        language = languageOf(item.input["file_path"].asStringOrNull()),
                    )
                }
            }

            "TodoWrite" -> TodoList(item.input)

            // /code-review 交上来的审查结果：一条一行，入参不合格时退回原样 JSON
            "ReportFindings" -> FindingsList(item.input)

            "ExitPlanMode", "EnterPlanMode" -> {
                item.input["plan"].asStringOrNull()?.let { MarkdownBlock(content = it) }
            }

            else -> {
                // 兜底：缩进美化的 JSON。之前是 `input.toString()`，几十 KB 挤成一行
                MonoText(prettyInput(item.input))
                ToolResultText(item)
            }
        }
    }
}

/**
 * ReportFindings 的入参 → 卡片行。入参不合格返回 null（纯函数，单测直接调）：
 * 渲染层拿到坏数据要退回原样显示，不能因为一条发现的字段缺了就整条消息炸掉。
 */
internal fun findingRowsOf(input: JsonObject): List<FindingRow>? = ReportFindings.fromOrNull(input)?.let(ReportFindings::rows)

/** 审查结果卡片：一条一行，先是严重度、位置，再是说明与失败场景。字符串中英两份在 values 与 values-zh */
@Composable
private fun FindingsList(input: JsonObject) {
    val rows = remember(input) { findingRowsOf(input) }
    if (rows == null) {
        MonoText(prettyInput(input))
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.findings_count, rows.size),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        rows.forEach { row ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    row.severity?.let { FindingSeverityTag(it) }
                    Text(
                        row.location,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 1,
                    )
                }
                Text(row.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    stringResource(R.string.findings_scenario, row.failureScenario),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FindingSeverityTag(severity: FindingSeverity) {
    Text(
        text = when (severity) {
            FindingSeverity.Important -> stringResource(R.string.findings_severity_important)
            FindingSeverity.Nit -> stringResource(R.string.findings_severity_nit)
            FindingSeverity.PreExisting -> stringResource(R.string.findings_severity_pre_existing)
        },
        style = MaterialTheme.typography.labelSmall,
        color = if (severity == FindingSeverity.Important) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 入参美化。渲染失败就退回原样，绝不因为格式化炸掉一条消息 */
private fun prettyInput(input: JsonObject): String =
    runCatching { prettyJson.encodeToString(JsonObject.serializer(), input) }
        .getOrElse { input.toString() }

/**
 * 只渲染**入参**（不含结果）。给权限确认面板用。
 *
 * 审批面板原来直接打 `input.toString()`：一个 Edit 请求就是几十 KB 裸 JSON 截断成
 * 1200 字符，用户点「允许」时其实**根本没看到自己批准了什么** —— 而这恰恰是整个
 * 权限机制唯一的意义。这里和聊天流里的工具卡片走同一套渲染器，看到的就是将要发生的改动。
 *
 * @param maxLines 面板高度有限，比展开态的工具卡片收得更紧
 */
@Composable
internal fun ToolInputPreview(
    name: String,
    input: JsonObject,
    labels: TranscriptLabels,
    maxLines: Int = MAX_PERMISSION_LINES,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when (name) {
            "Bash", "Monitor", "BashOutput", "KillShell" -> {
                input["command"].asStringOrNull()?.let {
                    HighlightCodeBlock(code = it, language = "bash")
                }
                monitorWsAddress(input)?.let { HighlightCodeBlock(code = it, language = "text") }
                input["description"].asStringOrNull()?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            "Edit", "Write", "MultiEdit", "NotebookEdit" -> {
                input["file_path"].asStringOrNull()?.let { path ->
                    Text(
                        path,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = JetbrainsMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 2,
                    )
                }
                // remember 住：权限面板每次重组都重算一份几十 KB 的 diff 字符串，
                // 而这个面板必须秒开秒答 —— 卡在这里等于会话卡死
                val diff = remember(name, input, labels) { boundedDiffOf(name, input, labels) }
                if (diff.isNotBlank()) {
                    DiffView(diff = diff, maxLines = maxLines, showFileHeader = false)
                } else {
                    MonoText(prettyInput(input).take(MAX_PERMISSION_CHARS))
                }
            }

            "Read", "NotebookRead", "Glob", "Grep", "WebFetch", "WebSearch" ->
                MonoText(toolSummary(name, input, labels).ifBlank { prettyInput(input) })

            // 计划正文是 Markdown（标题、列表、表格、加粗）。按纯文本渲染的话，
            // 用户在审批面板里看到的是一堆 `#` `**` `|` 原始符号堆在一起 ——
            // 而这恰恰是整个审批唯一要读的内容。
            "ExitPlanMode", "EnterPlanMode" ->
                input["plan"].asStringOrNull()?.takeIf { it.isNotBlank() }
                    ?.let { MarkdownBlock(content = it) }
                    ?: MonoText(prettyInput(input).take(MAX_PERMISSION_CHARS))

            else -> MonoText(prettyInput(input).take(MAX_PERMISSION_CHARS))
        }
    }
}

@Composable
private fun ToolResultText(item: ChatItem.ToolCall) {
    val result = item.result?.takeIf { it.isNotBlank() } ?: return
    val lines = result.lines()
    val shown = lines.take(MAX_RESULT_LINES).joinToString("\n")
    val hidden = lines.size - MAX_RESULT_LINES
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        MonoText(shown, isError = item.isError)
        if (hidden > 0) {
            Text(
                stringResource(R.string.transcript_more_lines, hidden),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // 上面那行说的是「折叠了几行」，这行说的是「数据本身只留了开头」——两回事。
        // 命令还在跑时总数跟着涨，卡片不长了也看得出它没卡住
        item.resultTotalChars?.let { total ->
            Text(
                stringResource(R.string.tool_diff_truncated, total),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MonoText(text: String, isError: Boolean = false) {
    SelectionContainer {
        Text(
            text = text,
            fontFamily = JetbrainsMono,
            style = MaterialTheme.typography.labelSmall,
            color = if (isError) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * TodoWrite 的待办列表。`activeForm` 是"正在做"的说法（"Running tests"），
 * `content` 是"要做"的说法（"Run tests"）—— 进行中的那条用 activeForm 才读得顺。
 *
 * 颜色说状态：做完了是竹青，正在做是湛（活着的），还没做是石墨。
 */
@Composable
private fun TodoList(input: JsonObject) {
    val todos = input["todos"].asJsonArrayOrNull()?.mapNotNull { it.asJsonObjectOrNull() }.orEmpty()
    val palette = MaterialTheme.sea
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        todos.forEach { todo ->
            val status = todo["status"].asStringOrNull()
            val text = when (status) {
                "in_progress" -> todo["activeForm"].asStringOrNull() ?: todo["content"].asStringOrNull()
                else -> todo["content"].asStringOrNull()
            }.orEmpty()
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = when (status) {
                        "completed" -> "✓"
                        "in_progress" -> "▸"
                        else -> "·"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = JetbrainsMono,
                    color = when (status) {
                        "completed" -> palette.bamboo
                        "in_progress" -> palette.sea
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(width = 14.dp, height = 18.dp),
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = when (status) {
                        "in_progress" -> MaterialTheme.colorScheme.onSurface
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textDecoration = if (status == "completed") TextDecoration.LineThrough else null,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 3,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
        }
    }
}
