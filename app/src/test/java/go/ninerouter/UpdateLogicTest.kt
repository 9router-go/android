package go.ninerouter.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONException
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the pieces of the update path that are pure logic and invisible at
 * runtime: which releases a channel accepts, which version is newer, and how
 * the release feed is parsed into releases.
 *
 * These are easy to get subtly wrong in a way that only shows up when a release
 * actually ships. A string comparison of `1.9.10` vs `1.9.9` says the former is
 * older; a channel filter that forgets the `-exp` marker offers experimental
 * builds to an operator who asked for stable; a hand-parsed feed invents a
 * release out of a changelog that quotes the feed's own field names. None of
 * these failures is visible in a screenshot.
 *
 * Robolectric supplies the Android `org.json` implementation the parser uses,
 * so the suite is deterministic and offline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateLogicTest {
    @Test
    fun `stable channel accepts a plain version`() {
        assertTrue(UpdateConfig.accepts(UpdateConfig.CHANNEL_STABLE, "1.9.14"))
    }

    @Test
    fun `stable channel refuses an experimental build`() {
        assertFalse(UpdateConfig.accepts(UpdateConfig.CHANNEL_STABLE, "1.9.15-exp.16"))
    }

    @Test
    fun `experimental channel accepts both`() {
        assertTrue(UpdateConfig.accepts(UpdateConfig.CHANNEL_EXPERIMENTAL, "1.9.14"))
        assertTrue(UpdateConfig.accepts(UpdateConfig.CHANNEL_EXPERIMENTAL, "1.9.15-exp.16"))
    }

    @Test
    fun `a v prefix does not change the channel decision`() {
        assertFalse(UpdateConfig.accepts(UpdateConfig.CHANNEL_STABLE, "v1.9.15-exp.16"))
    }

    @Test
    fun `an unknown channel falls back to stable, not experimental`() {
        // A typo in the stored value must not start offering experimental
        // builds to someone who asked for stable.
        assertFalse(UpdateConfig.accepts("stabel", "1.9.15-exp.16"))
        assertTrue(UpdateConfig.accepts("stabel", "1.9.14"))
    }

    @Test
    fun `numeric compare orders double-digit minors correctly`() {
        // The case a lexicographic compare gets backwards.
        assertTrue(InAppUpdater.isNewer("1.9.10", "1.9.9"))
        assertFalse(InAppUpdater.isNewer("1.9.9", "1.9.10"))
    }

    @Test
    fun `same version is not an update`() {
        assertFalse(InAppUpdater.isNewer("1.9.14", "1.9.14"))
        assertFalse(InAppUpdater.isNewer("1.9.15-exp.16", "1.9.15-exp.16"))
    }

    @Test
    fun `an experimental build is not newer than its stable base`() {
        // The suffix distinguishes builds within a base version; it does not
        // make the base newer.
        assertFalse(InAppUpdater.isNewer("1.9.15-exp.16", "1.9.15"))
    }

    @Test
    fun `a newer base wins regardless of suffix`() {
        assertTrue(InAppUpdater.isNewer("1.10.0-exp.1", "1.9.99"))
    }

    @Test
    fun `a v prefix does not affect the comparison`() {
        assertTrue(InAppUpdater.isNewer("v1.9.15", "1.9.14"))
    }

    @Test
    fun `a shorter version treats missing parts as zero`() {
        assertTrue(InAppUpdater.isNewer("1.9.14.1", "1.9.14"))
        assertFalse(InAppUpdater.isNewer("1.9", "1.9.0"))
    }

    @Test
    fun `a later experimental build is newer than an earlier one on the same base`() {
        // The regression this pins: the suffix used to be stripped before
        // comparing, so every -exp.N on one base compared equal and an operator
        // on the experimental channel was told they were up to date forever.
        assertTrue(InAppUpdater.isNewer("1.9.16-exp.13", "1.9.16-exp.2"))
        assertFalse(InAppUpdater.isNewer("1.9.16-exp.2", "1.9.16-exp.13"))
        assertTrue(InAppUpdater.isNewer("1.9.17-exp.9", "1.9.17-exp.10").not())
        assertTrue(InAppUpdater.isNewer("1.9.17-exp.10", "1.9.17-exp.9"))
    }

    @Test
    fun `experimental numbering compares numerically, not as text`() {
        // "exp.9" > "exp.13" as a string, which is the wrong answer.
        assertTrue(InAppUpdater.compare("1.9.17-exp.13", "1.9.17-exp.9") > 0)
        assertTrue(InAppUpdater.compare("1.9.17-exp.9", "1.9.17-exp.13") < 0)
    }

    @Test
    fun `the stable build of a base outranks its experimental builds`() {
        assertTrue(InAppUpdater.isNewer("1.9.15", "1.9.15-exp.16"))
        assertFalse(InAppUpdater.isNewer("1.9.15-exp.16", "1.9.15"))
    }

    @Test
    fun `a gateway binary asset is matched by name and ABI`() {
        val json = """
            [
              {
                "tag_name": "v1.9.17-exp.13",
                "assets": [
                  {"name":"9router-go-linux-amd64","browser_download_url":"https://x/linux","size":10},
                  {"name":"9router-go-android-arm64","browser_download_url":"https://x/arm64","size":44},
                  {"name":"9router-go-android-arm64.apk","browser_download_url":"https://x/apk","size":67}
                ]
              }
            ]
        """.trimIndent()

        val release = parseReleases(json).first()
        assertEquals("https://x/arm64", release.gatewayBinaryAsset("arm64")?.url)
        assertEquals(44L, release.gatewayBinaryAsset("arm64")?.size)
        // The APK shares the stem and must never be resolved as the binary.
        assertNull(release.gatewayBinaryAsset("amd64"))
        assertEquals("https://x/arm64", release.gatewayBinaryAsset()?.url)
    }

    @Test
    fun `a release with only desktop assets has no gateway binary`() {
        val json = """
            [
              {
                "tag_name": "v1.9.17",
                "assets": [
                  {"name":"9router-go-linux-amd64","browser_download_url":"https://x/linux","size":10}
                ]
              }
            ]
        """.trimIndent()

        val release = parseReleases(json).first()
        assertNull(release.gatewayBinaryAsset("arm64"))
        assertNull(release.gatewayBinaryAsset())
    }

    // ---- gateway-binary-only update path ----
    //
    // These cover the failure the whole change exists for: the in-place updater
    // used to require a release that carried an APK, so a release shipping only
    // `9router-go-android-arm64` was never offered.

    /** Shorthand for a release carrying exactly [assets]. */

    @Test
    fun `the parser finds the android apk asset`() {
        val json = """
            [
              {
                "tag_name": "v1.9.15-exp.17",
                "body": "notes here",
                "assets": [
                  {"name":"9router-go-linux-amd64","browser_download_url":"https://x/linux","size":10},
                  {"name":"9router-go-android-arm64.apk","browser_download_url":"https://x/android","size":67179034}
                ]
              }
            ]
        """.trimIndent()

        val releases = parseReleases(json)
        assertEquals(1, releases.size)
        val release = releases.first()
        assertEquals("v1.9.15-exp.17", release.tagName)
        assertEquals("notes here", release.body)
        assertEquals("https://x/android", release.androidAsset?.url)
        assertEquals(67179034L, release.androidAsset?.size)
    }

    @Test
    fun `a release with no android apk is still parsed, with a null asset`() {
        val json = """
            [
              {
                "tag_name": "v1.9.14",
                "assets": [
                  {"name":"9router-go-linux-amd64","browser_download_url":"https://x/linux","size":10}
                ]
              }
            ]
        """.trimIndent()

        val release = parseReleases(json).first()
        assertEquals("v1.9.14", release.tagName)
        assertNull(release.androidAsset)
    }

    @Test
    fun `an escaped body is unescaped`() {
        val json = """
            [
              {
                "tag_name": "v1.9.14",
                "body": "line one\nline \"two\"",
                "assets": []
              }
            ]
        """.trimIndent()

        val release = parseReleases(json).first()
        assertEquals("line one\nline \"two\"", release.body)
    }

    @Test
    fun `a pretty-printed feed parses the same as a compact one`() {
        // GitHub pretty-prints when the response is large enough, and the first
        // version of this parser returned an empty list for this shape.
        val json = """
            [
              {
                "tag_name": "v1.9.15-exp.17",
                "body": "notes",
                "assets": [
                  {
                    "name": "9router-go-linux-amd64",
                    "browser_download_url": "https://x/linux",
                    "size": 10
                  },
                  {
                    "name": "9router-go-android-arm64.apk",
                    "browser_download_url": "https://x/android",
                    "size": 67179034
                  }
                ]
              }
            ]
        """.trimIndent()

        val release = parseReleases(json).first()
        assertEquals("v1.9.15-exp.17", release.tagName)
        assertEquals("https://x/android", release.androidAsset?.url)
        assertEquals(67179034L, release.androidAsset?.size)
    }

    @Test
    fun `two releases are parsed independently`() {
        // The filter picks the `.apk` asset, so these exercise that rather than
        // an "android" substring: the released APK is named 9router-go.apk and
        // carries no arch token at all.
        val json = """
            [
              {"tag_name":"v1.9.15-exp.17","assets":[{"name":"9router-go-android-arm64.apk","browser_download_url":"u1","size":1}]},
              {"tag_name":"v1.9.14","assets":[{"name":"9router-go-android-arm64.apk","browser_download_url":"u2","size":2}]}
            ]
        """.trimIndent()

        val releases = parseReleases(json)
        assertEquals(2, releases.size)
        assertEquals("u1", releases[0].androidAsset?.url)
        assertEquals("u2", releases[1].androidAsset?.url)
    }

    @Test
    fun `a bracket in an asset label does not truncate the asset array`() {
        // The failure mode this pins: the assets slice ran to the first `]`
        // after the `"assets"` key, so a label like "beta [v2]" ended the
        // array before the APK, the asset was never found, and the update
        // check reported "no update available" over a release that had one —
        // silently, forever.
        val json = """
            [
              {
                "tag_name": "v1.9.15-exp.17",
                "assets": [
                  {"label":"beta [v2]","name":"9router-go-linux-amd64","browser_download_url":"https://x/linux","size":10},
                  {"name":"9router-go-android-arm64.apk","browser_download_url":"https://x/android","size":67179034}
                ]
              }
            ]
        """.trimIndent()

        val release = parseReleases(json).first()
        assertEquals("v1.9.15-exp.17", release.tagName)
        assertEquals(2, release.assets.size)
        assertEquals("https://x/android", release.androidAsset?.url)
        assertEquals(67179034L, release.androidAsset?.size)
    }

    @Test
    fun `a release whose body contains a quote and a newline is unescaped`() {
        val json = """[{"tag_name":"v1.9.14","body":"say \"hi\"\nthen stop","assets":[]}]"""

        val release = parseReleases(json).first()
        assertEquals("say \"hi\"\nthen stop", release.body)
    }

    @Test
    fun `a non-ascii body survives the round trip`() {
        val json = """[{"tag_name":"v1.9.14","body":"caf\u00e9","assets":[]}]"""

        val release = parseReleases(json).first()
        assertEquals("café", release.body)
    }

    @Test
    fun `a release with no assets array is parsed with a null asset`() {
        val json = """[{"tag_name":"v1.9.14"}]"""

        val release = parseReleases(json).first()
        assertEquals("v1.9.14", release.tagName)
        assertNull(release.androidAsset)
    }

    @Test
    fun `an empty feed parses to nothing`() {
        assertTrue(parseReleases("[]").isEmpty())
    }

    @Test
    fun `a checksums file maps asset names to digests`() {
        val json = """
            [
              {
                "tag_name": "v1.9.14",
                "assets": [
                  {"name":"9router-go-android-arm64.apk","browser_download_url":"https://x/a","size":1}
                ]
              }
            ]
        """.trimIndent()
        val release = parseReleases(json).first()
            .copy(checksumsBody = "abc123  9router-go-linux-amd64\ndef456  *9router-go-android-arm64.apk\n")

        assertEquals("def456", release.sha256For("9router-go-android-arm64.apk"))
        assertEquals("abc123", release.sha256For("9router-go-linux-amd64"))
        assertNull(release.sha256For("not-in-the-file.apk"))
    }

    @Test
    fun `a release with no checksums file yields no digest`() {
        val json = """[{"tag_name":"v1.9.14","assets":[{"name":"a.apk","browser_download_url":"u","size":1}]}]"""
        val release = parseReleases(json).first()
        assertNull(release.sha256For("a.apk"))
    }

    /**
     * The binary-only path resolves a digest by asset *name*, because the
     * staged binary's URL is the one thing the release feed gives this app: the
     * install path has no asset object, only a URL. A lookup that kept matching
     * on a name the feed has already replaced would find nothing and refuse
     * every gateway-only update.
     */
    @Test
    fun `a binary download URL resolves to its published digest`() {
        val sums = listOf(
            "aaa  9router-go-linux-amd64",
            "bbb  *9router-go-android-arm64",
            "ccc  *9router-go-darwin-arm64",
        ).joinToString("\n")

        fun lookupFor(url: String) = parseChecksums(sums)[url.substringAfterLast('/')]

        assertEquals(
            "bbb",
            lookupFor("https://github.com/luqman-v1/9router-go/releases/download/v1.9.18/9router-go-android-arm64"),
        )
        // A URL naming an asset the release does not publish resolves to null,
        // which is what makes the caller refuse rather than stage unverified.
        assertNull(
            lookupFor("https://github.com/luqman-v1/9router-go/releases/download/v1.9.18/android-arm64.apk"),
        )
    }

    @Test
    fun `a checksum file with a binary-mode marker resolves the same`() {
        val map = parseChecksums("abc  *9router-go-android-arm64\n")

        assertEquals("abc", map["9router-go-android-arm64"])
    }

    @Test
    fun `an arch with no published build yields no binary asset`() {
        val json = """
            [
              {
                "tag_name": "v1.9.14",
                "assets": [
                  {"name":"9router-go-linux-amd64","browser_download_url":"https://x/1","size":1}
                ]
              }
            ]
        """.trimIndent()
        val release = parseReleases(json).first()

        // The release has no Android asset at all, so neither arch resolves one.
        assertNull(release.gatewayBinaryAsset("arm64"))
        assertNull(release.gatewayBinaryAsset("amd64"))
        assertNull(release.gatewayBinaryAsset())
    }

    // ---- release-feed parsing ----
    //
    // The parser that fills in every release above. Its failures are invisible
    // until a release actually ships with the payload shape that breaks it.

    @Test
    fun `a changelog quoting the feed's own field names does not split the feed`() {
        // The scenario the issue names: a changelog about this parser quotes
        // the feed's own field names, inside a markdown table of pipes and
        // brackets. Whatever a body contains, the asset list must stay this
        // release's own — the old parser's marker split let the body's text
        // decide where a release ends.
        val json = """
            [
              {
                "tag_name": "v1.9.18",
                "body": "## Changelog\n\n| Column | Value |\n| --- | --- |\n| \"tag_name\": \"v1.9.17\" | bumped |\n| \"assets\" | `[]` |\n",
                "assets": [
                  {"name": "9router-go.apk", "browser_download_url": "https://x/new", "size": 123}
                ]
              },
              {
                "tag_name": "v1.9.17",
                "body": "older",
                "assets": [
                  {"name": "9router-go.apk", "browser_download_url": "https://x/old", "size": 100}
                ]
              }
            ]
        """.trimIndent()

        val releases = parseReleases(json)
        assertEquals(2, releases.size)
        assertEquals("v1.9.18", releases[0].tagName)
        assertEquals(1, releases[0].assets.size)
        assertEquals("https://x/new", releases[0].androidAsset?.url)
        assertEquals(123L, releases[0].androidAsset?.size)
        assertEquals("v1.9.17", releases[1].tagName)
        assertEquals("https://x/old", releases[1].androidAsset?.url)
    }

    @Test
    fun `a body holding a nested release object does not invent an asset`() {
        // A migration note quoting the feed's own shape back at the parser,
        // escapes and all: the nested object must arrive as body text and
        // never as a release, an asset or a tag of its own.
        val json = """
            [{
              "tag_name": "v1.9.18",
              "body": "migrate config:\n{\"tag_name\":\"v9.9.9-fake\",\"assets\":[{\"name\":\"9router-go-fake.apk\",\"browser_download_url\":\"https://x/fake\",\"size\":1}]}\ndone",
              "assets": [
                {"name": "9router-go.apk", "browser_download_url": "https://x/real", "size": 55}
              ]
            }]
        """.trimIndent()

        val release = parseReleases(json).single()
        assertEquals("v1.9.18", release.tagName)
        assertEquals(1, release.assets.size)
        assertEquals("https://x/real", release.androidAsset?.url)
        assertEquals(
            "migrate config:\n{\"tag_name\":\"v9.9.9-fake\",\"assets\":[{\"name\":\"9router-go-fake.apk\",\"browser_download_url\":\"https://x/fake\",\"size\":1}]}\ndone",
            release.body,
        )
    }

    @Test
    fun `escaped quotes backslashes and control escapes round-trip`() {
        // The old unescape passed every escape it did not know through as the
        // bare letter, so "\b" rendered as "b".
        val json = """[{"tag_name":"v1.9.18","body":"say \"hi\" C:\\path\\to \b\f\/ done","assets":[]}]"""

        val release = parseReleases(json).single()
        assertEquals("say \"hi\" C:\\path\\to \b\u000C/ done", release.body)
    }

    @Test
    fun `an asset listed after its url is still found`() {
        // Field order is not a contract GitHub owes anyone. The old parser
        // read name, url and size out of the text *after* the "name" marker,
        // so an asset carrying its name last lost its url and was dropped —
        // "no update available" over a release that had one.
        val json =
            """[{"tag_name":"v1.9.18","assets":[{"browser_download_url":"https://x/apk","size":67,"name":"9router-go.apk"}]}]"""

        val release = parseReleases(json).single()
        assertEquals(1, release.assets.size)
        assertEquals("9router-go.apk", release.androidAsset?.name)
        assertEquals("https://x/apk", release.androidAsset?.url)
        assertEquals(67L, release.androidAsset?.size)
    }

    @Test
    fun `a unicode-escaped asset name resolves to its real characters`() {
        // The old parser read the name as raw document text, so an escape
        // sequence in it arrived as the literal backslash-u sequence and the
        // digest lookup keyed on the real name missed.
        val json =
            """[{"tag_name":"v1.9.18","assets":[{"name":"9router-go-\u65e5\u672c.apk","browser_download_url":"https://x/apk","size":7}]}]"""

        val release = parseReleases(json).single()
        assertEquals("9router-go-\u65e5\u672c.apk", release.androidAsset?.name)
        assertEquals("https://x/apk", release.androidAsset?.url)
    }

    @Test
    fun `a unicode escapes raw non-ascii and surrogate pairs round-trip`() {
        val json = """[{"tag_name":"v1.9.18","body":"caf\u00e9 \u2014 \u65e5\u672c\u8a9e 🚀 \ud83d\ude00","assets":[]}]"""

        val release = parseReleases(json).single()
        assertEquals("café — 日本語 🚀 😀", release.body)
    }

    // ---- binary-only staging digest ----
    //
    // downloadAndStageBinary refuses the stage when the release publishes no
    // digest for the binary's URL, and the whole refusal hangs off a pure
    // lookup: the name out of the URL, keyed into the checksums body.

    @Test
    fun `a binary-only update resolves the digest published for its download url`() {
        val sums = listOf(
            "aaa  9router-go-linux-amd64",
            "bbb  *9router-go-android-arm64",
        ).joinToString("\n")

        assertEquals(
            "bbb",
            publishedDigestFor(
                sums,
                "https://github.com/9router-go/android/releases/download/v1.9.18/9router-go-android-arm64",
            ),
        )
    }

    @Test
    fun `a checksums body that lacks the binary name yields no digest, so the stage is refused`() {
        // The refusal this pins: a release whose SHA256SUMS.txt carries the
        // desktop binaries only. The lookup finds no entry for the URL's
        // name, so downloadAndStageBinary's elvis raises instead of staging
        // unverified bytes.
        val sums = listOf(
            "aaa  9router-go-linux-amd64",
            "bbb  *9router-go-darwin-arm64",
        ).joinToString("\n")

        assertNull(
            publishedDigestFor(
                sums,
                "https://github.com/9router-go/android/releases/download/v1.9.18/9router-go-android-arm64",
            ),
        )
    }

    @Test
    fun `a release that publishes no checksums yields no digest`() {
        assertNull(
            publishedDigestFor(
                null,
                "https://github.com/9router-go/android/releases/download/v1.9.18/9router-go-android-arm64",
            ),
        )
    }

    @Test
    fun `a name the checksums body does not key on, from a query string, is a refusal`() {
        // A URL carrying a query or a redirect path derives a name the sum
        // file never keys on, and the answer is a loud refusal - never a
        // stage of bytes nobody verified.
        val sums = "bbb  *9router-go-android-arm64\n"

        assertNull(
            publishedDigestFor(
                sums,
                "https://github.com/9router-go/android/releases/download/v1.9.18/9router-go-android-arm64?raw=1",
            ),
        )
    }

    @Test
    fun `a release read the peer keeps trickling fails within the call budget`() {
        // The failure this pins: the read timeout bounds one silent read, not
        // the read as a whole. A peer that answers the headers and then
        // dribbles the body one byte at a time resets it on every byte, so
        // without a whole-call deadline the check never returns and the
        // update-check button stays disabled (SettingsFragment's
        // checkForUpdate) for as long as the peer chooses.
        //
        // The check runs on a plain thread and is bounded by a latch rather
        // than withTimeout: a coroutine cancel cannot interrupt the blocking
        // read the call sits in, so the bound has to be on the thread.
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serving = java.util.concurrent.atomic.AtomicBoolean(true)
        val stall = Thread {
            server.use { listener ->
                val conn = listener.accept()
                try {
                    drainRequest(conn)
                    conn.getOutputStream().apply {
                        // A body that declares far more bytes than it sends, so
                        // the reader waits for a length the trickle never
                        // finishes.
                        write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: 10000\r\n\r\n" +
                                "[{\"tag_name\":\"v1.9.18\"").toByteArray(),
                        )
                        flush()
                    }
                    // One byte every two seconds — well inside the 30 s read
                    // timeout, so every single read succeeds and only a
                    // whole-call deadline can end this.
                    while (serving.get()) {
                        Thread.sleep(2_000)
                        try {
                            conn.getOutputStream().also { it.write('x'.code); it.flush() }
                        } catch (_: Exception) {
                            return@use
                        }
                    }
                } finally {
                    conn.close()
                }
            }
        }
        stall.isDaemon = true
        stall.start()
        val done = java.util.concurrent.CountDownLatch(1)
        var result: UpdateCheck? = null
        val check = Thread {
            result = runBlocking(Dispatchers.IO) {
                InAppUpdater(app, "http://127.0.0.1:$port/releases?per_page=20").check("1.0.0")
            }
            done.countDown()
        }
        check.isDaemon = true
        check.start()
        val budgetMs = InAppUpdater.CALL_TIMEOUT_SECONDS * 1_000 + 15_000
        try {
            assertTrue(
                "the check never returned within ${budgetMs}ms: the trickling read " +
                    "held the coroutine past the call budget",
                done.await(budgetMs, java.util.concurrent.TimeUnit.MILLISECONDS),
            )
            assertTrue(
                "a trickling peer must fail the check, not hold it: $result",
                result is UpdateCheck.Failed,
            )
        } finally {
            // Closing the harness side ends the read the check is blocked in,
            // so neither thread outlives the test with the socket still open.
            serving.set(false)
            stall.interrupt()
            stall.join(10_000)
            check.interrupt()
            done.await(5_000, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    @Test
    fun `an installable release one feed page back is still found`() {
        // The failure this pins: the feed was read once — twenty entries, no
        // page parameter — so a channel whose twenty newest releases all lack
        // an APK reported "no Android asset" forever while an installable
        // release sat one page back. fetchReleases has to follow the feed's
        // own Link rel=next, and check's sorted-by-compare ordering then picks
        // the newest installable release across every page read.
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        /** A release carrying only desktop assets — no APK, no gateway binary. */
        fun apkless(tag: String) =
            """{"tag_name":"$tag","assets":[{"name":"9router-go-linux-amd64","browser_download_url":"https://x/linux","size":10}]}"""

        // Feed order is newest first: twenty APK-less releases on page 1, the
        // installable one at the head of page 2.
        val page1 = (21 downTo 2).joinToString(",", prefix = "[", postfix = "]") { apkless("v1.0.$it") }
        val page2 =
            """[{"tag_name":"v1.0.1","assets":[{"name":"9router-go.apk","browser_download_url":"https://x/apk","size":67179034}]}]"""

        val serving = Thread {
            server.use { listener ->
                while (true) {
                    val conn = try {
                        listener.accept()
                    } catch (_: Exception) {
                        return@use
                    }
                    try {
                        conn.use { sock ->
                            val head = StringBuilder()
                            val inb = sock.getInputStream()
                            while (!head.contains("\r\n\r\n")) {
                                val c = inb.read()
                                if (c < 0) return@use
                                head.append(c.toChar())
                            }
                            val path = head.toString().substringAfter(' ').substringBefore(' ')
                            val (body, link) = when {
                                // "&page=2", not "page=2": the first request's
                                // per_page=20 contains the bare substring too.
                                path.contains("&page=2") -> page2 to null
                                path.contains("/releases") ->
                                    page1 to """<http://127.0.0.1:$port/releases?per_page=20&page=2>; rel="next""""
                                // The SHA256SUMS.txt probe: the release publishes none.
                                else -> "not found" to null
                            }
                            val bytes = body.toByteArray()
                            val linkHeader = link?.let { "Link: $it\r\n" } ?: ""
                            val status = if (body == "not found") "404 Not Found" else "200 OK"
                            sock.getOutputStream().write((
                                "HTTP/1.1 $status\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    linkHeader +
                                    "Content-Length: ${bytes.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                ).toByteArray() + bytes)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        serving.isDaemon = true
        serving.start()

        val updater = InAppUpdater(app, "http://127.0.0.1:$port/releases?per_page=20")
        updater.checksumsBaseUrl = "http://127.0.0.1:$port"
        val result = runBlocking(Dispatchers.IO) { updater.check("0.9.0") }
        server.close()

        val available = result as? UpdateCheck.Available
        assertTrue("the page-2 APK must be found, got: $result", available != null)
        assertEquals("v1.0.1", available?.version)
        assertEquals("https://x/apk", available?.downloadUrl)
    }

    @Test
    fun `an up-to-date check names the app version, not the staged binary tag`() {
        // The scenario the issue names: after a binary-only update the staged
        // gateway tag equals the feed's newest APK, so the check answers "up to
        // date". The APK itself is still 1.9.17 - the staged tag belongs to the
        // gateway binary, a different package - and `current` must report the
        // app's version, not name the gateway tag as it.
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        UpdateConfig(app).channel = UpdateConfig.CHANNEL_EXPERIMENTAL
        val versionFile = GatewayBinaryStage.versionFile(app)
        versionFile.parentFile!!.mkdirs()
        versionFile.writeText("1.9.18-exp.3")

        val feed =
            """[{"tag_name":"v1.9.18-exp.3","assets":[{"name":"9router-go.apk","browser_download_url":"https://x/apk","size":1}]}]"""
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serving = Thread {
            server.use { listener ->
                val conn = listener.accept()
                try {
                    drainRequest(conn)
                    conn.getOutputStream().apply {
                        val body = feed.toByteArray()
                        write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${body.size}\r\n\r\n").toByteArray(),
                        )
                        write(body)
                        flush()
                    }
                } finally {
                    conn.close()
                }
            }
        }
        serving.isDaemon = true
        serving.start()
        val result = runBlocking(Dispatchers.IO) {
            InAppUpdater(app, "http://127.0.0.1:$port/releases?per_page=20").check("1.9.17")
        }
        server.close()

        val upToDate = result as UpdateCheck.UpToDate
        assertEquals("1.9.17", upToDate.current)
        // The staged tag still travels, in its own field: it names the gateway
        // binary the next start runs, not this package.
        assertEquals("1.9.18-exp.3", upToDate.stagedBinary)
    }

    private fun drainRequest(sock: Socket) {
        val inb = sock.getInputStream()
        val buf = StringBuilder()
        while (!buf.contains("\r\n\r\n")) {
            val c = inb.read()
            if (c < 0) break
            buf.append(c.toChar())
        }
    }

    @Test
    fun `a malformed feed fails the parse instead of salvaging a list`() {
        // The contract change this swap makes: a truncated or hand-edited feed
        // used to yield whatever the slicing could salvage, which could name a
        // release the feed never published. It now throws, which the caller
        // maps to UpdateCheck.Failed.
        assertThrows(JSONException::class.java) { parseReleases("[{\"tag_name\": \"v1.9.18\"") }
        assertThrows(JSONException::class.java) { parseReleases("not json at all") }
    }

    // ---- dismissed releases ----
    //
    // UpdateConfig stores the last tag the operator dismissed, and check() is
    // the reader that has to honour it: a tag the operator declined is not
    // handed back as Available on the next check.

    @Test
    fun `the dismissed version round-trips through prefs`() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        UpdateConfig(app).dismissedVersion = "v1.9.18"
        assertEquals("v1.9.18", UpdateConfig(app).dismissedVersion)
    }

    @Test
    fun `a release the operator dismissed is not offered again`() {
        // The scenario the issue names: the feed's newest release is the one
        // the operator dismissed. The check must fall through to the next
        // release the channel still offers.
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        UpdateConfig(app).dismissedVersion = "v1.9.18"
        val feed = """
            [
              {"tag_name":"v1.9.18","body":"newest","assets":[{"name":"9router-go.apk","browser_download_url":"https://x/new","size":123}]},
              {"tag_name":"v1.9.17","body":"older","assets":[{"name":"9router-go.apk","browser_download_url":"https://x/old","size":100}]}
            ]
        """.trimIndent()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serving = Thread {
            server.use { listener ->
                while (true) {
                    val conn = try { listener.accept() } catch (_: Exception) { return@use }
                    try {
                        // The digest file is answered 404 — the release simply
                        // publishes no checksum, which check() reports as an
                        // offer without a digest, never an error.
                        val requestLine = readRequestLine(conn)
                        val body = if (requestLine.contains("SHA256SUMS.txt")) "" else feed
                        val status = if (body.isEmpty()) "404 Not Found" else "200 OK"
                        conn.getOutputStream().apply {
                            write(
                                ("HTTP/1.1 $status\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    "Content-Length: ${body.toByteArray().size}\r\n\r\n" +
                                    body).toByteArray(),
                            )
                            flush()
                        }
                    } catch (_: Exception) {
                    } finally {
                        conn.close()
                    }
                }
            }
        }
        serving.isDaemon = true
        serving.start()
        try {
            val updater = InAppUpdater(app, "http://127.0.0.1:$port/releases?per_page=20")
            updater.checksumsBaseUrl = "http://127.0.0.1:$port"
            val result = runBlocking { updater.check("1.0.0") }
            assertEquals(
                "the dismissed release must be skipped for the next one on the channel: $result",
                "v1.9.17",
                (result as? UpdateCheck.Available)?.version,
            )
        } finally {
            server.close()
            serving.join(5_000)
        }
    }

    /** The first line of the request [sock] carries, headers drained. */
    private fun readRequestLine(sock: Socket): String {
        val inb = sock.getInputStream()
        val buf = StringBuilder()
        while (!buf.contains("\r\n\r\n")) {
            val c = inb.read()
            if (c < 0) break
            buf.append(c.toChar())
        }
        return buf.toString().lineSequence().firstOrNull()?.trim() ?: ""
    }
}
