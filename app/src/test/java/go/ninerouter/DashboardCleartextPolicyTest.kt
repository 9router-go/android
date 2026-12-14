package go.ninerouter.app

import android.webkit.WebSettings
import androidx.test.core.app.ApplicationProvider
import go.ninerouter.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The two loopback-scoping decisions the dashboard WebView makes, pinned.
 *
 * Both are silent downgrades when they regress: a wider
 * `network_security_config` permits cleartext to every host and nothing on
 * screen changes, and MIXED_CONTENT_ALWAYS_ALLOW only matters on a page
 * somebody typed. AGENTS.md §4.6 requires the allowance stay scoped to
 * loopback, so each half gets its own assertion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardCleartextPolicyTest {

    /**
     * The built resource is the evidence, not the source: parse
     * `R.xml.network_security_config` the way the platform does and assert
     * the base-config denies while both loopback domains keep their grant.
     */
    @Test
    fun `base-config denies cleartext and loopback keeps its grant`() {
        val parser = ApplicationProvider.getApplicationContext<android.content.Context>()
            .resources.getXml(R.xml.network_security_config)
        val baseConfigs = mutableListOf<String?>()
        val domains = mutableListOf<String>()
        // The permission rides on domain-config, not on each domain inside it,
        // so the encloser's value is what a domain keeps.
        var domainConfigValue: String? = null
        while (true) {
            when (parser.next()) {
                org.xmlpull.v1.XmlPullParser.END_DOCUMENT -> break
                org.xmlpull.v1.XmlPullParser.START_TAG -> when (parser.name) {
                    "base-config" -> baseConfigs +=
                        parser.getAttributeValue(null, "cleartextTrafficPermitted")
                    "domain-config" -> domainConfigValue =
                        parser.getAttributeValue(null, "cleartextTrafficPermitted")
                    "domain" -> domains += domainConfigValue ?: ""
                }
                org.xmlpull.v1.XmlPullParser.END_TAG ->
                    if (parser.name == "domain-config") domainConfigValue = null
            }
        }

        assertEquals(1, baseConfigs.size)
        assertEquals("false", baseConfigs.single())
        // Both loopback spellings stay permitted: the dashboard is served from
        // 127.0.0.1 and the config would deny it with these gone.
        assertEquals(listOf("true", "true"), domains)
    }

    /**
     * The stored dashboard password is app-private and backup-excluded, so
     * the two exposure routes the store's KDoc rules out are pinned: the
     * credential never rides cloud backup, and only a rooted device can
     * read it.
     */
    @Test
    fun `the stored password is excluded from cloud backup`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val info = app.packageManager.getApplicationInfo(app.packageName, 0)
        assertFalse(
            "allowBackup must stay false; the SharedPreferences hold the dashboard password",
            info.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP != 0,
        )
    }

    /**
     * The WebView's own mode for the URL the fragment builds. The typed https
     * origin is the case the ALWAYS_ALLOW mode was spoofable through, so both
     * answers are pinned: the real dashboard changes nothing, and the typed
     * one cannot pull http subresources.
     */
    @Test
    fun `mixed content is never allowed whatever the origin`() {
        assertEquals(
            WebSettings.MIXED_CONTENT_NEVER_ALLOW,
            dashboardMixedContentMode("http://127.0.0.1:20130/"),
        )
        assertEquals(
            WebSettings.MIXED_CONTENT_NEVER_ALLOW,
            dashboardMixedContentMode("http://localhost:20130/"),
        )
        assertEquals(
            WebSettings.MIXED_CONTENT_NEVER_ALLOW,
            dashboardMixedContentMode("https://gateway.example/"),
        )
    }
}