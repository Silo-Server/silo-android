package org.siloserver.silo.common.pairing

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import org.siloserver.silo.pairing.PairingProtocol
import org.siloserver.silo.pairing.PairingReceiverState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Advertises `_silopair._tcp` on the LAN via [NsdManager] and hands each
 * accepted connection (one at a time) to a [PairingReceiver] over a TLS-PSK
 * transport. Mirrors the silo-apple `TVPairingAdvertiser` + `PairingSession`
 * wiring.
 *
 * TXT record carries: v (protocol version), name (device name), id (stable
 * device id), sid (fresh nonce per [start]), st (receiver state), for a
 * setup TV acct=1 (it keeps every account pushed in a session), and, for a
 * signed-out TV (`st=login`), srv (the deployment identity of the server it
 * wants, from `GET /api/v2/system/identity`). Phones offer a `login` TV only
 * when they hold a saved server with that verified identity. A TV asking for
 * a profile's PIN (`st=pin`) sends srv and req (the PIN request's id).
 *
 * The UI observes [PairingReceiver.status]. This class owns only the
 * networking lifecycle.
 */
class TvPairingAdvertiser(
    private val context: Context,
    private val receiver: PairingReceiver,
) {
    private companion object {
        private const val TAG = "TvPairingAdvertiser"
    }

    private val nsdManager: NsdManager =
        context.getSystemService(Context.NSD_SERVICE) as NsdManager

    private var scope: CoroutineScope? = null
    private var serverSocket: ServerSocket? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    /** Holds the port a PIN announcement names. Never listens, so a connection to it is refused. */
    private var closedPort: Socket? = null

    /** One connection at a time; later peers are closed as busy. */
    private val busy = AtomicBoolean(false)

    /** True between [start] and [stop]; gates restoring Advertising after a connection. */
    private val running = AtomicBoolean(false)

    /**
     * Which [start] or [announce] call owns the advertiser. Setup, sign-in and
     * the PIN prompt use it, and navigation can compose two screens during a
     * transition, so a leaving screen's [stop] must not tear down what the
     * arriving one started.
     */
    private var owner = 0L

    /**
     * Start advertising [advertisement] and accepting pairing connections.
     * Idempotent restart: the server-setup screen advertises
     * [PairingAdvertisement.Setup]; the sign-in screen advertises
     * [PairingAdvertisement.login] once it knows its server's identity.
     */
    @Synchronized
    fun start(advertisement: PairingAdvertisement = PairingAdvertisement.Setup): Long {
        stop()
        val token = ++owner
        receiver.advertisement = advertisement
        running.set(true)
        val identity = currentIdentity()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { this.scope = it }

        scope.launch {
            val socket = ServerSocket(0)
            // A later start() or stop() may have run while the socket opened:
            // then this startup publishes nothing and closes its socket.
            val published = synchronized(this@TvPairingAdvertiser) {
                if (token != owner || !running.get()) return@synchronized false
                serverSocket = socket
                registerService(socket.localPort, identity, advertisement)
                receiver.setAdvertising()
                true
            }
            if (!published) {
                runCatching { socket.close() }
                return@launch
            }
            Log.i(TAG, "started pairing listener on port ${socket.localPort}")
            acceptLoop(socket, token)
        }
        return token
    }

    /**
     * Announce [advertisement] (`st=pin`) without accepting connections. Null,
     * changing nothing, while a setup or sign-in screen owns the advertiser: a
     * TV says one thing at a time. [start] takes over from it.
     */
    @Synchronized
    fun announce(advertisement: PairingAdvertisement): Long? {
        if (running.get()) return null
        closeAnnouncement()
        val port = Socket()
        val bound = runCatching { port.bind(InetSocketAddress(0)) }.isSuccess
        if (!bound) {
            runCatching { port.close() }
            return null
        }
        closedPort = port
        registerService(port.localPort, currentIdentity(), advertisement)
        return ++owner
    }

    /** Stop only if the [start] or [announce] that returned [token] still owns the advertiser. */
    @Synchronized
    fun stop(token: Long) {
        if (token == owner) stop()
    }

    /** Stop advertising, close the listening socket, and release any session. */
    @Synchronized
    fun stop() {
        closeAnnouncement()
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope?.cancel()
        scope = null
        running.set(false)
        busy.set(false)
        receiver.setIdle()
    }

    /** Caller holds the monitor. */
    private fun closeAnnouncement() {
        registrationListener?.let { listener ->
            runCatching { nsdManager.unregisterService(listener) }
        }
        registrationListener = null
        runCatching { closedPort?.close() }
        closedPort = null
    }

    private suspend fun acceptLoop(socket: ServerSocket, token: Long) {
        while (true) {
            val client: Socket = try {
                withContext(Dispatchers.IO) { socket.accept() }
            } catch (_: Throwable) {
                Log.i(TAG, "pairing listener stopped")
                return // socket closed (stop()) — exit the loop.
            }
            if (!busy.compareAndSet(false, true)) {
                Log.i(TAG, "rejected pairing connection while busy")
                runCatching { client.close() } // already serving someone — busy.
                continue
            }
            Log.i(TAG, "accepted pairing connection")
            val connScope = scope ?: run {
                runCatching { client.close() }
                return
            }
            connScope.launch {
                try {
                    val transport = withContext(Dispatchers.IO) {
                        TlsPskPairingTransport.accept(client)
                    }
                    Log.i(TAG, "pairing TLS connected")
                    receiver.run(transport)
                    Log.i(TAG, "pairing session ended")
                } catch (t: Throwable) {
                    Log.w(TAG, "pairing connection failed", t)
                    runCatching { client.close() }
                } finally {
                    finishConnection(socket, token)
                }
            }
        }
    }

    /**
     * Release for the next peer and resume advertising state, but only if
     * we're still running. After stop()/cancellation the NSD + socket are
     * down, so leave the receiver Idle rather than falsely claiming
     * Advertising. Completed is a terminal UI dwell state; the setup screen
     * advances after showing it. A lone Failed stays on screen with its
     * explanation until the person closes it
     * (PairingReceiver.cancelActiveSession).
     *
     * A connection whose [start] no longer owns the advertiser touches
     * nothing: a later [start] already reset it, and the listener, busy flag
     * and receiver state are that owner's now.
     */
    @Synchronized
    private fun finishConnection(socket: ServerSocket, token: Long) {
        if (token != owner) return
        busy.set(false)
        val ended = receiver.status.value
        if (ended is PairingReceiverStatus.Completed) {
            running.set(false)
            runCatching { socket.close() }
            if (serverSocket === socket) {
                serverSocket = null
            }
            registrationListener?.let { listener ->
                runCatching { nsdManager.unregisterService(listener) }
            }
            registrationListener = null
        } else if (running.get() && resumesAdvertisingAfterConnection(ended)) {
            receiver.setAdvertising()
        }
    }

    private fun registerService(port: Int, identity: PairingDeviceIdentity, advertisement: PairingAdvertisement) {
        val sid = UUID.randomUUID().toString()
        val serviceInfo = NsdServiceInfo().apply {
            // Android 14's initial Java mDNS backend checks names across service types and
            // silently drops a second service sharing the TV's device name with Google's
            // _androidtvremote2._tcp or with _silocast._tcp. Phones read the display name
            // from TXT `name`.
            serviceName = "SiloPair-${identity.deviceId.take(8)}"
            serviceType = PairingProtocol.SERVICE_TYPE
            this.port = port
            pairingTxtRecord(advertisement, identity, sid).forEach { (key, value) -> setAttribute(key, value) }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "pairing service registration failed: $errorCode")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "pairing service unregistered")
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "pairing service unregistration failed: $errorCode")
            }
        }
        registrationListener = listener
        nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun currentIdentity(): PairingDeviceIdentity {
        return PairingDeviceIdentity(name = TvDeviceName.current(context), deviceId = PairingDeviceId.stable(context))
    }
}

