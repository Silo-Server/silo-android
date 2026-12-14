package org.siloserver.silo.android.sync

import android.content.Context
import com.google.android.gms.auth.blockstore.Blockstore
import com.google.android.gms.auth.blockstore.DeleteBytesRequest
import com.google.android.gms.auth.blockstore.RetrieveBytesRequest
import com.google.android.gms.auth.blockstore.StoreBytesData
import com.google.android.gms.common.api.ApiException
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import kotlinx.coroutines.tasks.await
import org.siloserver.silo.android.BuildConfig
import org.siloserver.silo.common.sync.SyncPlatform

internal class AndroidSyncPlatform(private val context: Context) : SyncPlatform {
    private val blockstore by lazy { Blockstore.getClient(context) }
    private val key = if (BuildConfig.DEBUG) "silo-sync-app-key-dev" else "silo-sync-app-key"

    override suspend fun integrityToken(requestHash: String): String? {
        val project = BuildConfig.SYNC_INTEGRITY_PROJECT
        if (project == 0L) return null
        val provider = IntegrityManagerFactory.createStandard(context).prepareIntegrityToken(
            PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(project).build(),
        ).await()
        return provider.request(StandardIntegrityTokenRequest.builder().setRequestHash(requestHash).build()).await().token()
    }

    override suspend fun backup(item: String) {
        val bytes = item.encodeToByteArray()
        val encryptedBackup = try {
            blockstore.isEndToEndEncryptionAvailable().await()
        } catch (_: ApiException) {
            false
        }
        val data = StoreBytesData.Builder().setKey(key).setBytes(bytes)
            .setShouldBackupToCloud(encryptedBackup).build()
        check(blockstore.storeBytes(data).await() == bytes.size)
    }

    override suspend fun transferredItem(): String? {
        val request = RetrieveBytesRequest.Builder().setKeys(listOf(key)).build()
        return blockstore.retrieveBytes(request).await().blockstoreDataMap[key]?.bytes
            ?.decodeToString(throwOnInvalidSequence = true)
    }

    override suspend fun clearBackup() {
        blockstore.deleteBytes(DeleteBytesRequest.Builder().setKeys(listOf(key)).build()).await()
    }
}
