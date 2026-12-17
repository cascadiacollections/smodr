package com.kevintcoughlin.smodr.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Calls [onRegained] when the phone gets a working connection back, while its lifecycle is
 * started: the edge from no validated default network to one. Registering on start reports
 * the current network, so coming back to the app online counts as a regain too.
 *
 * Without it, "You're offline" stayed on screen with Wi-Fi back until the Retry button was
 * tapped (bauhaus-android#210 found the same on its error screen).
 */
class ConnectivityRegain(
    context: Context,
    private val onRegained: () -> Unit,
) : DefaultLifecycleObserver {

    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val edge = RegainEdge()
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val usable = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (edge.onNetwork(network.toString(), usable)) onRegained()
        }

        override fun onLost(network: Network) {
            edge.onLost(network.toString())
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (registered) return
        edge.reset()
        // On the main thread, like the rest of the screen's state.
        registered = runCatching {
            connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        }.isSuccess
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!registered) return
        registered = false
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Not registered after all.
        }
    }
}

/**
 * The regain rule, apart from Android: a usable network that is new, or that was not usable
 * before, is a regain; capability updates on a network already counted are not.
 */
class RegainEdge {
    private var usableNetwork: String? = null

    /** Records [network]'s state; true when this is a regain. */
    fun onNetwork(network: String, usable: Boolean): Boolean {
        if (!usable) {
            if (network == usableNetwork) usableNetwork = null
            return false
        }
        if (network == usableNetwork) return false
        usableNetwork = network
        return true
    }

    fun onLost(network: String) {
        if (network == usableNetwork) usableNetwork = null
    }

    /** Forgets the last network, so the next usable one counts (after the screen comes back). */
    fun reset() {
        usableNetwork = null
    }
}
