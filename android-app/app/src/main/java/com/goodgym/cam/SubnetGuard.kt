package com.goodgym.cam

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 同网段强制：手机侧是最终裁决。
 * 取当前 WiFi 的 IPv4 + 前缀长度，与入站连接的远端地址比较网络前缀。
 */
object SubnetGuard {

    fun wifiIpv4(context: Context): Pair<Inet4Address, Int>? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = manager.activeNetwork ?: return null
        val link: LinkProperties = manager.getLinkProperties(network) ?: return null
        for (linkAddress in link.linkAddresses) {
            val address = linkAddress.address
            if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
                return address to linkAddress.prefixLength
            }
        }
        return null
    }

    fun isSameSubnet(context: Context, remote: InetAddress): Pair<Boolean, String> {
        if (remote.isLoopbackAddress) return true to "loopback"
        val peer = remote as? Inet4Address ?: return false to "not ipv4"
        val own = wifiIpv4(context) ?: return true to "no wifi address, allow"
        val (local, prefix) = own
        val same = masked(local.address, prefix).contentEquals(masked(peer.address, prefix))
        val detail = "local=${local.hostAddress}/$prefix remote=${peer.hostAddress}"
        return same to detail
    }

    private fun masked(address: ByteArray, prefix: Int): ByteArray {
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val bits = when {
                prefix >= (i + 1) * 8 -> 8
                prefix <= i * 8 -> 0
                else -> prefix - i * 8
            }
            val mask = if (bits == 0) 0 else (0xFF shl (8 - bits)) and 0xFF
            out[i] = (address[i].toInt() and mask).toByte()
        }
        return out
    }
}
