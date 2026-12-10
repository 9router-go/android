package go.ninerouter

import android.widget.LinearLayout
import go.ninerouter.app.R
import go.ninerouter.app.TelemetrySection
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The telemetry card's numbers, pinned against the locale leak they carried.
 *
 * Every other number this app draws goes through `String.format(Locale.US, …)`
 * — `compactTokens`, `usdText`, `humanBytes` — because a phone whose locale
 * writes `42,5` for `42.5` (de, fr, id, most of the world) rendered the
 * telemetry rows with a comma while every other card on the same screen used a
 * dot. The two telemetry formats called the no-locale overload, which reads
 * `Locale.getDefault()`: a German or French operator saw `RSS · 5,0 MB` and
 * `CPU · 42,5%` next to a usage card reading `4.2K tok`.
 *
 * The test runs under a comma-decimal locale on purpose: the fixed code must
 * still spell the dot, which is the whole claim.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryLocaleTest {

    @Before
    fun commaLocale() {
        Locale.setDefault(Locale.GERMANY)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(Locale.US)
    }

    @Test
    fun `telemetry numbers keep the dot in a comma-decimal locale`() {
        val context = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val section = TelemetrySection(context) {}
        val list = LinearLayout(context)

        section.render(
            TelemetrySection.Telemetry(
                rssBytes = 5L * 1024 * 1024,
                cpuPercent = 42.5,
                pid = 1234,
                uptimeMs = 60_000L,
            ),
            list,
            R.string.telemetry_rss,
            R.string.telemetry_cpu,
            R.string.telemetry_pid,
        )

        assertEquals(3, list.childCount)
        val texts = (0 until list.childCount).map { (list.getChildAt(it) as android.widget.TextView).text.toString() }
        assertTrue(
            "RSS row must read US-format under any locale, got: ${texts[0]}",
            texts[0].contains("5.0 MB"),
        )
        assertTrue(
            "CPU row must read US-format under any locale, got: ${texts[1]}",
            texts[1].contains("42.5%"),
        )
    }
}