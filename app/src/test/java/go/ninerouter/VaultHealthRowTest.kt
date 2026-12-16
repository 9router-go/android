package go.ninerouter.app

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import go.ninerouter.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The credential-health row of the configuration card.
 *
 * The two vault rows answer two different questions, and the second one has
 * one rule that is easy to drop: "All sealed" is a claim that the gateway
 * *sealed* every credential slot, which is only true when the vault is armed
 * ([VaultStatus.allSealed] is `enabled && plaintextCount == 0`). The row read
 * only `plaintextCount == 0`, so a gateway with the vault disabled and no
 * credential slot yet — a fresh install, or one that has never held a
 * connection — rendered "All sealed" directly under "Unlocked (plaintext)":
 * one card claiming the credentials are sealed and plaintext at once, over a
 * gateway that has no vault to seal anything with.
 *
 * The row is painted through [HomeFragment.renderVaultRowsForTest], the seam
 * the other card tests use: the fragment owns the row construction, and the
 * counts are a direct input here rather than something a test waits for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VaultHealthRowTest {

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * Attaches [HomeFragment] to a host activity the way the app does, so its
     * view exists and [HomeFragment.renderVaultRowsForTest] paints the real
     * rows rather than a stand-in.
     */
    private fun <T> withHome(body: (View, HomeFragment) -> T): T {
        // The fragment's load stack runs through ApiClient, whose base URL
        // comes from GatewayConfig. Unpinned it is 127.0.0.1:20130 - the
        // developer's own gateway - so the suite would paint production keys
        // and usage into a test, or take the connection-refused path in CI.
        // Pin it, and prove the pin landed, before the attach.
        val deadPort = pinGatewayToDeadLoopbackPort()
        assertEquals(
            "GatewayConfig must hold the dead port before the fragment attaches",
            deadPort,
            pinnedGatewayPort(),
        )
        val controller: ActivityController<androidx.fragment.app.FragmentActivity> =
            Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val fragment = HomeFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "home")
            .commitNowAllowingStateLoss()
        val root = fragment.requireView()
        val result = body(root, fragment)
        controller.pause().stop().destroy()
        return result
    }

    /** The value the row carrying [label] shows. */
    private fun valueOfRow(list: LinearLayout, label: String): String {
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as? LinearLayout ?: continue
            val head = row.getChildAt(0) as? TextView ?: continue
            if (head.text?.toString() == label) {
                return (row.getChildAt(1) as? TextView)?.text?.toString().orEmpty()
            }
        }
        return "\u0000no row"
    }

    private val healthLabel: String
        get() = themedContext().getString(R.string.active_config_vault_health)

    private val allSealed: String
        get() = themedContext().getString(R.string.active_config_vault_all_sealed)

    @Test
    fun `an unarmed vault with no slot yet does not claim everything is sealed`() {
        withHome { _, fragment ->
            val list = LinearLayout(themedContext())
            fragment.renderVaultRowsForTest(
                list,
                VaultStatus(enabled = false, sealedCount = 0, plaintextCount = 0),
            )

            assertNotEquals(
                "an unarmed vault has sealed nothing; the row must not say so",
                allSealed,
                valueOfRow(list, healthLabel),
            )
        }
    }

    @Test
    fun `an armed vault with no plaintext slot left does claim everything is sealed`() {
        withHome { _, fragment ->
            val list = LinearLayout(themedContext())
            fragment.renderVaultRowsForTest(
                list,
                VaultStatus(enabled = true, sealedCount = 12, plaintextCount = 0),
            )

            assertEquals(
                "the vault is armed and holds no plaintext slot, which is the one " +
                    "state the sealed sentence exists for",
                allSealed,
                valueOfRow(list, healthLabel),
            )
        }
    }

    @Test
    fun `a vault with plaintext slots left names how many`() {
        withHome { _, fragment ->
            val list = LinearLayout(themedContext())
            fragment.renderVaultRowsForTest(
                list,
                VaultStatus(enabled = false, sealedCount = 0, plaintextCount = 40),
            )

            assertEquals(
                "40 of 40 credentials awaiting sealing",
                valueOfRow(list, healthLabel),
            )
        }
    }

    @Test
    fun `one credential awaiting sealing reads singular`() {
        withHome { _, fragment ->
            val list = LinearLayout(themedContext())
            fragment.renderVaultRowsForTest(
                list,
                VaultStatus(enabled = true, sealedCount = 1, plaintextCount = 1),
            )

            val health = valueOfRow(list, healthLabel)
            assertFalse(
                "the singular row must not read '1 awaiting' with no noun to carry it",
                health.contains("1 awaiting"),
            )
            assertEquals(
                "one credential awaiting sealing counts in the singular noun, keyed " +
                    "on the plaintext count the rotate still owes",
                "1 of 2 credential awaiting sealing",
                health,
            )
        }
    }
}