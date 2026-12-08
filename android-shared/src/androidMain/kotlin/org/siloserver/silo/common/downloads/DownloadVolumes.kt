package org.siloserver.silo.common.downloads

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import androidx.core.content.edit
import org.json.JSONArray
import java.io.File

/**
 * The storage volumes new downloads can go to (built-in storage, an SD card)
 * and the one the user picked. The choice is device-local. When the picked
 * volume is missing, new downloads go to built-in storage. Android 10 and
 * later only: older versions write to public folders, which an app can't
 * reach on an SD card.
 *
 * It also keeps the deletes that could not reach a removed card, so they run
 * once the card is back ([MediaStorePublicDownloadStore.finishVolumeDeletes]).
 */
class DownloadVolumes(
    context: Context,
    private val mountedNames: () -> Set<String> = defaultMountedNames(context.applicationContext),
) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    /** [name] is the MediaStore volume name; [label] is the system's name for it. */
    data class Volume(val name: String, val label: String, val directory: File)

    /** A path delete still owed to [volume], as [MediaStorePublicDownloadStore] ran it on the mounted ones. */
    data class PendingDelete(val volume: String, val collection: String, val selection: String, val arguments: List<String>)

    /** Mounted volumes, built-in storage first (the [Context.getExternalFilesDirs] order). */
    fun available(): List<Volume> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val storageManager = context.getSystemService(StorageManager::class.java) ?: return emptyList()
        val mediaVolumes = mountedNames()
        return context.getExternalFilesDirs(null).filterNotNull().mapNotNull { dir ->
            val volume = storageManager.getStorageVolume(dir) ?: return@mapNotNull null
            if (volume.state != Environment.MEDIA_MOUNTED) return@mapNotNull null
            val name = if (volume.isPrimary) MediaStore.VOLUME_EXTERNAL_PRIMARY else volume.uuid?.lowercase()
            name?.takeIf { it in mediaVolumes }?.let { Volume(it, volume.getDescription(context), dir) }
        }
    }

    /** The picked volume's name; null until the user picks one. */
    var selectedName: String?
        get() = prefs.getString(KEY_VOLUME, null)
        set(value) = prefs.edit { putString(KEY_VOLUME, value) }

    /** The picked volume while it is mounted; null means built-in storage. Cheap until a volume is picked. */
    fun writeVolume(): Volume? {
        val name = selectedName ?: return null
        return available().firstOrNull { it.name == name }
    }

    /** Notes that [name] holds downloads, so a delete made while it is out waits for it. */
    fun recordWrite(name: String) = synchronized(lock) {
        val written = written()
        if (name !in written) prefs.edit { putStringSet(KEY_WRITTEN, written + name) }
    }

    /** Volumes that hold downloads but are not mounted now. */
    fun missingVolumes(): Set<String> {
        val written = written()
        return if (written.isEmpty()) emptySet() else written - mountedNames()
    }

    fun isMounted(name: String): Boolean = name in mountedNames()

    fun addPendingDelete(entry: PendingDelete) = synchronized(lock) {
        prefs.edit { putStringSet(KEY_PENDING_DELETES, pendingStrings() + entry.encode()) }
    }

    fun pendingDeletes(): List<PendingDelete> = pendingStrings().mapNotNull(::decode)

    fun removePendingDelete(entry: PendingDelete) = synchronized(lock) {
        prefs.edit { putStringSet(KEY_PENDING_DELETES, pendingStrings() - entry.encode()) }
    }

    private fun written(): Set<String> = prefs.getStringSet(KEY_WRITTEN, null).orEmpty()

    private fun pendingStrings(): Set<String> = prefs.getStringSet(KEY_PENDING_DELETES, null).orEmpty()

    private fun PendingDelete.encode(): String =
        JSONArray(listOf(volume, collection, selection) + arguments).toString()

    private fun decode(value: String): PendingDelete? = runCatching {
        val parts = JSONArray(value).let { array -> List(array.length()) { array.getString(it) } }
        PendingDelete(parts[0], parts[1], parts[2], parts.drop(3))
    }.getOrNull()

    private companion object {
        const val PREFS_NAME = "silo_downloads"
        const val KEY_VOLUME = "volume"
        const val KEY_WRITTEN = "written_volumes"
        const val KEY_PENDING_DELETES = "pending_deletes"

        fun defaultMountedNames(context: Context): () -> Set<String> = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.getExternalVolumeNames(context) else emptySet()
        }
    }
}
