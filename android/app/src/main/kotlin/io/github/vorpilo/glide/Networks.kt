package io.github.vorpilo.glide

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/**
 * Knows which network leads to the PC. A Wi-Fi without internet is not the phone's main network, so
 * without this the connection would try mobile data.
 */
class Networks(context: Context) {
    private val links = ConcurrentHashMap<Network, LinkProperties>()

    init {
        // A plain request leaves VPNs out. They never lead to a PC next to the phone.
        context.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
            NetworkRequest.Builder().build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    links[network] = properties
                }

                override fun onLost(network: Network) {
                    links -= network
                }
            },
        )
    }

    /** When this phone is the hotspot itself, no network matches and Android finds the way. */
    fun toward(host: String): SocketFactory {
        val address = InetAddress.getByName(host)
        val network = links.entries.firstOrNull { (_, link) ->
            link.routes.any { !it.isDefaultRoute && !it.hasGateway() && it.matches(address) }
        }
        return network?.key?.socketFactory ?: SocketFactory.getDefault()
    }
}
