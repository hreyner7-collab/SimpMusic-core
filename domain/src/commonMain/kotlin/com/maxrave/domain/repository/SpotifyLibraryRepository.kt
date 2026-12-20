package com.maxrave.domain.repository

import com.maxrave.domain.data.type.PlaylistType
import com.maxrave.domain.utils.Resource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class SpotifyLibraryKind {
    LIKED_SONGS,
    PLAYLIST,
    ALBUM,
    TRACK,
}

data class SpotifyLibraryItem(
    val id: String,
    val kind: SpotifyLibraryKind,
    val title: String,
    val subtitle: String,
    val thumbnailUrl: String?,
    val trackCount: Int,
    val localPlaylistId: Long? = null,
    val lastSyncedAtMs: Long? = null,
) : PlaylistType {
    override fun playlistType(): PlaylistType.Type = PlaylistType.Type.LOCAL
}

data class SpotifyLibraryLoadProgress(
    val stage: String,
    val detail: String = "",
    val progress: Float = 0f,
    val itemsFound: Int = 0,
)

data class SpotifyImportProgress(
    val total: Int,
    val processed: Int,
    val matched: Int,
    val failed: Int,
    val currentTitle: String = "",
    val targetLocalPlaylistId: Long? = null,
    val playlistTitle: String = "",
    val isFinished: Boolean = false,
    val errorMessage: String? = null,
    val stageMessage: String = "",
    val progressFraction: Float? = null,
)

data class SpotifyListeningSeed(
    val spotifyId: String?,
    val title: String,
    val artists: List<String>,
    val albumName: String? = null,
    val thumbnailUrl: String? = null,
    val durationMs: Long = 0L,
    val weight: Double = 1.0,
    val isLiked: Boolean = false,
)

interface SpotifyLibraryRepository {
    val libraryLoadProgress: StateFlow<SpotifyLibraryLoadProgress?>
        get() = EMPTY_SPOTIFY_LOAD_PROGRESS

    fun isSpotifyConnected(): Flow<Boolean>

    /** Returns tracks from Spotify recently played, top tracks, and synced local playlists for personalized mixes. */
    suspend fun getSpotifyListeningSeeds(): List<SpotifyListeningSeed> = emptyList()

    /** True while the user is signed in through their own Spotify developer app. */
    fun hasOwnAppSession(): Flow<Boolean>

    /** Saves [clientId] and returns the Spotify login page to open in the browser. */
    suspend fun startOwnAppLogin(clientId: String): Result<String>

    /** Finishes the login from the `simpmusic://spotify-auth?code=…` link, or that link pasted by hand. */
    suspend fun completeOwnAppLogin(callbackUrl: String): Result<Unit>

    suspend fun signOutOwnApp()

    suspend fun getUserSpotifyLibrary(forceRefresh: Boolean = false): Resource<List<SpotifyLibraryItem>>

    suspend fun refreshLocalSyncStatus(items: List<SpotifyLibraryItem>): List<SpotifyLibraryItem>

    fun importSpotifyItem(item: SpotifyLibraryItem): Flow<SpotifyImportProgress>

    fun importFromLink(url: String): Flow<SpotifyImportProgress>

    fun syncAllSpotifyLibrary(): Flow<SpotifyImportProgress>
}

private val EMPTY_SPOTIFY_LOAD_PROGRESS: StateFlow<SpotifyLibraryLoadProgress?> = MutableStateFlow(null)
