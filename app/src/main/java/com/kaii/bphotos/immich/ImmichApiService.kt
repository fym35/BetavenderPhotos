package com.kaii.bphotos.immich

import android.content.Context
import android.util.Log
import com.kaii.lavender.immichintegration.AlbumManager
import com.kaii.lavender.immichintegration.ApiClient
import com.kaii.lavender.immichintegration.AssetManager
import com.kaii.lavender.immichintegration.ServerManager
import com.kaii.lavender.immichintegration.UserAuth
import com.kaii.lavender.immichintegration.UserManager
import com.kaii.lavender.immichintegration.serialization.Album
import com.kaii.lavender.immichintegration.serialization.CreateAlbum
import com.kaii.lavender.immichintegration.serialization.DeleteAssets
import com.kaii.lavender.immichintegration.serialization.File
import com.kaii.lavender.immichintegration.serialization.LoginCredentials
import com.kaii.lavender.immichintegration.serialization.ServerInfo
import com.kaii.lavender.immichintegration.serialization.ServerStorage
import com.kaii.lavender.immichintegration.serialization.UserFull
import com.kaii.bphotos.datastore.ImmichBackupMedia
import com.kaii.bphotos.datastore.SQLiteQuery
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val TAG = "IMMICH_API_SERVICE"

class ImmichApiService(
    client: ApiClient,
    val endpoint: String,
    val token: String
) {
    companion object {
        const val MAX_RETRIES = 5
        private const val INITIAL_BACKOFF_MS = 500
    }

    private val albumManager =
        AlbumManager(
            apiClient = client,
            endpointBase = endpoint,
            bearerToken = token
        )

    private val userManager =
        UserManager(
            apiClient = client,
            endpointBase = endpoint,
            bearerToken = token
        )

    private val userAuth =
        UserAuth(
            apiClient = client,
            endpointBase = endpoint
        )

    private val assetManager =
        AssetManager(
            apiClient = client,
            endpointBase = endpoint,
            bearerToken = token
        )

    private val serverManager =
        ServerManager(
            apiClient = client,
            endpointBase = endpoint,
            bearerToken = token
        )

    suspend fun getAllAlbums(): List<Album>? {
        try {
            return albumManager.getAllAlbums()
        } catch (e: Throwable) {
            Log.e(TAG, e.toString())
            e.printStackTrace()

            return null
        }
    }

    suspend fun refreshAlbums(): Result<List<Album>> {
        for (i in 0..(MAX_RETRIES - 1)) {
            val new = getAllAlbums()

            if (new != null) return Result.success(new)

            val backoffMs = INITIAL_BACKOFF_MS.toLong() shl i
            delay(backoffMs)
        }

        return Result.failure(
            Exception(
                "Unable to fetch albums!"
            )
        )
    }

    suspend fun getAlbumInfo(
        immichId: String
    ): Album? {
        try {
            return if (immichId.isEmpty()) null
            else albumManager.getAlbumInfo(
                albumId = immichId,
                withoutAssets = false
            )
        } catch (e: Throwable) {
            Log.e(TAG, e.toString())
            e.printStackTrace()

            return null
        }
    }

    @OptIn(ExperimentalEncodingApi::class, ExperimentalStdlibApi::class)
    suspend fun checkDifference(
        immichId: String,
        expectedImmichBackupMedia: Set<ImmichBackupMedia>
    ): ImmichAlbumSyncState {
        try {
            val remoteAlbum = getAlbumInfo(immichId = immichId)

            if (remoteAlbum == null) return ImmichAlbumSyncState.Error("Album $immichId does not exist!")

            val remoteBackupMedia = remoteAlbum.assets.map {
                ImmichBackupMedia(
                    deviceAssetId = it.deviceAssetId,
                    absolutePath = "",
                    checksum = Base64.decode(it.checksum).toHexString()
                )
            }.toSet()

            val remoteIds = remoteBackupMedia.map { it.deviceAssetId }.toSet()
            val expectedIds = expectedImmichBackupMedia.map { it.deviceAssetId }.toSet()

            val missing = expectedImmichBackupMedia
                .filter { it.deviceAssetId !in remoteIds }
                .toSet()
            val extra = remoteBackupMedia
                .filter { it.deviceAssetId !in expectedIds }
                .toSet()

            return if (missing.isEmpty() && extra.isEmpty()) {
                ImmichAlbumSyncState.InSync(expectedImmichBackupMedia)
            } else {
                ImmichAlbumSyncState.OutOfSync(
                    missing = missing,
                    extra = extra
                )
            }
        } catch (e: Throwable) {
            Log.e(TAG, e.toString())
            e.printStackTrace()

            return ImmichAlbumSyncState.Error(e.toString())
        }
    }

    suspend fun removeAlbumFromSync(
        immichId: String
    ) = try {
        if (immichId.isNotEmpty() && albumManager.deleteAlbum(albumId = immichId)) {
            Result.success(immichId)
        } else {
            Result.failure(Exception("Cannot delete album"))
        }
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        Result.failure(e)
    }

    suspend fun addAlbumToSync(
        immichId: String,
        albumName: String,
        albumId: Int,
        currentAlbums: List<Album>,
        context: Context,
        query: SQLiteQuery
    ): Result<String> {
        return try {
            var newId = immichId
            Log.d(TAG, "Current albums $currentAlbums")
            Log.d(TAG, "Requested albums $immichId")
            if (immichId.isBlank() || currentAlbums.none { it.id == immichId }) {
                val new = albumManager.createAlbum(
                    album = CreateAlbum(
                        albumName = albumName,
                        albumUsers = emptyList(),
                        assetIds = emptyList(),
                        description = ""
                    )
                )

                if (new == null) return Result.failure(Exception("Failed creating server side album!"))
                newId = new.id
            }

            Log.d(TAG, "Ended up with new id $newId")

            SchedulingManager.scheduleUploadTask(
                lavenderAlbumId = albumId,
                context = context,
                immichAlbumId = newId,
                immichEndpointBase = endpoint,
                immichBearerToken = token,
                mediastoreQuery = query
            )

            Result.success(newId)
        } catch (e: Throwable) {
            Log.e(TAG, e.toString())
            e.printStackTrace()

            Result.failure(e)
        }
    }

    suspend fun getUserInfo() = try {
        userManager.getMyUser()
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()
        null
    }

    suspend fun setUsername(
        newName: String
    ) = try {
        userManager.changeName(newName) != null
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        false
    }

    suspend fun getProfilePic(
        userId: String
    ) = try {
        userManager.getProfilePic(userId)
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()
        null
    }

    suspend fun setProfilePic(
        file: File
    ) = try {
        userManager.createProfilePic(file) != null
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        false
    }

    suspend fun loginUser(
        credentials: LoginCredentials
    ) = try {
        userAuth.login(credentials)
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        null
    }

    suspend fun logoutUser() = try {
        userAuth.logout(token)?.successful
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        false
    }

    suspend fun deleteAssets(
        deviceIds: List<String>,
        albumId: String
    ) {
        try {
            if (albumId.isEmpty() || deviceIds.isEmpty()) return

            val albumInfo = albumManager.getAlbumInfo(albumId = albumId)
            val ids = albumInfo?.assets
                ?.filter { it.deviceAssetId in deviceIds }
                ?.map { it.id }
                ?.distinct()
                .orEmpty()

            if (ids.isNotEmpty()) {
                assetManager.deleteAssets(
                    assets = DeleteAssets(
                        ids = ids,
                        force = false
                    )
                )
            }
        } catch (e: Throwable) {
            Log.e(TAG, e.toString())
            e.printStackTrace()
        }
    }

    suspend fun getServerInfo() = try {
        serverManager.getAboutInfo()
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        null
    }

    suspend fun getServerStorage() = try {
        serverManager.getStorage()
    } catch (e: Throwable) {
        Log.e(TAG, e.toString())
        e.printStackTrace()

        null
    }
}

