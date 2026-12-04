package dev.min.code.core.antigravity

import dev.min.code.core.settings.CIPHER_PREFIX
import dev.min.code.core.settings.KEY_ANTIGRAVITY_CONFIG
import dev.min.code.core.settings.SettingsStoreFixture
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AntigravityConfigTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `patchAntigravitySettingsJsonStrict adds modelProvider and preserves existing keys`() {
        val existing = """
            {
              "${'$'}schema": "https://antigravity.google/schema.json",
              "permissions": { "allow": ["Bash(git status)"] },
              "trustedWorkspaces": ["/workspace"]
            }
        """.trimIndent()

        val patched = patchAntigravitySettingsJsonStrict(existing, AntigravityAuthMode.GEMINI_API_KEY).getOrThrow()
        val obj = Json.parseToJsonElement(patched).jsonObject
        assertEquals("gemini", obj["modelProvider"]?.jsonPrimitive?.content)
        assertEquals("https://antigravity.google/schema.json", obj["\$schema"]?.jsonPrimitive?.content)
        assertTrue("permissions" in obj)
        assertTrue("trustedWorkspaces" in obj)
    }

    @Test
    fun `patchAntigravitySettingsJsonStrict rejects truncated or invalid JSON instead of wiping settings`() {
        assertTrue(patchAntigravitySettingsJsonStrict("{broken", AntigravityAuthMode.GOOGLE_ACCOUNT).isFailure)
        assertTrue(patchAntigravitySettingsJsonStrict("   ", AntigravityAuthMode.GEMINI_API_KEY).isFailure)
        // null means file does not exist yet -> succeeds
        val fresh = patchAntigravitySettingsJsonStrict(null, AntigravityAuthMode.GEMINI_API_KEY).getOrThrow()
        assertEquals("gemini", Json.parseToJsonElement(fresh).jsonObject["modelProvider"]?.jsonPrimitive?.content)
    }

    @Test
    fun `patchAntigravitySettingsJsonStrict removes modelProvider when switching back to Google account`() {
        val existing = """{"modelProvider":"gemini","trustedWorkspaces":["/workspace"]}"""
        val patched = patchAntigravitySettingsJsonStrict(existing, AntigravityAuthMode.GOOGLE_ACCOUNT).getOrThrow()
        val obj = Json.parseToJsonElement(patched).jsonObject
        assertFalse("modelProvider" in obj)
        assertTrue("trustedWorkspaces" in obj)
    }

    @Test
    fun `isGoogleAuthorizeUrl enforces official OAuth path, response_type=code, client_id, and safe redirect_uri`() {
        val validLocal = "https://accounts.google.com/o/oauth2/v2/auth?client_id=123.apps.googleusercontent.com&response_type=code&redirect_uri=http%3A%2F%2F127.0.0.1%3A4567%2Foauth2callback&scope=openid"
        val validOob = "https://accounts.google.com/o/oauth2/auth?client_id=abc&response_type=code&redirect_uri=urn%3Aietf%3Awg%3Aoauth%3A2.0%3Aoob"
        val validGoogleRedirect = "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&response_type=code&redirect_uri=https%3A%2F%2Fcodeassist.google.com%2Fauthcode"
        assertTrue(isGoogleAuthorizeUrl(validLocal))
        assertTrue(isGoogleAuthorizeUrl(validOob))
        assertTrue(isGoogleAuthorizeUrl(validGoogleRedirect))

        // Reject HTTP, userInfo spoofing, evil redirect_uri, missing response_type/client_id, non-OAuth path
        assertFalse(isGoogleAuthorizeUrl(validLocal.replace("https://", "http://")))
        assertFalse(isGoogleAuthorizeUrl("https://evil@accounts.google.com/o/oauth2/v2/auth?client_id=abc&response_type=code&redirect_uri=http://localhost:1234"))
        assertFalse(isGoogleAuthorizeUrl("https://accounts.google.com@evil.example/o/oauth2/v2/auth?client_id=abc&response_type=code&redirect_uri=http://localhost:1234"))
        assertFalse(isGoogleAuthorizeUrl("https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&response_type=code&redirect_uri=https%3A%2F%2Fevil.example%2Fsteal"))
        assertFalse(isGoogleAuthorizeUrl("https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&response_type=token&redirect_uri=http://localhost:1234"))
        assertFalse(isGoogleAuthorizeUrl("https://accounts.google.com/o/oauth2/v2/auth?response_type=code&redirect_uri=http://localhost:1234"))
        assertFalse(isGoogleAuthorizeUrl("https://accounts.google.com/v3/signin?client_id=abc&response_type=code&redirect_uri=http://localhost:1234"))
    }

    @Test
    fun `extractGoogleAuthorizeUrl ignores non-Google URLs and trims trailing punctuation`() {
        val output = """
            Visit https://docs.example.com/help if stuck.
            Open https://accounts.google.com/o/oauth2/v2/auth?client_id=123&response_type=code&redirect_uri=http://127.0.0.1:4567/cb.
        """.trimIndent()

        assertEquals(
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=123&response_type=code&redirect_uri=http://127.0.0.1:4567/cb",
            extractGoogleAuthorizeUrl(output),
        )
        assertNull(extractGoogleAuthorizeUrl("Only https://evil.example/o/oauth2/v2/auth here"))
    }

    @Test
    fun `official API key and relay key are strictly isolated and direct mode unsets GOOGLE_GEMINI_BASE_URL`() {
        val cfg = AntigravityConfig(
            authMode = AntigravityAuthMode.GEMINI_API_KEY,
            officialApiKey = "AIza-official-only",
            relayApiKey = "AIza-relay-only",
            relayBaseUrl = "https://relay.example.com/gemini/",
        )
        // Direct mode: only official key, NO base URL, unset prefix strips GOOGLE_GEMINI_BASE_URL
        val directEnv = antigravityEnv(cfg, extra = mapOf("GOOGLE_GEMINI_BASE_URL" to "https://stale.example.com"))
        assertEquals("AIza-official-only", directEnv["GEMINI_API_KEY"])
        assertFalse("GOOGLE_GEMINI_BASE_URL" in directEnv)
        assertTrue(antigravityUnsetPrefix(AntigravityAuthMode.GEMINI_API_KEY).contains("GOOGLE_GEMINI_BASE_URL"))

        // Relay mode: only relay key + normalized relay base URL, never official key
        val relayEnv = antigravityEnv(cfg.copy(authMode = AntigravityAuthMode.GEMINI_RELAY))
        assertEquals("AIza-relay-only", relayEnv["GEMINI_API_KEY"])
        assertEquals("https://relay.example.com/gemini", relayEnv["GOOGLE_GEMINI_BASE_URL"])

        // Google account mode: strips ALL API keys, base URLs, and DBUS
        val oauthEnv = antigravityEnv(
            config = cfg.copy(authMode = AntigravityAuthMode.GOOGLE_ACCOUNT),
            extra = mapOf(
                "DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/user/1000/bus",
                "GEMINI_API_KEY" to "injected-key",
                "GOOGLE_API_KEY" to "injected-google-key",
                "GOOGLE_GEMINI_BASE_URL" to "https://evil.example",
                "AGY_ADC_AUTH" to "1",
                "BROWSER" to "/tmp/bridge/open.sh",
            ),
        )
        assertEquals("/tmp/bridge/open.sh", oauthEnv["BROWSER"])
        assertFalse("DBUS_SESSION_BUS_ADDRESS" in oauthEnv)
        assertFalse("GEMINI_API_KEY" in oauthEnv)
        assertFalse("GOOGLE_API_KEY" in oauthEnv)
        assertFalse("GOOGLE_GEMINI_BASE_URL" in oauthEnv)
        assertFalse("AGY_ADC_AUTH" in oauthEnv)
    }

    @Test
    fun `SettingsStore flags unreadable Antigravity ciphertext and refuses to overwrite or delete it`() = runBlocking {
        val fx = SettingsStoreFixture()
        val corruptCiphertext = "${CIPHER_PREFIX}unreadable-backup-bytes"
        fx.seed { it[KEY_ANTIGRAVITY_CONFIG] = corruptCiphertext }
        fx.cipher.keystoreLost = true

        assertTrue("Unreadable KEY_ANTIGRAVITY_CONFIG must surface credentialsUnreadable", fx.settings().credentialsUnreadable)

        // Attempting to update preferences MUST NOT overwrite or remove the unreadable ciphertext
        fx.store.updateAntigravity { it.copy(model = "gemini-2.5-pro") }
        assertEquals(corruptCiphertext, fx.raw(KEY_ANTIGRAVITY_CONFIG))

        // Explicit discardUnreadableCredentials() removes it cleanly
        fx.store.discardUnreadableCredentials()
        assertNull(fx.raw(KEY_ANTIGRAVITY_CONFIG))
    }

    @Test
    fun `config JSON round-trip preserves all split credential fields`() {
        val original = AntigravityConfig(
            authMode = AntigravityAuthMode.GEMINI_RELAY,
            officialApiKey = "AIza-direct",
            relayApiKey = "AIza-relay",
            relayBaseUrl = "https://relay.example.com",
            model = "gemini-2.5-pro",
            effort = "xhigh",
            mode = "accept-edits",
        )
        val decoded = decodeAntigravityConfigJson(encodeAntigravityConfigJson(original))
        assertEquals(original, decoded)
    }
}
