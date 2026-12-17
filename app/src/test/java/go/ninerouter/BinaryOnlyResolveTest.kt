package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a channel whose releases carry no APK has to offer this install — the
 * branch [InAppUpdater.check] reaches only when the newest release on the
 * channel is apkless.
 *
 * The two answers are opposite instructions, which is why they are pinned
 * separately: `UpToDate` tells an operator to do nothing, `NoApkOnThisChannel`
 * tells them the release pipeline shipped nothing their device can install.
 * Reporting the second when the truth is the first makes a working install look
 * broken, on the one channel where an operator looks for exactly that message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BinaryOnlyResolveTest {

    private fun release(tag: String, vararg assets: String) = Release(
        tagName = tag,
        body = null,
        androidAsset = null,
        assets = assets.map { Release.Asset(name = it, url = "https://example.test/$tag/$it", size = 1024) },
    )

    private val arm64 = release("1.9.16", "9router-go-android-arm64")
    private val amd64Only = release("1.9.16", "9router-go-android-amd64")

    /**
     * The defect: an apkless release whose tag equals the running version used
     * to fall through to `NoApkOnThisChannel`, describing a release-pipeline
     * gap on an install that is running exactly what the channel published.
     */
    @Test
    fun `an apkless release that is not newer than running is up to date`() {
        assertEquals(
            UpdateCheck.UpToDate("1.9.16"),
            InAppUpdater.resolveBinaryOnly(
                channel = UpdateConfig.CHANNEL_STABLE,
                binaryOnly = arm64,
                newestOnChannel = "1.9.16",
                current = "1.9.16",
                staged = null,
                arch = "arm64",
            ),
        )
    }

    /** A tag that sorts before the running one is not an update either. */
    @Test
    fun `an older apkless release is up to date`() {
        assertEquals(
            UpdateCheck.UpToDate("1.9.17"),
            InAppUpdater.resolveBinaryOnly(
                channel = UpdateConfig.CHANNEL_STABLE,
                binaryOnly = arm64,
                newestOnChannel = "1.9.16",
                current = "1.9.17",
                staged = null,
                arch = "arm64",
            ),
        )
    }

    /** A newer release with a binary for this arch is the one real answer. */
    @Test
    fun `a newer release with a binary for this arch offers the binary`() {
        val result = InAppUpdater.resolveBinaryOnly(
            channel = UpdateConfig.CHANNEL_STABLE,
            binaryOnly = arm64,
            newestOnChannel = "1.9.16",
            current = "1.9.15",
            staged = null,
            arch = "arm64",
        )
        assertEquals(
            UpdateCheck.BinaryOnly(
                version = "1.9.16",
                downloadUrl = "https://example.test/1.9.16/9router-go-android-arm64",
                sizeBytes = 1024,
            ),
            result,
        )
    }

    /**
     * A newer release whose only binary is for the other ABI is a pipeline gap,
     * not an up-to-date install: this device has nothing to install, and
     * `gatewayOnly` names the release that carried one.
     */
    @Test
    fun `a newer release with no binary for this arch is a channel gap`() {
        val result = InAppUpdater.resolveBinaryOnly(
            channel = UpdateConfig.CHANNEL_STABLE,
            binaryOnly = amd64Only,
            newestOnChannel = "1.9.16",
            current = "1.9.15",
            staged = null,
            arch = "arm64",
        )
        assertTrue(result is UpdateCheck.NoApkOnThisChannel)
        result as UpdateCheck.NoApkOnThisChannel
        assertEquals("1.9.16", result.newestOnChannel)
        assertEquals("1.9.16", result.gatewayOnly)
    }

    /** A channel with no apkless binary at all reports the gap, with no tag. */
    @Test
    fun `a channel with no apkless binary reports the gap with no tag`() {
        val result = InAppUpdater.resolveBinaryOnly(
            channel = UpdateConfig.CHANNEL_STABLE,
            binaryOnly = null,
            newestOnChannel = "1.9.15",
            current = "1.9.16",
            staged = null,
            arch = "arm64",
        )
        assertTrue(result is UpdateCheck.NoApkOnThisChannel)
        result as UpdateCheck.NoApkOnThisChannel
        assertEquals("1.9.15", result.newestOnChannel)
        assertEquals(null, result.gatewayOnly)
    }
}