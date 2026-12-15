package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a restored screen ordinal names, and what happens when it names nothing.
 *
 * The host saves `currentScreen.ordinal` and reads it back in `onCreate`. A
 * bundle is not always this build's: a downgrade carries ordinals for entries
 * that no longer exist, and state surviving a process death across an app
 * update does the same. Indexing `entries` with one of those throws
 * `ArrayIndexOutOfBoundsException` inside `onCreate`, where there is no
 * fragment and no screen to catch it — the app dies on every such restore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppScreenRestoreTest {

    @Test
    fun `an ordinal this build has restores its screen`() {
        assertEquals(
            AppHostActivity.AppScreen.LOGS,
            AppHostActivity.screenFromSavedOrdinal(AppHostActivity.AppScreen.LOGS.ordinal),
        )
        assertEquals(
            AppHostActivity.AppScreen.HOME,
            AppHostActivity.screenFromSavedOrdinal(AppHostActivity.AppScreen.HOME.ordinal),
        )
    }

    @Test
    fun `an ordinal out of range restores Home instead of crashing`() {
        // An ordinal past the last entry: the shape a downgrade leaves behind.
        assertEquals(
            AppHostActivity.AppScreen.HOME,
            AppHostActivity.screenFromSavedOrdinal(99),
        )
        // And one that is not an ordinal at all.
        assertEquals(
            AppHostActivity.AppScreen.HOME,
            AppHostActivity.screenFromSavedOrdinal(-1),
        )
    }
}