package com.kaii.bphotos.immich

import android.content.Context
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.kaii.lavender.immichintegration.AlbumManager
import com.kaii.lavender.immichintegration.ApiClient
import com.kaii.lavender.immichintegration.AssetManager
import com.kaii.lavender.immichintegration.TrashManager
import com.kaii.lavender.immichintegration.serialization.AlbumOrder
import com.kaii.lavender.immichintegration.serialization.DeleteAssets
import com.kaii.lavender.immichintegration.serialization.File
import com.kaii.lavender.immichintegration.serialization.ModifyAlbumAsset
import com.kaii.lavender.immichintegration.serialization.RestoreFromTrash
import com.kaii.lavender.immichintegration.serialization.UpdateAlbumInfo
import com.kaii.bphotos.MainActivity.Companion.immichViewModel
import com.kaii.bphotos.database.MediaDatabase
import com.kaii.bphotos.datastore.SQLiteQuery
import com.kaii.bphotos.helpers.MediaItemSortMode
import com.kaii.bphotos.helpers.calculateSha1Checksum
import com.kaii.bphotos.mediastore.MediaType
import com.kaii.bphotos.mediastore.MultiAlbumDataSource
import com.kaii.bphotos.models.multi_album.DisplayDateFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val TAG = "LAVENDER_UPLOAD_WORKER"

