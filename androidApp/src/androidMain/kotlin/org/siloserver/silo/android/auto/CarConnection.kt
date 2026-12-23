package org.siloserver.silo.android.auto

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * Whether the phone is connected to a car, as Android Auto itself reports it. This is what
 * androidx.car.app's `CarConnection` reads; Silo needs nothing else from that library.
 */
fun carConnection(context: Context): Flow<Boolean> = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            trySend(Unit)
        }
    }
    // The broadcast only says "look again", so it doesn't matter who sends it.
    ContextCompat.registerReceiver(
        context,
        receiver,
        IntentFilter("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"),
        ContextCompat.RECEIVER_EXPORTED,
    )
    trySend(Unit)
    awaitClose { context.unregisterReceiver(receiver) }
}.conflate().map { isConnectedToCar(context) }.flowOn(Dispatchers.IO)

private fun isConnectedToCar(context: Context): Boolean = runCatching {
    context.contentResolver.query(CONNECTION, arrayOf(CONNECTION_STATE), null, null, null)?.use {
        it.moveToFirst() && it.getInt(it.getColumnIndexOrThrow(CONNECTION_STATE)) != NOT_CONNECTED
    }
}.getOrNull() ?: false

private val CONNECTION: Uri = Uri.parse("content://androidx.car.app.connection")
private const val CONNECTION_STATE = "CarConnectionState"
private const val NOT_CONNECTED = 0
