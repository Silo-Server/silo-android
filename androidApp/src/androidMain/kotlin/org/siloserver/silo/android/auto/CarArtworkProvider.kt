package org.siloserver.silo.android.auto

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import org.koin.core.context.GlobalContext
import org.siloserver.silo.network.SiloOkHttp
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/**
 * Covers for Android Auto, which loads only `content://` pictures: the ones the
 * car's lists named, for the signed-in profile they were named for. Each gets a
 * random address, so no other app can ask for one it wasn't given.
 *
 * It lives as long as the app rather than the playback service, so another
 * account's or profile's covers go even when no car is connected.
 */
class CarArtwork(
    context: Context,
    private val identity: StateFlow<Any?>,
    scope: CoroutineScope,
) {
    private sealed interface Cover {
        data class Remote(val url: String) : Cover
        data class Downloaded(val file: File) : Cover
    }

    private data class Listed(val cover: Cover, val owner: Any?)

    private val root = File(context.cacheDir, "car-artwork")
    private val appFiles = listOfNotNull(context.filesDir, context.getExternalFilesDir(null)).map { it.canonicalFile }

    // Insertion order: the oldest listed cover goes first.
    private val listed = object : LinkedHashMap<String, Listed>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Listed>) = size > MAX_LISTED
    }

    init {
        scope.launch {
            // The first value is this start's identity: it clears what another
            // one left on disk before the process last died.
            identity.collect { now ->
                synchronized(listed) { listed.values.removeAll { it.owner != now } }
                root.listFiles()?.filter { it.name != folder(now) }?.forEach { it.deleteRecursively() }
            }
        }
    }

    /** Where a car can load the cover at [url] from. */
    fun uriFor(url: String?): Uri? =
        url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { list(Cover.Remote(it)) }

    /** Where a car can load a download's saved cover at [path] from; it works offline. */
    fun uriForDownload(path: String?): Uri? {
        val file = path?.let { File(it).canonicalFile } ?: return null
        return if (appFiles.any { file.startsWith(it) } && file.isFile) list(Cover.Downloaded(file)) else null
    }

    private fun list(cover: Cover): Uri {
        val now = identity.value
        val name = synchronized(listed) {
            listed.entries.firstOrNull { it.value == Listed(cover, now) }?.key
                ?: UUID.randomUUID().toString().also { listed[it] = Listed(cover, now) }
        }
        return Uri.Builder().scheme("content").authority(CarArtworkProvider.AUTHORITY).appendPath(name).build()
    }

    /** The cover listed as [name], for the profile it was listed for only. Reads the network. */
    fun open(name: String): File {
        val entry = synchronized(listed) { listed[name] }?.takeIf { it.owner == identity.value }
            ?: throw FileNotFoundException(name)
        val file = when (val cover = entry.cover) {
            is Cover.Downloaded -> cover.file
            is Cover.Remote -> fetch(cover.url, File(root, folder(entry.owner)))
        }
        // The profile can change while the cover downloads.
        if (entry.owner != identity.value) throw FileNotFoundException(name)
        return file
    }

    private fun fetch(url: String, folder: File): File {
        // Signed cover URLs change their query on every read; the path names the picture.
        val file = File(folder.apply { mkdirs() }, sha256(url.substringBefore('?')))
        if (file.exists()) return file
        val part = File.createTempFile("cover", null, folder)
        try {
            // The client of the phone's own covers, which sends no sign-in with them.
            SiloOkHttp.imageClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) throw FileNotFoundException(file.name)
                part.outputStream().use { body.byteStream().copyTo(it) }
            }
            if (!part.renameTo(file)) throw FileNotFoundException(file.name)
        } finally {
            part.delete()
        }
        return file
    }

    private fun folder(owner: Any?): String = sha256(owner.toString())

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val MAX_LISTED = 2_000
    }
}

/** Serves [CarArtwork] to the apps [CarCallers] lets browse the library. */
class CarArtworkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment.orEmpty()
        // The system creates providers before Application.onCreate starts Koin.
        val koin = GlobalContext.getOrNull() ?: throw FileNotFoundException(name)
        if (!koin.get<CarCallers>().mayBrowse(callingPackage, Binder.getCallingUid())) throw SecurityException("Not a car")
        val cover = try {
            koin.get<CarArtwork>().open(name)
        } catch (e: IOException) {
            // The only failure a provider can hand to another app.
            throw e as? FileNotFoundException ?: FileNotFoundException(name)
        }
        return ParcelFileDescriptor.open(cover, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "image/*"
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = 0
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "org.siloserver.silo.car-artwork"
    }
}