class UploadWorker(
    private val context: Context,
    private val workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {
    companion object {
        const val ENDPOINT_BASE = "endpoint_base"
        const val BEARER_TOKEN = "bearer_token"
        const val MEDIASTORE_QUERY = "mediastore_query"
        const val ALBUM_ID = "album_id"
        const val LAVENDER_ALBUM_ID = "lavender_album_id"
    }

    @OptIn(ExperimentalStdlibApi::class, ExperimentalEncodingApi::class)
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val queryString =
            workerParams.inputData.getString(MEDIASTORE_QUERY)
                ?: return@withContext Result.failure()
        val endpointBase =
            workerParams.inputData.getString(ENDPOINT_BASE)
                ?: return@withContext Result.failure()
        val bearerToken =
            workerParams.inputData.getString(BEARER_TOKEN)
                ?: return@withContext Result.failure()
        val albumId =
            workerParams.inputData.getString(ALBUM_ID) ?: return@withContext Result.failure()
        val lavenderAlbumId =
            workerParams.inputData.getInt(LAVENDER_ALBUM_ID, Int.MAX_VALUE)

        if (lavenderAlbumId == Int.MAX_VALUE) return@withContext Result.failure()

        fun reportProgress(uploaded: Int, total: Int) {
            try {
                immichViewModel.updatePhotoUploadProgress(
                    immichId = albumId,
                    uploaded = uploaded,
                    total = total
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Couldn't update UI, immichViewModel inaccessible")
                Log.e(TAG, e.toString())
            }
        }

        try {
            val apiClient = ApiClient()
            val albumManager = AlbumManager(
                apiClient = apiClient,
                endpointBase = endpointBase,
                bearerToken = bearerToken
            )
            val trashManager = TrashManager(
                apiClient = apiClient,
                endpointBase = endpointBase,
                bearerToken = bearerToken
            )

            val database = MediaDatabase.getInstance(context)

            val immichAlbum = albumManager.getAlbumInfo(albumId = albumId) ?: run {
                Log.e(TAG, "Album $albumId does not exist on Immich server")
                return@withContext Result.failure()
            }

            val query = Json.decodeFromString<SQLiteQuery>(queryString)
            val dataSource = MultiAlbumDataSource(
                context = context,
                queryString = query,
                sortBy = MediaItemSortMode.DateTaken,
                cancellationSignal = CancellationSignal(),
                displayDateFormat = DisplayDateFormat.Default,
                database = database
            )

            val media = dataSource.query().filter { it.type != MediaType.Section }
            val assetManager = AssetManager(
                apiClient = apiClient,
                endpointBase = endpointBase,
                bearerToken = bearerToken
            )

            val immichAlbumAssetsIds = immichAlbum.assets.map { it.deviceAssetId }.toSet()

            val shouldBackup = media.mapNotNull { item ->
                if (item.absolutePath.isEmpty()) return@mapNotNull null

                val immichFile = File(
                    path = item.absolutePath,
                    size = item.size,
                    dateCreated = item.dateTaken * 1000,
                    lastModified = item.dateModified * 1000
                )

                if (item.deviceAssetId !in immichAlbumAssetsIds) immichFile else null
            }

            val successList = mutableListOf<UploadingImmichAsset>()

            reportProgress(0, shouldBackup.size)

            var processedCount = 0
            for (item in shouldBackup) {
                Log.d(TAG, "Item to upload $item")

                try {
                    assetManager.uploadAsset(
                        file = item,
                        deviceId = Build.MODEL
                    )?.let {
                        Log.d(TAG, "Upload status for ${item.path} is ${it.status}")
                        successList.add(
                            UploadingImmichAsset(
                                id = it.id,
                                lastModified = item.lastModified
                            )
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed uploading ${item.path}")
                    Log.e(TAG, e.toString())
                }

                processedCount += 1
                reportProgress(processedCount, shouldBackup.size)
            }

            Log.d(TAG, "Success list $successList")

            try {
                if (successList.isNotEmpty()) {
                    val successIds = successList.map { it.id }.distinct()
                    val assetInfo = successIds.mapNotNull { assetId ->
                        try {
                            assetManager.getAssetInfo(assetId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.e(TAG, e.toString())
                            null
                        }
                    }

                    val trashedIds = assetInfo
                        .filter { it.isTrashed }
                        .map { it.id }
                        .distinct()

                    if (trashedIds.isNotEmpty()) {
                        trashManager.restoreItems(
                            ids = RestoreFromTrash(
                                ids = trashedIds
                            )
                        )
                    }

                    val currentAlbum = albumManager.getAlbumInfo(albumId = albumId) ?: immichAlbum
                    val existingAlbumAssets = currentAlbum.assets.map { it.id }.toSet()
                    val idsToAdd = successIds.filter { it !in existingAlbumAssets }

                    if (idsToAdd.isNotEmpty()) {
                        albumManager.addAssetToAlbum(
                            albumId = albumId,
                            assets = ModifyAlbumAsset(
                                ids = idsToAdd
                            )
                        )
                    }

                    val thumbnailId = successList.maxByOrNull { it.lastModified }?.id
                    if (thumbnailId != null) {
                        albumManager.updateAlbumInfo(
                            albumId = albumId,
                            info = UpdateAlbumInfo(
                                albumName = currentAlbum.albumName,
                                albumThumbnailAssetId = thumbnailId,
                                description = currentAlbum.description,
                                isActivityEnabled = currentAlbum.isActivityEnabled,
                                order = currentAlbum.order ?: AlbumOrder.Descending
                            )
                        )
                    }
                }

                val latestAlbum = albumManager.getAlbumInfo(albumId = albumId)
                if (latestAlbum != null) {
                    val checksumEntries = media.map { item ->
                        item to try {
                            calculateSha1Checksum(java.io.File(item.absolutePath))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.e(TAG, e.toString())
                            null
                        }
                    }

                    if (checksumEntries.all { !it.second.isNullOrEmpty() }) {
                        val backupChecksums = checksumEntries.mapNotNull { it.second }.toSet()

                        val extraAssetIds = latestAlbum.assets
                            .filter { asset ->
                                val checksum = try {
                                    Base64.decode(asset.checksum).toHexString()
                                } catch (e: Throwable) {
                                    null
                                }

                                checksum != null && checksum !in backupChecksums
                            }
                            .map { it.id }
                            .distinct()

                        if (extraAssetIds.isNotEmpty()) {
                            assetManager.deleteAssets(
                                assets = DeleteAssets(
                                    ids = extraAssetIds,
                                    force = false
                                )
                            )
                        }
                    } else {
                        Log.w(TAG, "Skipping remote cleanup because local checksums could not be calculated")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, e.toString())
                e.printStackTrace()
            }

            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, e.toString())
            e.printStackTrace()

            Result.failure()
        } finally {
            reportProgress(0, 0)
        }
    }
}

private data class UploadingImmichAsset(
    val id: String,
    val lastModified: Long
)
