package dev.min.code.core.engine.antigravity

import dev.min.code.core.antigravity.AntigravityRuntime
import dev.min.code.core.claudecode.ClaudeCodeSessionMetaStore
import dev.min.code.core.claudecode.ComposerDraftStore
import dev.min.code.core.engine.DeleteResult
import dev.min.code.core.engine.EngineKind
import dev.min.code.core.engine.SessionCatalog
import dev.min.code.core.engine.SessionRef
import dev.min.code.core.engine.SessionSummary
import java.io.OutputStream
import java.time.Instant

/**
 * Antigravity 历史会话目录：通过 `agy acp` `session/list` 读取官方会话列表，
 * 删除走 `agy conversations clean <id> --yes` 并联动清理元数据与草稿。
 */
class AntigravitySessionCatalog(
    private val runtime: AntigravityRuntime,
    private val metaStore: ClaudeCodeSessionMetaStore?,
    private val drafts: ComposerDraftStore?,
    private val isLive: (String) -> Boolean,
) : SessionCatalog {

    override val engine: EngineKind = EngineKind.Antigravity

    override suspend fun list(): List<SessionSummary> {
        if (!runtime.isInstalled()) return emptyList()
        val items = runtime.listSessions()
        return items.map { info ->
            val updatedAt = info.updatedAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
            SessionSummary(
                ref = SessionRef(EngineKind.Antigravity, info.sessionId),
                title = info.title?.takeIf { it.isNotBlank() }.orEmpty(),
                updatedAt = updatedAt,
                messageCount = 1,
                cwd = info.cwd.takeIf { it.isNotBlank() },
                model = null,
                interrupted = false,
                bodyText = info.title.orEmpty(),
            )
        }
    }

    override suspend fun delete(id: String): DeleteResult {
        if (isLive(id)) return DeleteResult.InUse
        val ok = runtime.deleteSession(id)
        if (!ok) return DeleteResult.Failed("无法删除 Antigravity 会话：$id")
        metaStore?.forget(id)
        drafts?.forget(SessionRef(EngineKind.Antigravity, id).storageKey)
        return DeleteResult.Deleted
    }

    override suspend fun export(id: String, out: OutputStream): Result<Unit> =
        Result.failure(UnsupportedOperationException("Antigravity 会话暂不支持导出为 JSONL"))
}
