package org.siloserver.silo.common.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout

/**
 * Silo+ VPN, OpenVPN side: drives the "OpenVPN for Android" app
 * (de.blinkt.openvpn, by Arne Schwabe) through its public remote-control
 * service, IOpenVPNAPIService. That app runs the OpenVPN engine; Silo+ hands it
 * the .ovpn file (with the VPN username and password filled in), starts and
 * stops it, and listens for its status.
 *
 * The AIDL is called by hand, so no AIDL build step is needed. Transaction
 * codes follow the method order in IOpenVPNAPIService.aidl (the first method
 * is [IBinder.FIRST_CALL_TRANSACTION]); the API file is exempt from the app's
 * GPL, see its header.
 */
internal class OpenVpnRemote private constructor(
    private val binder: IBinder,
    private val connection: ServiceConnection,
) {
    /** Asks OpenVPN for Android whether Silo+ may control it; non-null means show this first. */
    fun prepare(packageName: String): Intent? = call(TX_PREPARE, { writeString(packageName) }) {
        if (readInt() != 0) Intent.CREATOR.createFromParcel(this) else null
    }

    /** Starts a connection with this whole config (not saved as a profile in that app). */
    /** OpenVPN for Android's own VPN permission; non-null means show this before starting. */
    fun prepareVpnService(): Intent? = call(TX_PREPARE_VPN_SERVICE, {}) {
        if (readInt() != 0) Intent.CREATOR.createFromParcel(this) else null
    }

    fun startVpn(inlineConfig: String) {
        call(TX_START_VPN, { writeString(inlineConfig) }) { }
    }

    fun disconnect() {
        call(TX_DISCONNECT, {}) { }
    }

    /** Status updates, from a binder thread: (state, message, level). */
    fun registerStatus(onStatus: (String, String, String) -> Unit): IBinder {
        val callback = StatusCallback(onStatus)
        call(TX_REGISTER_STATUS, { writeStrongBinder(callback) }) { }
        return callback
    }

    fun unregisterStatus(callback: IBinder) {
        runCatching { call(TX_UNREGISTER_STATUS, { writeStrongBinder(callback) }) { } }
    }

    fun unbind(context: Context) {
        runCatching { context.applicationContext.unbindService(connection) }
    }

    val isAlive: Boolean get() = binder.isBinderAlive

    private fun <T> call(code: Int, write: Parcel.() -> Unit, read: Parcel.() -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR)
            data.write()
            binder.transact(code, data, reply, 0)
            reply.readException()
            return reply.read()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** IOpenVPNStatusCallback: oneway void newStatus(uuid, state, message, level). */
    private class StatusCallback(private val onStatus: (String, String, String) -> Unit) : Binder() {
        init {
            attachInterface(null, CALLBACK_DESCRIPTOR)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == IBinder.INTERFACE_TRANSACTION) {
                reply?.writeString(CALLBACK_DESCRIPTOR)
                return true
            }
            if (code == IBinder.FIRST_CALL_TRANSACTION) {
                data.enforceInterface(CALLBACK_DESCRIPTOR)
                data.readString() // profile uuid
                val state = data.readString().orEmpty()
                val message = data.readString().orEmpty()
                val level = data.readString().orEmpty()
                runCatching { onStatus(state, message, level) }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    companion object {
        const val PACKAGE = "de.blinkt.openvpn"
        private const val SERVICE_DESCRIPTOR = "de.blinkt.openvpn.api.IOpenVPNAPIService"
        private const val CALLBACK_DESCRIPTOR = "de.blinkt.openvpn.api.IOpenVPNStatusCallback"

        // Order in IOpenVPNAPIService.aidl: getProfiles, startProfile,
        // addVPNProfile, startVPN, prepare, prepareVPNService, disconnect,
        // pause, resume, registerStatusCallback, unregisterStatusCallback, …
        private const val TX_START_VPN = IBinder.FIRST_CALL_TRANSACTION + 3
        private const val TX_PREPARE = IBinder.FIRST_CALL_TRANSACTION + 4
        private const val TX_PREPARE_VPN_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 5
        private const val TX_DISCONNECT = IBinder.FIRST_CALL_TRANSACTION + 6
        private const val TX_REGISTER_STATUS = IBinder.FIRST_CALL_TRANSACTION + 9
        private const val TX_UNREGISTER_STATUS = IBinder.FIRST_CALL_TRANSACTION + 10

        fun isInstalled(context: Context): Boolean = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageInfo(PACKAGE, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(PACKAGE, 0)
            }
            true
        }.getOrDefault(false)

        /** Binds to OpenVPN for Android's control service, or throws with a reason to show. */
        suspend fun bind(context: Context): OpenVpnRemote {
            val app = context.applicationContext
            val ready = CompletableDeferred<IBinder>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder) {
                    ready.complete(service)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    SiloVpn.onOpenVpnLost()
                }
            }
            val intent = Intent(SERVICE_DESCRIPTOR).setPackage(PACKAGE)
            val bound = runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
            if (!bound) {
                runCatching { app.unbindService(connection) }
                error("Couldn't reach OpenVPN for Android. Install it, open it once, then try again.")
            }
            val service = runCatching { withTimeout(10_000) { ready.await() } }.getOrElse {
                runCatching { app.unbindService(connection) }
                error("OpenVPN for Android didn't answer. Open it once, then try again.")
            }
            return OpenVpnRemote(service, connection)
        }
    }
}
