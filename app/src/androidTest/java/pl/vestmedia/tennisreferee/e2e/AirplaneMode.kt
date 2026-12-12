package pl.vestmedia.tennisreferee.e2e

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry

/** How long to wait for a route after airplane mode is turned off. */
const val NETWORK_BACK_TIMEOUT_MS = 60_000L

fun setAirplaneMode(enabled: Boolean) {
    val command = if (enabled) {
        "cmd connectivity airplane-mode enable"
    } else {
        "cmd connectivity airplane-mode disable"
    }
    val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
        stream.readBytes()
    }
}

/**
 * `cmd connectivity airplane-mode disable` returns before the emulator has a route.
 * The next backend call then dies with ENETUNREACH and aborts the instrumentation run.
 * Wait, at most [timeoutMs], until the device has a validated network or the backend
 * answers. A validated bit on its own is not enough: the host can still be unreachable
 * for a moment after it flips, so this returns only once a request gets an HTTP answer.
 */
fun awaitBackendAfterAirplane(
    backend: E2EBackendClient,
    timeoutMs: Long = NETWORK_BACK_TIMEOUT_MS,
) {
    waitUntil("validated network or a live backend after airplane mode", timeoutMs) {
        val validated = hasValidatedNetwork()
        val reachable = backend.isReachable()
        reachable && (validated || reachable)
    }
}

private fun hasValidatedNetwork(): Boolean {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return false
    val network = connectivity.activeNetwork ?: return false
    val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
