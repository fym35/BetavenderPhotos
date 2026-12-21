package com.kaii.bphotos.immich

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.kaii.bphotos.datastore.SQLiteQuery
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.util.UUID

object SchedulingManager {
    private fun uploadTaskName(immichAlbumId: String) = "immich_upload_$immichAlbumId"

    suspend fun scheduleUploadTask(
        context: Context,
        immichAlbumId: String,
        immichEndpointBase: String,
        immichBearerToken: String,
        mediastoreQuery: SQLiteQuery,
        lavenderAlbumId: Int
    ): UUID {
        val uploadWorkRequest: OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(
                    workDataOf(
                        UploadWorker.BEARER_TOKEN to immichBearerToken,
                        UploadWorker.ENDPOINT_BASE to immichEndpointBase,
                        UploadWorker.ALBUM_ID to immichAlbumId,
                        UploadWorker.MEDIASTORE_QUERY to Json.encodeToString(mediastoreQuery),
                        UploadWorker.LAVENDER_ALBUM_ID to lavenderAlbumId
                    )
                )
                .setConstraints(
                    Constraints(
                        requiredNetworkType = NetworkType.UNMETERED
                    )
                )
                .build()

        WorkManager
            .getInstance(context)
            .enqueueUniqueWork(
                uploadTaskName(immichAlbumId),
                ExistingWorkPolicy.REPLACE,
                uploadWorkRequest
            )
            .await()

        return uploadWorkRequest.id
    }

    suspend fun awaitUploadTask(
        context: Context,
        immichAlbumId: String
    ) {
        if (immichAlbumId.isEmpty()) return

        WorkManager
            .getInstance(context)
            .getWorkInfosForUniqueWorkFlow(uploadTaskName(immichAlbumId))
            .first { workInfos ->
                workInfos.isNotEmpty() && workInfos.none { workInfo ->
                    workInfo.state == WorkInfo.State.ENQUEUED ||
                    workInfo.state == WorkInfo.State.RUNNING ||
                    workInfo.state == WorkInfo.State.BLOCKED
                }
            }
    }
}