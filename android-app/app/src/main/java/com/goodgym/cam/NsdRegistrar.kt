package com.goodgym.cam

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/**
 * 通过 NSD/mDNS 广播自己，服务类型固定为 _goodgym._tcp.
 * 电脑端用 zeroconf 浏览同一类型即可发现本机。
 */
class NsdRegistrar(private val context: Context) {
    companion object {
        private const val TAG = "NsdRegistrar"
        const val SERVICE_TYPE = "_goodgym._tcp."
    }

    private val nsd: NsdManager =
        context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var listener: NsdManager.RegistrationListener? = null

    fun register(serviceName: String, port: Int, resolution: String, authRequired: Boolean) {
        unregister()
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("ver", "1")
            setAttribute("res", resolution)
            setAttribute("name", serviceName)
            // 只广播"需要访问码"，访问码本身不出现在 mDNS 里
            setAttribute("auth", if (authRequired) "1" else "0")
        }
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(registered: NsdServiceInfo) {
                Log.i(TAG, "registered as ${registered.serviceName}")
            }

            override fun onRegistrationFailed(failed: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "register failed: $errorCode")
            }

            override fun onServiceUnregistered(unregistered: NsdServiceInfo) {}

            override fun onUnregistrationFailed(failed: NsdServiceInfo, errorCode: Int) {}
        }
        listener = registration
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
    }

    fun unregister() {
        listener?.let {
            try { nsd.unregisterService(it) } catch (_: Exception) {}
        }
        listener = null
    }
}
