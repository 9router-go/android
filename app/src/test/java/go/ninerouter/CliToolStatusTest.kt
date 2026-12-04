package go.ninerouter.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the parsing of `GET /api/cli-tools/all-statuses`.
 *
 * The fixture below is the shape the gateway's handler actually writes
 * (`internal/handlers/media/clitools.go`, `cliStatus`): a flat map of tool id
 * to `{installed, version, has9Router}`, with JSON null for a tool whose probe
 * failed. Two mistakes are silent ones — reading `installed` off a null tool
 * crashes rather than parses, and the Go map's random key order means an
 * unsorted list reshuffles the card on every read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CliToolStatusTest {

    /** The gateway's own answer for a host with claude, codex and a dead probe. */
    private val fixture = JSONObject(
        """
        {
          "codex": {"installed": true, "version": "0.1.0", "has9Router": true},
          "claude": {"installed": true, "version": null, "has9Router": false},
          "opencode": {"installed": false},
          "jcode": null
        }
        """,
    )

    @Test
    fun `every probed tool parses with its flag`() {
        val tools = CliToolStatus.listFrom(fixture)

        // Go writes map keys in random order; the rows are sorted by id.
        assertEquals(listOf("claude", "codex", "jcode", "opencode"), tools.map { it.id })
        val claude = tools.first { it.id == "claude" }
        assertTrue(claude.installed!!)
        assertEquals("", claude.version)
        assertFalse(claude.has9Router)
    }

    @Test
    fun `an installed tool with a version keeps both`() {
        val codex = CliToolStatus.listFrom(fixture).first { it.id == "codex" }

        assertTrue(codex.installed!!)
        assertEquals("0.1.0", codex.version)
        assertTrue(codex.has9Router)
    }

    @Test
    fun `a tool the gateway reported as absent reads not installed`() {
        val opencode = CliToolStatus.listFrom(fixture).first { it.id == "opencode" }

        assertFalse(opencode.installed!!)
    }

    @Test
    fun `a null tool entry means the probe failed, not the tool missing`() {
        val jcode = CliToolStatus.listFrom(fixture).first { it.id == "jcode" }

        // No `installed` key was written at all: the row must paint grey
        // rather than claim the binary is absent.
        assertNull(jcode.installed)
    }

    @Test
    fun `an empty answer is an empty list, never a crash`() {
        assertEquals(emptyList<CliToolStatus>(), CliToolStatus.listFrom(JSONObject("{}")))
    }
}