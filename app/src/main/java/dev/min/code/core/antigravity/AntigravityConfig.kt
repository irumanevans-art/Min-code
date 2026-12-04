package dev.min.code.core.antigravity

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.URLDecoder

/**
 * Antigravity（反重力 / `agy` CLI）的认证方式。
 *
 * 与 Claude 订阅铁律一致：**Min 不实现 OAuth、不解析 / 保存 / 转送 Google 订阅凭证**。
 * 账号模式下凭证完全由官方 `agy` 自己写入 rootfs（无 D-Bus 时自动走 `~/.gemini/antigravity-cli/` 文件存储）
 * 并自行刷新；API Key 与中转模式各自保存独立凭据，互不复用，经 Android Keystore 加密存储。
 */
@Serializable
enum class AntigravityAuthMode(val acpMethodId: String) {
    /** 个人 Google 账号（Free / Pro / Ultra） */
    GOOGLE_ACCOUNT("oauth-personal"),

    /** Gemini Enterprise / Google Cloud 企业账号 */
    GOOGLE_ENTERPRISE("oauth-business"),

    /** 官方 Gemini API Key（直连 Google AI Studio） */
    GEMINI_API_KEY("gemini-api-key"),

    /** 自定义 Gemini 兼容中转地址 + 独立 API Key */
    GEMINI_RELAY("gemini-api-key"),
    ;

    val usesApiKey: Boolean get() = this == GEMINI_API_KEY || this == GEMINI_RELAY
    val usesGoogleOAuth: Boolean get() = this == GOOGLE_ACCOUNT || this == GOOGLE_ENTERPRISE
}

/** Antigravity 的执行 / 权限模式，与 `agy acp` 的 `availableModes` 一一对应。 */
enum class AntigravityPermissionMode(val wire: String, val defaultLabel: String) {
    DEFAULT("default", "Default"),
    ACCEPT_EDITS("accept-edits", "Accept edits"),
    AUTO("auto", "Auto"),
    PLAN("plan", "Plan"),
    ;

    companion object {
        fun fromWire(wire: String?): AntigravityPermissionMode? =
            entries.firstOrNull { it.wire == wire }
    }
}

/** `agy` 的思考强度档位（ACP `thought_level` 配置项的取值）。 */
val ANTIGRAVITY_EFFORT_LEVELS: List<String> = listOf("low", "medium", "high", "xhigh", "max")

/**
 * 保存在 `SettingsStore` 中的 Antigravity 连接与默认偏好（整体经 Keystore AES-GCM 加密）。
 *
 * 官方直连 key（[officialApiKey]）与自定义中转 key（[relayApiKey] + [relayBaseUrl]）严格分字段存放：
 * 从官方直连切到中转时绝不会把官方 key 自动带入第三方端点；账号模式下 [antigravityEnv] 与
 * [antigravityUnsetPrefix] 会双重清除所有 API Key 与中转地址变量。
 */
@Serializable
data class AntigravityConfig(
    val authMode: AntigravityAuthMode = AntigravityAuthMode.GOOGLE_ACCOUNT,
    val officialApiKey: String = "",
    val relayApiKey: String = "",
    val relayBaseUrl: String = "",
    val model: String = "",
    val effort: String = "",
    val mode: String = AntigravityPermissionMode.DEFAULT.wire,
) {
    val normalizedRelayBaseUrl: String get() = relayBaseUrl.trim().trimEnd('/')

    fun hasApiCredentials(): Boolean = when (authMode) {
        AntigravityAuthMode.GEMINI_API_KEY -> officialApiKey.isNotBlank()
        AntigravityAuthMode.GEMINI_RELAY -> relayApiKey.isNotBlank() && normalizedRelayBaseUrl.isNotBlank()
        AntigravityAuthMode.GOOGLE_ACCOUNT, AntigravityAuthMode.GOOGLE_ENTERPRISE -> false
    }
}

private val settingsJson = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
}

private val configJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun encodeAntigravityConfigJson(config: AntigravityConfig): String =
    configJson.encodeToString(AntigravityConfig.serializer(), config)

internal fun decodeAntigravityConfigJson(raw: String): AntigravityConfig {
    if (raw.isBlank()) return AntigravityConfig()
    return runCatching { configJson.decodeFromString(AntigravityConfig.serializer(), raw) }
        .getOrDefault(AntigravityConfig())
}

