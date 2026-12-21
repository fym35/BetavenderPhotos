package com.kaii.bphotos.models.immich

import android.app.Application
import android.util.Log
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableState
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.application
import androidx.lifecycle.viewModelScope
import com.kaii.lavender.immichintegration.ApiClient
import com.kaii.lavender.immichintegration.serialization.Album
import com.kaii.lavender.immichintegration.serialization.File
import com.kaii.lavender.immichintegration.serialization.LoginCredentials
import com.kaii.lavender.snackbars.LavenderSnackbarController
import com.kaii.lavender.snackbars.LavenderSnackbarEvents
import com.kaii.bphotos.R
import com.kaii.bphotos.datastore.AlbumInfo
import com.kaii.bphotos.datastore.ImmichBackupMedia
import com.kaii.bphotos.datastore.ImmichBasicInfo
import com.kaii.bphotos.datastore.SettingsAlbumsListImpl
import com.kaii.bphotos.datastore.SettingsImmichImpl
import com.kaii.bphotos.helpers.appStorageDir
import com.kaii.bphotos.immich.ImmichAlbumDuplicateState
import com.kaii.bphotos.immich.ImmichAlbumSyncState
import com.kaii.bphotos.immich.ImmichApiService
import com.kaii.bphotos.immich.ImmichServerSidedAlbumsState
import com.kaii.bphotos.immich.ImmichServerState
import com.kaii.bphotos.immich.ImmichUserLoginState
import com.kaii.bphotos.mediastore.getSQLiteQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.ExperimentalTime

private const val TAG = "IMMICH_VIEW_MODEL"

