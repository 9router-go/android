package go.ninerouter.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The channel rule, the one thing standing between a stable operator and an
 * experimental build.
 *
 * [UpdateConfig]'s companion `accepts(channel, candidate)` was split out of the
 * instance method precisely so it could be tested without a Context - the KDoc
 * says so - and no test existed. The vectors are the rule's contract: a stable
 * channel takes only versions without the `-exp` marker (either case, because
 * the Go side has written it both ways), an experimental channel takes
 * everything, and an unknown channel falls back to the conservative answer
 * rather than silently offering experimental builds to someone who asked for
 * stable.
 */
class UpdateConfigTest {

    @Test
    fun `the stable channel refuses an experimental version either case`() {
        assertFalse(
            UpdateConfig.accepts(UpdateConfig.CHANNEL_STABLE, "1.9.15-exp.16"),
        )
        assertFalse(
            UpdateConfig.accepts(UpdateConfig.CHANNEL_STABLE, "1.9.15-EXP.16"),
        )
    }

    @Test
    fun `the stable channel takes a stable version`() {
        assertTrue(
            UpdateConfig.accepts(UpdateConfig.CHANNEL_STABLE, "1.9.14"),
        )
    }

    @Test
    fun `the experimental channel takes either version`() {
        assertTrue(
            UpdateConfig.accepts(UpdateConfig.CHANNEL_EXPERIMENTAL, "1.9.15-exp.16"),
        )
        assertTrue(
            UpdateConfig.accepts(UpdateConfig.CHANNEL_EXPERIMENTAL, "1.9.14"),
        )
    }

    /** A typo in the stored channel must answer the conservative way. */
    @Test
    fun `an unknown channel refuses an experimental version`() {
        assertFalse(
            UpdateConfig.accepts("typo", "1.9.15-exp.16"),
        )
    }

    /**
     * The stored auto_check toggle must not exist: nothing ever read it, so a
     * switch the operator could set changed no behaviour anywhere. The fix is
     * removal, and this pins the removal - the surface offers no way to store
     * the flag, so it cannot silently grow a second dead key later.
     */
    @Test
    fun `the stored autoCheck toggle is gone from the config surface`() {
        val methodNames = UpdateConfig::class.java.methods.map { it.name }
        assertFalse("autoCheck is still storable but no code reads it", methodNames.contains("setAutoCheck"))
        assertFalse(methodNames.contains("getAutoCheck"))
    }
}