/**
 * 严格模式稀疏更新 `~/.gemini/antigravity-cli/settings.json` 中的 `modelProvider` 键。
 *
 * - [existing] == null（文件尚不存在）：创建干净对象。
 * - [existing] 非空但解析失败或不是 JSON Object：返回 `Result.failure`，**绝不覆盖原文件**，避免丢失已有权限与信任配置。
 * - 合法 JSON：仅增删 `modelProvider`，其余键原样保留。
 */
internal fun patchAntigravitySettingsJsonStrict(
    existing: String?,
    authMode: AntigravityAuthMode,
): Result<String> {
    val base: JsonObject = if (existing == null) {
        JsonObject(emptyMap())
    } else if (existing.isBlank()) {
        return Result.failure(IllegalStateException("settings.json is empty or truncated"))
    } else {
        runCatching { settingsJson.parseToJsonElement(existing).jsonObject }
            .getOrElse { return Result.failure(IllegalStateException("settings.json is invalid JSON: ${it.message}", it)) }
    }
    val updated = buildJsonObject {
        for ((k, v) in base) {
            if (k == "modelProvider") continue
            put(k, v)
        }
        if (authMode.usesApiKey) {
            put("modelProvider", JsonPrimitive("gemini"))
        }
    }
    return Result.success(settingsJson.encodeToString(JsonObject.serializer(), updated) + "\n")
}

private val GOOGLE_AUTH_HOSTS = setOf(
    "accounts.google.com",
    "oauth2.googleapis.com",
)

private val GOOGLE_OAUTH_PATHS = setOf(
    "/o/oauth2/v2/auth",
    "/o/oauth2/auth",
)

/**
 * 严格校验 Google OAuth 授权页 URL。
 *
 * 除验证来源绑定到本次子进程（随机 nonce / stdout）外，还校验：
 * 1. 仅允许 `https`、无 `userInfo`、官方 OAuth 域名与精确授权端点路径；
 * 2. 必须是 `response_type=code` 且带非空 `client_id`；
 * 3. `redirect_uri` 只能落在本机回环（`http://localhost` / `http://127.0.0.1` / `http://[::1]`）、
 *    OOB 或 Google 官方回调域名下，阻止将授权码导向第三方钓鱼站。
 */
internal fun isGoogleAuthorizeUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (uri.rawUserInfo != null) return false
    val host = uri.host?.lowercase() ?: return false
    if (host !in GOOGLE_AUTH_HOSTS) return false
    if (uri.path !in GOOGLE_OAUTH_PATHS) return false

    val query = parseQueryParams(uri.rawQuery)
    if (query["response_type"] != "code") return false
    if (query["client_id"].isNullOrBlank()) return false
    val redirect = query["redirect_uri"] ?: return false
    return isAllowedOAuthRedirectUri(redirect)
}

private fun isAllowedOAuthRedirectUri(raw: String): Boolean {
    if (raw == "urn:ietf:wg:oauth:2.0:oob") return true
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    if (uri.rawUserInfo != null) return false
    val scheme = uri.scheme?.lowercase() ?: return false
    val host = uri.host?.lowercase() ?: return false
    if (scheme == "http" && host in setOf("localhost", "127.0.0.1", "[::1]", "::1")) return true
    if (scheme == "https" && (
            host == "antigravity.google" ||
                host == "codeassist.google.com" ||
                host == "accounts.google.com" ||
                host.endsWith(".google.com") ||
                host.endsWith(".googleapis.com")
            )
    ) {
        return true
    }
    return false
}

