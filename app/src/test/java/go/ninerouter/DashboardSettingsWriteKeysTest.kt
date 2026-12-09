package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONObject

/**
 * What a write built from `DashboardSettings` carries.
 *
 * [DashboardSettings.writableKeys] is the contract this class's own KDoc
 * names — "every field build may emit... a key absent here is a field the
 * screen cannot write" — but the accessors that walk that list,
 * [DashboardSettings.valueOf] and [DashboardSettings.with], are a
 * hand-written `when` per key. `advancedSettingsVisible` was in the list and
 * parsed out of a GET, yet had no branch in either accessor, so every body
 * [DashboardSettings.changes] assembled silently dropped the dashboard's
 * Display preference: the write sent 49 of the 50 keys the object claims to
 * carry, and a `with` of that key was a no-op that answered `this` unchanged.
 *
 * The two tests below pin the contract rather than the bug: the first walks
 * every key in `writableKeys` and the second round-trips a value through
 * `with` back out of `valueOf`. Both fail on any key that is added to the
 * list without a branch, which is the only way this class can drift again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardSettingsWriteKeysTest {

    /** Every field at a non-null value, so no accessor can answer "unset". */
    private fun everythingSet(): DashboardSettings = DashboardSettings(
        headroomEnabled = true,
        headroomUrl = "http://127.0.0.1:8787",
        headroomTimeoutMs = 5000,
        headroomKompress = true,
        headroomCodeAware = false,
        semanticCacheEnabled = true,
        semanticCacheTTL = 3600,
        semanticCacheMaxEntries = 1000,
        requireLogin = true,
        requireApiKey = true,
        authMode = "password",
        ssoType = "oidc",
        oidcIssuerUrl = "https://issuer.example.com",
        oidcClientId = "client-id",
        oidcScopes = "openid email",
        oidcLoginLabel = "Sign in",
        samlEntryPoint = "https://saml.example.com",
        samlIssuer = "https://issuer.example.com",
        samlCert = "-----BEGIN CERTIFICATE-----",
        samlLoginLabel = "SSO",
        samlAttributeEmail = "email",
        samlAttributeName = "name",
        sessionTimeout = "24h",
        // Not a writable key: the server strips it from GET and refuses it
        // on write, so it must not appear in a body.
        hasPassword = true,
        fallbackStrategy = "priority",
        comboStrategy = "round-robin",
        stickyRoundRobinLimit = 50,
        comboStickyRoundRobinLimit = 20,
        forceFallback = true,
        enableObservability = true,
        observabilityMode = "full",
        retentionDays = 30,
        maxRequestRecords = 100000,
        usageHistoryRetentionDays = 90,
        systemPromptEnabled = true,
        systemPromptPrefix = "You are helpful.",
        systemPromptSuffix = "Be brief.",
        tunnelDashboardAccess = true,
        tunnelWatchdogEnabled = true,
        tunnelWorkerUrl = "https://worker.example.com",
        outboundProxyEnabled = true,
        outboundProxyUrl = "socks5://127.0.0.1:1080",
        outboundNoProxy = "localhost",
        appName = "9Router",
        appLogoUrl = "https://example.com/logo.png",
        navVisibility = JSONObject().put("usage", true),
        displayCurrency = JSONObject().put("code", "USD"),
        advancedSettingsVisible = true,
        autoUpdate = true,
        tenantQuotaDefault = 1000000L,
        tenantExpiryDays = 30L,
    )

    /**
     * The write body carries exactly the keys the contract names.
     *
     * One missing branch is invisible at runtime — the dropped key is simply
     * absent from the PUT — and no screen reported it, because a value the
     * operator set through one path (the Display preference) travels through
     * the store's own map rather than through this one. The claim here is the
     * assertion that catches it: the set the body carries and the set the
     * contract names are the same set, no more and no fewer.
     */
    @Test
    fun `changes carries every writable key and nothing else`() {
        val changes = everythingSet().changes()

        assertEquals(
            "changes() must carry every key writableKeys names, and only those",
            DashboardSettings.writableKeys.toSet(),
            changes.keys,
        )
        assertEquals(
            "the Display preference is a writable key and must be emitted",
            true,
            changes["advancedSettingsVisible"],
        )
    }

    /**
     * A value written through `with` reads back through `valueOf`.
     *
     * `with` answers `this` for a key it has no branch for — the setter
     * becomes a no-op that reports success — so the round trip is the claim
     * that a key is settable at all. `null` is the other half: a `with` that
     * stores the value but reads back `null` would fail the same pin.
     */
    @Test
    fun `with round-trips every writable key through valueOf`() {
        DashboardSettings.writableKeys.forEach { key ->
            val before = DashboardSettings().valueOf(key)
            val written = DashboardSettings().with(key, SAMPLE.getValue(key))
            val after = written.valueOf(key)
            assertNull(
                "an unset object must not carry a value for $key",
                before,
            )
            assertEquals(
                "with(\"$key\", sample) must read back through valueOf",
                SAMPLE[key],
                after,
            )
        }
    }

    private companion object {
        /**
         * One settable value per key, of the JSON-ready type that key takes.
         *
         * Typed by the field, not by a cast inside `with`: a sample of the
         * wrong type would be coerced to `null` by the `as?` and the test
         * would pass on a key whose branch silently discards its input.
         */
        val SAMPLE: Map<String, Any> = mapOf(
            "headroomEnabled" to true,
            "headroomUrl" to "http://127.0.0.1:8787",
            "headroomTimeoutMs" to 5000,
            "headroomKompress" to true,
            "headroomCodeAware" to false,
            "semanticCacheEnabled" to true,
            "semanticCacheTTL" to 3600,
            "semanticCacheMaxEntries" to 1000,
            "requireLogin" to true,
            "requireApiKey" to true,
            "authMode" to "password",
            "ssoType" to "oidc",
            "oidcIssuerUrl" to "https://issuer.example.com",
            "oidcClientId" to "client-id",
            "oidcScopes" to "openid email",
            "oidcLoginLabel" to "Sign in",
            "samlEntryPoint" to "https://saml.example.com",
            "samlIssuer" to "https://issuer.example.com",
            "samlCert" to "-----BEGIN CERTIFICATE-----",
            "samlLoginLabel" to "SSO",
            "samlAttributeEmail" to "email",
            "samlAttributeName" to "name",
            "sessionTimeout" to "24h",
            "fallbackStrategy" to "priority",
            "comboStrategy" to "round-robin",
            "stickyRoundRobinLimit" to 50,
            "comboStickyRoundRobinLimit" to 20,
            "forceFallback" to true,
            "enableObservability" to true,
            "observabilityMode" to "full",
            "retentionDays" to 30,
            "maxRequestRecords" to 100000,
            "usageHistoryRetentionDays" to 90,
            "systemPromptEnabled" to true,
            "systemPromptPrefix" to "You are helpful.",
            "systemPromptSuffix" to "Be brief.",
            "tunnelDashboardAccess" to true,
            "tunnelWatchdogEnabled" to true,
            "tunnelWorkerUrl" to "https://worker.example.com",
            "outboundProxyEnabled" to true,
            "outboundProxyUrl" to "socks5://127.0.0.1:1080",
            "outboundNoProxy" to "localhost",
            "appName" to "9Router",
            "appLogoUrl" to "https://example.com/logo.png",
            "navVisibility" to JSONObject().put("usage", true),
            "displayCurrency" to JSONObject().put("code", "USD"),
            "advancedSettingsVisible" to true,
            "autoUpdate" to true,
            "tenantQuotaDefault" to 1000000L,
            "tenantExpiryDays" to 30L,
        )
    }
}