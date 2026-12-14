package org.siloserver.silo.common.sync

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.siloserver.silo.common.BuildConfig

class SyncServices(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("sync_services", Context.MODE_PRIVATE)
    init { SyncDefaults.preferences = preferences }

    val store: String get() = SyncDefaults.store
    val relay: String get() = SyncDefaults.relay
    val page: String get() = SyncDefaults.page

    fun save(store: String, relay: String, page: String = this.page) {
        preferences.edit()
            .putString("store", serviceOrigin(store))
            .putString("relay", serviceOrigin(relay))
            .putString("page", serviceOrigin(page))
            .apply()
    }
}

internal fun serviceOrigin(value: String) = httpsAddress(value.trim().removeSuffix("/")).also {
    require(it.toHttpUrl().encodedPath == "/")
}

internal object SyncDefaults {
    @Volatile var preferences: SharedPreferences? = null
    val page get() = preferences?.getString("page", null)
        ?: if (BuildConfig.DEBUG) "https://sync.dev.siloserver.org" else "https://sync.siloserver.org"
    val store get() = preferences?.getString("store", null)
        ?: if (BuildConfig.DEBUG) "https://syncstore.dev.siloserver.org" else "https://syncstore.siloserver.org"
    val relay get() = preferences?.getString("relay", null)
        ?: if (BuildConfig.DEBUG) "https://pair.dev.siloserver.org" else "https://pair.siloserver.org"
}
