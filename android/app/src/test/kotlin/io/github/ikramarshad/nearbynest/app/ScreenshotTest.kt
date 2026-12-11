package io.github.ikramarshad.nearbynest.app

import com.github.takahirom.roborazzi.captureRoboImage
import io.github.ikramarshad.nearbynest.app.ui.HomeActions
import io.github.ikramarshad.nearbynest.app.ui.HomeScreen
import io.github.ikramarshad.nearbynest.app.ui.NestTheme
import io.github.ikramarshad.nearbynest.core.discovery.NearbyDevice
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Renders the home screen with sample data for the README (docs/screenshots/android.png). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h852dp-xxhdpi")
class ScreenshotTest {
    private val now = 1_797_014_400_000L // fixed time so the image doesn't change between runs

    private fun seen(id: String, name: String, type: String) = NearbyDevice(id, name, type, "192.168.1.20", 47800, "", 1, now)
    private fun trusted(id: String, name: String, type: String) = TrustedDevice(id, name, type, "00", pairedAt = now)

    private val devices = listOf(
        DeviceUi("pc1", seen("pc1", "Living room PC", "pc"), trusted("pc1", "Living room PC", "pc")),
        DeviceUi("ph1", seen("ph1", "Pixel 8", "phone"), trusted("ph1", "Pixel 8", "phone")),
        DeviceUi("pc2", seen("pc2", "Office laptop", "pc"), null),
    )

    private fun files(prefix: String, n: Int, size: Long, done: Int) =
        (0 until n).map { FileUi(it, "$prefix/IMG_${2040 + it}.jpg", size, done = it < done) }

    private val transfers = listOf(
        TransferUi("t1", true, "pc1", "Living room PC", files("Holiday photos", 48, 6_300_000, 31),
            now, TransferState.Transferring, doneBytes = 196_000_000, speed = 38_500_000.0),
        TransferUi("t2", false, "pc1", "Living room PC", listOf(FileUi(0, "Project plan.pdf", 2_400_000, true)),
            now - 3_600_000, TransferState.Complete, doneBytes = 2_400_000),
        TransferUi("t3", true, "ph1", "Pixel 8", listOf(FileUi(0, "Concert.mp4", 1_900_000_000, true)),
            now - 26 * 3_600_000, TransferState.Complete, doneBytes = 1_900_000_000),
    )

    private val actions = object : HomeActions {
        override fun pair(d: DeviceUi) {}
        override fun sendFiles(d: DeviceUi) {}
        override fun sendFolder(d: DeviceUi) {}
        override fun sendText(d: DeviceUi) {}
        override fun sendClipboard(d: DeviceUi) {}
        override fun sendPending(d: DeviceUi) {}
        override fun cancelPending() {}
        override fun unpair(d: DeviceUi) {}
        override fun cancel(t: TransferUi) {}
        override fun resume(t: TransferUi) {}
        override fun open(t: TransferUi) {}
        override fun clearHistory() {}
        override fun rescan() {}
        override fun settings() {}
        override fun setReceiving(on: Boolean) {}
        override fun dismissNotice() {}
    }

    @Test
    fun home() {
        captureRoboImage("build/screenshots/android.png") {
            NestTheme {
                HomeScreen("Galaxy S24", true, null, null, devices, emptySet(), transfers, null, actions)
            }
        }
    }
}
