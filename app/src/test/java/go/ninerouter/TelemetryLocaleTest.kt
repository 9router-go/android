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

    /** The default this class found, restored on teardown. */
    private var previousDefault: Locale = Locale.getDefault()

    @Before
    fun commaLocale() {
        // Every test class in this module shares one JVM, so the default in
        // force when this class runs is a side effect of which classes ran
        // before it - not US. Capture it, or teardown would hand the next
        // class a locale this one chose.
        previousDefault = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(previousDefault)
    }

    /**
     * The teardown restores the default this class found, not a hardcoded US.
     *
     * Every test class in the module shares one JVM, so "restore US" is right
     * only when the JVM started in US: a run with `-Duser.language=id`, or
     * any class that ran before this one and left its own default, would have
     * that default silently overwritten here. The captured value is the only
     * correct one to put back.
     */
    @Test
    fun `the locale teardown restores the captured default`() {
        // A default this class did not choose, standing in for whatever the
        // shared JVM carries when this class runs.
        Locale.setDefault(Locale.JAPAN)
        val before = Locale.getDefault()

        commaLocale()
        assertEquals(Locale.GERMANY, Locale.getDefault())

        restoreLocale()
        assertEquals(before, Locale.getDefault())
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

    /**
     * A gateway whose RSS is over a gigabyte reads in gigabytes.
     *
     * The telemetry card carried its own byte formatter, which divided by
     * 1024*1024 once and always suffixed MB - so a 2 GB gateway printed
     * `2048 MB` in the diagnostics row while Home's own `humanBytes` (the
     * helper the Settings database row uses) prints `2.0 GB`. The row now
     * goes through that shared helper.
     */
    @Test
    fun `rss over a gigabyte reads in gigabytes`() {
        val context = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val section = TelemetrySection(context) {}
        val list = LinearLayout(context)

        section.render(
            TelemetrySection.Telemetry(
                rssBytes = 2_147_483_648L,
                cpuPercent = 42.5,
                pid = 1234,
                uptimeMs = 60_000L,
            ),
            list,
            R.string.telemetry_rss,
            R.string.telemetry_cpu,
            R.string.telemetry_pid,
        )

        val texts = (0 until list.childCount).map { (list.getChildAt(it) as android.widget.TextView).text.toString() }
        assertTrue(
            "RSS row must read in gigabytes, got: ${texts[0]}",
            texts[0].endsWith("GB"),
        )
    }

    /**
     * The rows are found by their label tag, not by a text-prefix scan.
     *
     * The poller matched `text.startsWith(label)`, so a caller's static row
     * whose text merely begins with a telemetry label ("PID file: …") was
     * silently overwritten by the PID row's own value on the first render.
     * Rows now carry their label's resource id as a tag and the walk compares
     * that int instead.
     */
    @Test
    fun `the rows are found by their label tag`() {
        val context = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val section = TelemetrySection(context) {}
        val list = LinearLayout(context)

        // A caller's static row whose text begins with another row's label.
        val decoy = android.widget.TextView(context)
        decoy.text = context.getString(R.string.telemetry_pid) + " file: /data/gateway.pid"
        list.addView(decoy)

        section.render(
            TelemetrySection.Telemetry(5L * 1024 * 1024, 42.5, 1234, 60_000L),
            list,
            R.string.telemetry_rss,
            R.string.telemetry_cpu,
            R.string.telemetry_pid,
        )

        assertEquals(
            "a row that only begins with the PID label keeps its own value",
            "PID file: /data/gateway.pid",
            (list.getChildAt(0) as android.widget.TextView).text.toString(),
        )

        // The 1 Hz poll: both rows still carry their own values.
        section.render(
            TelemetrySection.Telemetry(5L * 1024 * 1024, 42.5, 1235, 120_000L),
            list,
            R.string.telemetry_rss,
            R.string.telemetry_cpu,
            R.string.telemetry_pid,
        )

        assertEquals(4, list.childCount)
        assertEquals(
            "the static row survives the poll",
            "PID file: /data/gateway.pid",
            (list.getChildAt(0) as android.widget.TextView).text.toString(),
        )
        val pidRow = (list.getChildAt(3) as android.widget.TextView).text.toString()
        assertTrue("the PID row paints its own value, got: $pidRow", pidRow.endsWith("1235"))
    }
}