class ImmichViewModel(
    application: Application,
    private val immichSettings: SettingsImmichImpl,
    private val albumSettings: SettingsAlbumsListImpl
) : AndroidViewModel(application) {
    private val _immichUploadedMediaCount = MutableStateFlow(0)
    val immichUploadedMediaCount = _immichUploadedMediaCount.asStateFlow()

    private val _immichUploadedMediaTotal = MutableStateFlow(0)
    val immichUploadedMediaTotal = _immichUploadedMediaTotal.asStateFlow()

    private val _immichServerAlbums: MutableStateFlow<ImmichServerSidedAlbumsState> =
        MutableStateFlow(ImmichServerSidedAlbumsState.Loading)
    val immichServerAlbums = _immichServerAlbums.asStateFlow()

    private val _immichAlbumsSyncState: MutableStateFlow<Map<String, ImmichAlbumSyncState>> =
        MutableStateFlow(emptyMap())
    val immichAlbumsSyncState = _immichAlbumsSyncState.asStateFlow()

    private val _immichAlbumsDupState: MutableStateFlow<Map<String, ImmichAlbumDuplicateState>> =
        MutableStateFlow(emptyMap())
    val immichAlbumsDupState = _immichAlbumsDupState.asStateFlow()

    private val _immichUserLoginState: MutableStateFlow<ImmichUserLoginState> =
        MutableStateFlow(ImmichUserLoginState.IsNotLoggedIn)
    val immichUserLoginState = _immichUserLoginState.asStateFlow()

    private val _immichServerState: MutableStateFlow<ImmichServerState> =
        MutableStateFlow(ImmichServerState.Loading)
    val immichServerState = _immichServerState.asStateFlow()

    private var immichApiService = ImmichApiService(
        client = ApiClient(),
        endpoint = "",
        token = ""
    )
    private var immichEndpoint = ""
    private val uploadProgressByAlbum = mutableMapOf<String, Pair<Int, Int>>()
    private val profilePictureMutex = Mutex()

    private fun setAlbumSyncState(immichId: String, state: ImmichAlbumSyncState) {
        _immichAlbumsSyncState.update { it + (immichId to state) }
    }

    private fun setAlbumDupState(immichId: String, state: ImmichAlbumDuplicateState) {
        _immichAlbumsDupState.update { it + (immichId to state) }
    }

    @Synchronized
    private fun clearUploadProgress() {
        uploadProgressByAlbum.clear()
        _immichUploadedMediaTotal.value = 0
        _immichUploadedMediaCount.value = 0
    }

    init {
        viewModelScope.launch {
            immichSettings.getImmichBasicInfo().collectLatest { immichPrefs ->
                val endpoint = immichPrefs.endpoint
                val token = immichPrefs.bearerToken

                immichEndpoint = endpoint
                immichApiService = ImmichApiService(
                    client = ApiClient(),
                    endpoint = endpoint,
                    token = token
                )

                if (endpoint.isNotEmpty() && token.isNotEmpty()) {
                    refreshUserInfoInternal()
                    refreshAlbumsInternal()
                } else {
                    Log.d(TAG, "Immich endpoint or token not configured")
                    _immichServerAlbums.value = ImmichServerSidedAlbumsState.Error("Immich endpoint or token not configured.")
                    _immichAlbumsDupState.value = emptyMap()
                    _immichAlbumsSyncState.value = emptyMap()
                    clearUploadProgress()
                    _immichUserLoginState.value = ImmichUserLoginState.IsNotLoggedIn
                }
            }
        }
    }

    private suspend fun refreshAlbumsInternal(
        showError: Boolean = true
    ): Result<List<Album>> {
        _immichServerAlbums.value = ImmichServerSidedAlbumsState.Loading
        val result = immichApiService.refreshAlbums()

        result.onSuccess { albums ->
            _immichServerAlbums.value = ImmichServerSidedAlbumsState.Synced(
                albums = albums.toSet()
            )
        }.onFailure { throwable ->
            _immichServerAlbums.value =
                ImmichServerSidedAlbumsState.Error(throwable.message.toString())

            if (showError) {
                LavenderSnackbarController.pushEvent(
                    LavenderSnackbarEvents.MessageEvent(
                        message = application.applicationContext.resources.getString(R.string.immich_failed_refreshing_albums),
                        icon = R.drawable.error_2,
                        duration = SnackbarDuration.Short,
                        id = throwable.hashCode()
                    )
                )
            }
        }

        return result
    }

    fun refreshAlbums(
        onDone: () -> Unit = {}
    ) {
        viewModelScope.launch {
            refreshAlbumsInternal()
            onDone()
        }
    }

    private suspend fun checkSyncStatusInternal(
        immichAlbumId: String,
        expectedBackupMedia: Set<ImmichBackupMedia>
    ) {
        setAlbumSyncState(immichAlbumId, ImmichAlbumSyncState.Loading)

        var result = immichApiService.checkDifference(
            immichId = immichAlbumId,
            expectedImmichBackupMedia = expectedBackupMedia.toSet()
        )

        if (result is ImmichAlbumSyncState.OutOfSync) {
            val albumDupes = immichAlbumsDupState.value[immichAlbumId]

            if (albumDupes is ImmichAlbumDuplicateState.HasDupes) {
                val dupeChecksums = albumDupes.dupeAssets
                    .map { it.checksum }
                    .filter { it.isNotEmpty() }
                    .toSet()

                val missingNonDupes = result.missing.filter {
                    it.checksum.isEmpty() || it.checksum !in dupeChecksums
                }.toSet()
                val extraNonDupes = result.extra.filter {
                    it.checksum.isEmpty() || it.checksum !in dupeChecksums
                }.toSet()

                result = if (missingNonDupes.isEmpty() && extraNonDupes.isEmpty()) {
                    ImmichAlbumSyncState.InSync(expectedBackupMedia)
                } else {
                    ImmichAlbumSyncState.OutOfSync(
                        missing = missingNonDupes,
                        extra = extraNonDupes
                    )
                }
            }
        }

        Log.d(TAG, "Refreshed result $result")

        setAlbumSyncState(immichAlbumId, result)
    }

    fun checkSyncStatus(immichAlbumId: String, expectedBackupMedia: Set<ImmichBackupMedia>) =
        viewModelScope.launch {
            checkSyncStatusInternal(
                immichAlbumId = immichAlbumId,
                expectedBackupMedia = expectedBackupMedia
            )
        }

    fun removeAlbumFromSync(
        albumInfo: AlbumInfo,
        deleteFromImmich: List<String>?,
        onDone: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            var succeeded = false
            try {
                _immichServerAlbums.value = ImmichServerSidedAlbumsState.Loading

                if (deleteFromImmich != null) {
                    immichApiService.deleteAssets(
                        deviceIds = deleteFromImmich,
                        albumId = albumInfo.immichId
                    )
                }

                val result = immichApiService.removeAlbumFromSync(albumInfo.immichId)
                result.onSuccess { _ ->
                    albumSettings.editInAlbumsList(
                        albumInfo = albumInfo,
                        newInfo = albumInfo.copy(
                            immichId = ""
                        )
                    ).join()
                    _immichAlbumsSyncState.update { it - albumInfo.immichId }
                    _immichAlbumsDupState.update { it - albumInfo.immichId }
                    refreshAlbumsInternal()
                    succeeded = true
                }.onFailure { throwable ->
                    _immichServerAlbums.value =
                        ImmichServerSidedAlbumsState.Error(throwable.message.toString())
                    LavenderSnackbarController.pushEvent(
                        LavenderSnackbarEvents.MessageEvent(
                            message = "Failed deleting album",
                            icon = R.drawable.error_2,
                            duration = SnackbarDuration.Short
                        )
                    )
                }
            } catch (e: Throwable) {
                Log.e(TAG, e.toString())
                e.printStackTrace()
                LavenderSnackbarController.pushEvent(
                    LavenderSnackbarEvents.MessageEvent(
                        message = "Failed deleting album",
                        icon = R.drawable.error_2,
                        duration = SnackbarDuration.Short
                    )
                )
            } finally {
                onDone(succeeded)
            }
        }
    }

    suspend fun addAlbumToSync(
        albumInfo: AlbumInfo,
        notificationBody: MutableState<String>,
        notificationPercentage: MutableFloatState
    ): String {
        if (albumInfo.immichId.isNotEmpty()) {
            setAlbumSyncState(albumInfo.immichId, ImmichAlbumSyncState.Loading)
        }

        val currentAlbums = (_immichServerAlbums.value as? ImmichServerSidedAlbumsState.Synced)?.albums?.toList()
            ?: refreshAlbumsInternal(showError = false).getOrNull()?.also { albums ->
                _immichServerAlbums.value = ImmichServerSidedAlbumsState.Synced(albums.toSet())
            }

        if (currentAlbums != null) {
            val result = immichApiService.addAlbumToSync(
                immichId = albumInfo.immichId,
                albumName = albumInfo.name,
                currentAlbums = currentAlbums,
                context = application.applicationContext,
                query = getSQLiteQuery(albums = albumInfo.paths),
                albumId = albumInfo.id
            )

            result.onSuccess { id ->
                LavenderSnackbarController.pushEvent(
                    LavenderSnackbarEvents.ProgressEvent(
                        message = "Syncing albums...",
                        body = notificationBody,
                        icon = R.drawable.cloud_upload,
                        percentage = notificationPercentage
                    )
                )

                albumSettings.editInAlbumsList(
                    albumInfo = albumInfo,
                    newInfo = albumInfo.copy(
                        immichId = id
                    )
                ).join()
                refreshAlbumsInternal(showError = false)
                return id
            }.onFailure { _ ->
                LavenderSnackbarController.pushEvent(
                    LavenderSnackbarEvents.MessageEvent(
                        message = application.applicationContext.resources.getString(R.string.immich_failed_uploading_albums),
                        icon = R.drawable.error_2,
                        duration = SnackbarDuration.Short
                    )
                )
                return ""
            }
        } else {
            LavenderSnackbarController.pushEvent(
                LavenderSnackbarEvents.MessageEvent(
                    message = application.applicationContext.resources.getString(R.string.immich_failed_uploading_albums),
                    icon = R.drawable.error_2,
                    duration = SnackbarDuration.Short
                )
            )

            return ""
        }

        return ""
    }

    @Synchronized
    fun updatePhotoUploadProgress(
        immichId: String,
        uploaded: Int,
        total: Int
    ) {
        if (total <= 0) {
            uploadProgressByAlbum.remove(immichId)
            _immichAlbumsSyncState.update { states ->
                if (states[immichId] is ImmichAlbumSyncState.Syncing) {
                    states - immichId
                } else {
                    states
                }
            }
        } else {
            uploadProgressByAlbum[immichId] = uploaded to total
            setAlbumSyncState(
                immichId,
                ImmichAlbumSyncState.Syncing(
                    uploaded = uploaded,
                    total = total
                )
            )
        }

        _immichUploadedMediaCount.value = uploadProgressByAlbum.values.sumOf { it.first }
        _immichUploadedMediaTotal.value = uploadProgressByAlbum.values.sumOf { it.second }
    }

    private fun refreshDuplicateStateInternal(
        immichId: String,
        media: Set<ImmichBackupMedia>
    ) {
        val hasChecksum = media.filter { it.checksum.isNotEmpty() && it.deviceAssetId.isNotEmpty() }

        val dupes = hasChecksum
            .groupBy {
                it.checksum
            }
            .flatMap {
                if (it.value.size > 1) it.value else emptyList()
            }

        Log.d(TAG, "Dupes are ${dupes.map { it.checksum }}")

        setAlbumDupState(
            immichId,
            if (dupes.isNotEmpty() && immichId.isNotEmpty()) {
                ImmichAlbumDuplicateState.HasDupes(dupes)
            } else {
                ImmichAlbumDuplicateState.DupeFree
            }
        )
    }

    fun refreshDuplicateState(
        immichId: String,
        media: Set<ImmichBackupMedia>,
        onDone: () -> Unit = {}
    ) = viewModelScope.launch(Dispatchers.IO) {
        refreshDuplicateStateInternal(immichId, media)
        refreshAlbumsInternal(showError = false)
        onDone()
    }

    private suspend fun refreshUserInfoInternal(): Boolean {
        val state = immichApiService.getUserInfo()
        if (state != null) {
            val pfp = immichApiService.getProfilePic(state.id)
            val pfpFile = java.io.File(application.applicationContext.appStorageDir + "/immich_pfp.png")
            profilePictureMutex.withLock {
                withContext(Dispatchers.IO) {
                    if (pfp != null) {
                        runCatching {
                            pfpFile.parentFile?.mkdirs()
                            pfpFile.outputStream().use {
                                it.write(pfp)
                            }
                        }.onFailure {
                            Log.e(TAG, it.toString())
                        }
                    } else if (pfpFile.exists()) {
                        pfpFile.delete()
                    }
                }
            }

            _immichUserLoginState.value =
                ImmichUserLoginState.IsLoggedIn(state.copy(profileImagePath = pfpFile.absolutePath))
            return true
        } else {
            _immichUserLoginState.value = ImmichUserLoginState.IsNotLoggedIn
            return false
        }
    }

    fun refreshUserInfo(
        onDone: () -> Unit = {}
    ) = viewModelScope.launch {
        refreshUserInfoInternal()
        onDone()
    }

    fun setUsername(
        newName: String
    ) = viewModelScope.launch {
        val success = immichApiService.setUsername(newName)

        if (success) retryRefresh()
    }

    fun setProfilePic(
        file: File
    ) = viewModelScope.launch {
        val success = immichApiService.setProfilePic(file)

        if (success) {
            profilePictureMutex.withLock {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val pic = java.io.File(file.path)
                        val dest = java.io.File(application.applicationContext.appStorageDir + "/immich_pfp.png")
                        dest.outputStream().use {
                            it.write(pic.readBytes())
                        }
                    }.onFailure {
                        Log.e(TAG, it.toString())
                    }
                }
            }

            retryRefresh()
        }
    }

    @OptIn(ExperimentalTime::class)
    suspend fun loginUser(
        credentials: LoginCredentials,
        endpointBase: String
    ): Boolean {
        val authService = ImmichApiService(
            client = ApiClient(),
            endpoint = endpointBase,
            token = ""
        )
        val response = authService.loginUser(credentials)

        if (response != null) {
            immichSettings.setImmichBasicInfo(
                ImmichBasicInfo(
                    endpoint = endpointBase,
                    bearerToken = response.accessToken
                )
            ).join()

            immichEndpoint = endpointBase
            immichApiService = ImmichApiService(
                client = ApiClient(),
                endpoint = endpointBase,
                token = response.accessToken
            )

            retryRefresh()
            refreshAlbumsInternal()
            return true
        } else return false
    }

    private suspend fun retryRefresh() {
        repeat(4) { i ->
            if (refreshUserInfoInternal()) return
            delay(1000L shl i)
        }
        refreshUserInfoInternal()
    }

    @OptIn(ExperimentalTime::class)
    suspend fun logoutUser() {
        immichApiService.logoutUser()

        immichSettings.setImmichBasicInfo(
            ImmichBasicInfo(
                endpoint = immichEndpoint,
                bearerToken = ""
            )
        ).join()

        immichApiService = ImmichApiService(
            client = ApiClient(),
            endpoint = immichEndpoint,
            token = ""
        )

        withContext(Dispatchers.IO) {
            java.io.File(application.applicationContext.appStorageDir + "/immich_pfp.png").delete()
        }

        _immichUserLoginState.value = ImmichUserLoginState.IsNotLoggedIn
        _immichServerAlbums.value = ImmichServerSidedAlbumsState.Error("Immich endpoint or token not configured.")
        _immichAlbumsDupState.value = emptyMap()
        _immichAlbumsSyncState.value = emptyMap()
        _immichServerState.value = ImmichServerState.Failed
        clearUploadProgress()
    }

    suspend fun refreshAllForWait(
        immichId: String,
        expectedPhotoImmichIds: Set<ImmichBackupMedia>
    ) {
        if (immichId.isBlank()) {
            _immichAlbumsSyncState.update { it - immichId }
            _immichAlbumsDupState.update { it - immichId }
            return
        }

        refreshDuplicateStateInternal(immichId, expectedPhotoImmichIds)
        checkSyncStatusInternal(immichId, expectedPhotoImmichIds)
        refreshAlbumsInternal(showError = false)
    }

    fun refreshAllFor(
        immichId: String,
        expectedPhotoImmichIds: Set<ImmichBackupMedia>,
        onDone: () -> Unit
    ) = viewModelScope.launch {
        try {
            refreshAllForWait(
                immichId = immichId,
                expectedPhotoImmichIds = expectedPhotoImmichIds
            )
        } finally {
            onDone()
        }
    }

    fun refreshServerInfo() = viewModelScope.launch {
        if (_immichUserLoginState.value !is ImmichUserLoginState.IsLoggedIn) {
            _immichServerState.value = ImmichServerState.Failed
            return@launch
        }

        _immichServerState.value = ImmichServerState.Loading
        val info = immichApiService.getServerInfo()
        val storage = immichApiService.getServerStorage()

        if (info != null && storage != null) {
            _immichServerState.value = ImmichServerState.HasInfo(info, storage)
        } else {
            _immichServerState.value = ImmichServerState.Failed
        }
    }
}