sealed class ImmichAlbumSyncState {
    object Loading : ImmichAlbumSyncState()

    data class OutOfSync(
        val missing: Set<ImmichBackupMedia>,
        val extra: Set<ImmichBackupMedia>
    ) : ImmichAlbumSyncState()

    data class InSync(
        val ids: Set<ImmichBackupMedia>
    ) : ImmichAlbumSyncState()

    data class Error(
        val message: String
    ) : ImmichAlbumSyncState()

    data class Syncing(
        val uploaded: Int,
        val total: Int
    ) : ImmichAlbumSyncState()
}

sealed class ImmichServerSidedAlbumsState {
    object Loading : ImmichServerSidedAlbumsState()

    data class Synced(
        val albums: Set<Album>
    ) : ImmichServerSidedAlbumsState()

    data class Error(
        val message: String
    ) : ImmichServerSidedAlbumsState()
}

@Serializable
sealed class ImmichAlbumDuplicateState {
    @Serializable
    object DupeFree : ImmichAlbumDuplicateState()

    @Serializable
    data class HasDupes(
        val dupeAssets: List<ImmichBackupMedia>
    ) : ImmichAlbumDuplicateState()
}

sealed class ImmichUserLoginState {
    data class IsLoggedIn(val info: UserFull) : ImmichUserLoginState()

    object IsNotLoggedIn : ImmichUserLoginState()
}

sealed class ImmichServerState {
    data class HasInfo(val info: ServerInfo, val storage: ServerStorage) : ImmichServerState()

    object Loading : ImmichServerState()
    object Failed : ImmichServerState()
}