/** What the TV tells the network. Everyone on it can read this, so it names no profile, account or code. */
internal fun pairingTxtRecord(
    advertisement: PairingAdvertisement,
    identity: PairingDeviceIdentity,
    sessionId: String,
): Map<String, String> = buildMap {
    put("v", PairingProtocol.VERSION.toString())
    put("name", identity.name)
    put("id", identity.deviceId)
    put("sid", sessionId)
    put("st", advertisement.state.wire)
    when (advertisement.state) {
        // Any number of pushes per session, the same server again
        // included, each kept as its own account (contract §B.3).
        // A sign-in screen keeps one account, so it doesn't say so.
        PairingReceiverState.Setup -> put(PairingProtocol.TXT_ACCEPTS_ACCOUNTS, "1")
        PairingReceiverState.Login -> advertisement.serverIdentity?.let { put("srv", it) }
        PairingReceiverState.Pin -> {
            advertisement.serverIdentity?.let { put("srv", it) }
            advertisement.requestId?.let { put("req", it) }
        }
    }
}

/**
 * Whether the receiver goes back to Advertising when a connection ends with
 * [ended]. Completed dwells and then leaves the screen; a lone Failed keeps
 * its explanation on screen until the person closes it.
 */
internal fun resumesAdvertisingAfterConnection(ended: PairingReceiverStatus): Boolean =
    ended !is PairingReceiverStatus.Completed && ended !is PairingReceiverStatus.Failed
