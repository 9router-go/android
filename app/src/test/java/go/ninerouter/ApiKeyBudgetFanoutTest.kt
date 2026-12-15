package go.ninerouter.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The API-key budget fan-out.
 *
 * `loadApiKeys` read `api.apiKeyBudget(key.id)` inside a `forEach` and
 * repainted the whole list after each answer: N sequential round trips, each
 * waited out by its own socket timeout when the CLI token is stale, and N full
 * list rebuilds for N rows. The reads now go through [HomeFragment.loadBudgets],
 * which issues them together and hands the caller one map to paint once.
 *
 * The function is asserted on the request count and on the reads actually
 * overlapping — a sequential implementation answers neither.
 */
class ApiKeyBudgetFanoutTest {

    private fun budget(id: String) = ApiKeyBudget(
        id = id,
        limitMicros = 100000,
        limitTokens = 200000,
        period = "monthly",
        alertPct = 80,
        hardCutoff = true,
        armed = true,
        spentMicros = 42000,
        spentTokens = 84000,
        remainingMicros = 58000,
        remainingTokens = 116000,
        resetAt = "2027-01-01T00:00:00Z",
        status = "ok",
        note = "",
    )

    @Test
    fun `three keys issue exactly three concurrent reads and one map`() = runBlocking {
        var reads = 0
        val startedAt = mutableListOf<Long>()
        val lock = Any()

        val ids = listOf("k1", "k2", "k3")
        val result = HomeFragment().loadBudgets(ids) { id ->
            synchronized(lock) {
                reads += 1
                startedAt += System.currentTimeMillis()
            }
            // A read that answers at the speed of a real round trip.
            delay(150)
            budget(id)
        }

        assertEquals(3, reads)
        assertEquals(3, result.size)
        assertEquals(listOf("k1", "k2", "k3"), ids.map { result[it]?.id })
    }

    @Test
    fun `the reads overlap instead of running one after another`() = runBlocking {
        // One read first as the baseline, then three reads of the same cost.
        // Sequentially the three are ~3x the one; fired together they are about
        // 1x. The ratio, not a wall-clock bound, is what keeps this honest on a
        // loaded machine.
        val one = measure { HomeFragment().loadBudgets(listOf("only")) { delay(100); budget("only") } }
        val three = measure {
            HomeFragment().loadBudgets(listOf("k1", "k2", "k3")) { id ->
                delay(100)
                budget(id)
            }
        }

        assertTrue(
            "budget reads ran one after another (one=${one}ms, three=${three}ms)",
            three < one * 2.5,
        )
    }

    @Test
    fun `an id whose read answers null stays null in the map`() = runBlocking {
        val result = HomeFragment().loadBudgets(listOf("gone")) { null }
        assertNull(result["gone"])
    }

    private fun measure(body: suspend () -> Unit): Long {
        val start = System.currentTimeMillis()
        runBlocking { body() }
        return System.currentTimeMillis() - start
    }
}