private fun parseQueryParams(rawQuery: String?): Map<String, String> {
    if (rawQuery.isNullOrBlank()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (part in rawQuery.split('&')) {
        if (part.isEmpty()) continue
        val eq = part.indexOf('=')
        val rawKey = if (eq >= 0) part.substring(0, eq) else part
        val rawVal = if (eq >= 0) part.substring(eq + 1) else ""
        val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
        val value = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
        out[key] = value
    }
    return out
}

private val URL_CANDIDATE_REGEX = Regex("""https://[^\s"'<>)\]]+""")

/**
 * 从已完成换行的文本行中提取第一条合法的 Google OAuth 授权 URL。
 * 调用方应仅在收到完整行（以换行符结束）后调用，避免跨 chunk 截断 query string。
 */
internal fun extractGoogleAuthorizeUrl(line: String): String? =
    URL_CANDIDATE_REGEX.findAll(line)
        .map { it.value.trimEnd('.', ',', ';') }
        .firstOrNull(::isGoogleAuthorizeUrl)

/**
 * 组装启动 `agy` 进程的环境变量（由本次调用的不可变 [config] 唯一决定）。
 *
 * 关键不变量：
 * 1. 始终设置 `AGY_CLI_DISABLE_AUTO_UPDATE=true`；
 * 2. 绝不传递 `DBUS_SESSION_BUS_ADDRESS`，确保无 D-Bus 的 proot 自动走文件凭证存储；
 * 3. 账号模式绝不注入任何 API Key 或 Base URL；
 * 4. 官方直连模式只注入 [AntigravityConfig.officialApiKey]，绝不注入 `GOOGLE_GEMINI_BASE_URL`；
 * 5. 中转模式只注入 [AntigravityConfig.relayApiKey] 与 [AntigravityConfig.normalizedRelayBaseUrl]。
 */
internal fun antigravityEnv(
    config: AntigravityConfig,
    caBundle: String = ANTIGRAVITY_CA_BUNDLE,
    extra: Map<String, String> = emptyMap(),
): Map<String, String> = buildMap {
    put("PATH", ANTIGRAVITY_PATH)
    put("HOME", "/root")
    put("SSL_CERT_FILE", caBundle)
    put("SSL_CERT_DIR", caBundle.substringBeforeLast('/'))
    put("AGY_CLI_DISABLE_AUTO_UPDATE", "true")
    when (config.authMode) {
        AntigravityAuthMode.GEMINI_API_KEY -> {
            if (config.officialApiKey.isNotBlank()) put("GEMINI_API_KEY", config.officialApiKey)
        }
        AntigravityAuthMode.GEMINI_RELAY -> {
            if (config.relayApiKey.isNotBlank()) put("GEMINI_API_KEY", config.relayApiKey)
            if (config.normalizedRelayBaseUrl.isNotBlank()) put("GOOGLE_GEMINI_BASE_URL", config.normalizedRelayBaseUrl)
        }
        AntigravityAuthMode.GOOGLE_ACCOUNT, AntigravityAuthMode.GOOGLE_ENTERPRISE -> Unit
    }
    for ((k, v) in extra) {
        if (k == "DBUS_SESSION_BUS_ADDRESS") continue
        if (k in ANTIGRAVITY_API_AUTH_ENV_KEYS) continue
        put(k, v)
    }
}

/**
 * 登录 shell（`bash -l`）加载 `/etc/profile` / `~/.profile` 之后、执行 `agy` 之前清除残留变量：
 * - Google 账号模式：清除所有 API Key 与 Base URL；
 * - 官方 API Key 直连模式：同样清除 `GOOGLE_GEMINI_BASE_URL`，防止旧 profile 把官方 key 导向中转；
 * - 中转模式：清除无关的 `GOOGLE_API_KEY` / `AGY_ADC_AUTH` / `DBUS_SESSION_BUS_ADDRESS`。
 */
internal fun antigravityUnsetPrefix(authMode: AntigravityAuthMode): String = when (authMode) {
    AntigravityAuthMode.GOOGLE_ACCOUNT, AntigravityAuthMode.GOOGLE_ENTERPRISE ->
        "unset GEMINI_API_KEY GOOGLE_API_KEY GOOGLE_GEMINI_BASE_URL AGY_ADC_AUTH DBUS_SESSION_BUS_ADDRESS CI SSH_CONNECTION SSH_CLIENT SSH_TTY"
    AntigravityAuthMode.GEMINI_API_KEY ->
        "unset GOOGLE_GEMINI_BASE_URL GOOGLE_API_KEY AGY_ADC_AUTH DBUS_SESSION_BUS_ADDRESS CI SSH_CONNECTION SSH_CLIENT SSH_TTY"
    AntigravityAuthMode.GEMINI_RELAY ->
        "unset GOOGLE_API_KEY AGY_ADC_AUTH DBUS_SESSION_BUS_ADDRESS CI SSH_CONNECTION SSH_CLIENT SSH_TTY"
}

internal val ANTIGRAVITY_API_AUTH_ENV_KEYS: Set<String> = setOf(
    "GEMINI_API_KEY",
    "GOOGLE_API_KEY",
    "GOOGLE_GEMINI_BASE_URL",
    "AGY_ADC_AUTH",
)

const val ANTIGRAVITY_BIN = "/opt/antigravity/bin/agy"
const val ANTIGRAVITY_CA_BUNDLE = "/etc/ssl/certs/min-antigravity-ca.crt"
const val ANTIGRAVITY_SETTINGS_REL = "root/.gemini/antigravity-cli/settings.json"
const val ANTIGRAVITY_MANIFEST_BASE = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests"
const val ANTIGRAVITY_PATH = "/opt/antigravity/bin:/opt/codex/bin:/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
