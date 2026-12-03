package dd.p4u1.photowall

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import dd.p4u1.photowall.core.HostAddress
import dd.p4u1.photowall.core.Protocol
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** mDNS registration (host) and one-shot discovery (frame) of `_photowall._tcp.`. */
class NsdHelper(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var registration: NsdManager.RegistrationListener? = null

    @Synchronized
    fun register(port: Int) {
        unregister()
        val manager = nsd ?: return
        val info = NsdServiceInfo().apply {
            serviceName = Protocol.SERVICE_NAME
            serviceType = Protocol.SERVICE_TYPE
            this.port = port
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered as ${i.serviceName}")
            }

            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) {
                Log.w(TAG, "mDNS registration failed: $code")
            }

            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            registration = listener
        } catch (e: Exception) {
            Log.w(TAG, "mDNS registration failed: $e")
        }
    }

    @Synchronized
    fun unregister() {
        val l = registration ?: return
        registration = null
        try {
            nsd?.unregisterService(l)
        } catch (e: Exception) {
        }
    }

    /** Browses for the host and resolves the first result. Blocks up to [timeoutMs]; call off the main thread. */
    fun discover(timeoutMs: Long): HostAddress? {
        val manager = nsd ?: return null
        val done = CountDownLatch(1)
        val result = AtomicReference<HostAddress?>()
        val resolving = AtomicBoolean(false)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (!resolving.compareAndSet(false, true)) return
                try {
                    @Suppress("DEPRECATION")
                    manager.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(i: NsdServiceInfo, code: Int) {
                            resolving.set(false)
                        }

                        override fun onServiceResolved(i: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = i.host
                            if (host != null && i.port in 1..65535) {
                                result.compareAndSet(null, HostAddress(host, i.port))
                                done.countDown()
                            } else {
                                resolving.set(false)
                            }
                        }
                    })
                } catch (e: Exception) {
                    resolving.set(false)
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {
                done.countDown()
            }

            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        try {
            manager.discoverServices(Protocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            return null
        }
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            manager.stopServiceDiscovery(listener)
        } catch (e: Exception) {
            // not started / already stopped
        }
        return result.get()
    }

    companion object {
        private const val TAG = "PhotoWall"
    }
}
