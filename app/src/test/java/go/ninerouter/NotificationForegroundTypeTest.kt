package go.ninerouter.app

import android.content.ComponentName
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The foreground service type, pinned against the manifest.
 *
 * `GatewayService` starts in the foreground with
 * [GatewayNotification.foregroundType] as its type argument, and the manifest
 * declares `android:foregroundServiceType` for the same service. The two
 * names one contract and must agree: from Android 10 a mismatch between the
 * type started with and the type declared is what crashes the service at
 * `startForeground` time — a manifest edit that drops `dataSync` takes the
 * gateway down on every Android 10+ device while the app's unit tests stay
 * green.
 *
 * No production change belongs here: the assertion reads the manifest the
 * framework itself parsed rather than a hand-copied string, so a manifest
 * edit fails this suite by itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationForegroundTypeTest {

    @Test
    fun `the manifest's service type matches the notification's start argument`() {
        val context = RuntimeEnvironment.getApplication()
        val serviceInfo = context.packageManager.getServiceInfo(
            ComponentName(context, GatewayService::class.java),
            0,
        )

        assertEquals(
            "the manifest's foregroundServiceType for GatewayService does not " +
                "match the type its startForeground call passes",
            GatewayNotification.foregroundType(),
            serviceInfo.foregroundServiceType,
        )
    }
}