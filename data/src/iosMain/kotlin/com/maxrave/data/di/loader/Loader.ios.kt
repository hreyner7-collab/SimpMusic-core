package com.maxrave.data.di.loader

import com.maxrave.domain.data.model.librarysync.LibrarySyncState
import com.maxrave.domain.data.model.librarysync.PendingSettings
import com.maxrave.domain.mediaservice.handler.DownloadHandler
import com.maxrave.domain.repository.LibrarySyncRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.koin.core.context.loadKoinModules
import org.koin.dsl.module

actual fun loadMediaService() {
    loadKoinModules(
        module {
            single<DownloadHandler> {
                object : DownloadHandler {
                    override suspend fun downloadTrack(
                        videoId: String,
                        title: String,
                        thumbnail: String,
                    ) = Unit

                    override fun removeDownload(videoId: String) = Unit

                    override fun removeAllDownloads() = Unit

                    override val downloads: StateFlow<Map<String, Pair<DownloadHandler.Download?, DownloadHandler.Download?>>> =
                        MutableStateFlow(emptyMap())

                    override val downloadTask: StateFlow<Map<String, Int>> = MutableStateFlow(emptyMap())
                }
            }
        },
    )
}

actual fun loadLoginSyncModule() {
    loadKoinModules(
        module {
            single<LibrarySyncRepository> {
                object : LibrarySyncRepository {
                    override val state: StateFlow<LibrarySyncState> = MutableStateFlow(LibrarySyncState())
                    override val pendingSettings: StateFlow<PendingSettings?> = MutableStateFlow(null)

                    override suspend fun syncNow() = Unit

                    override suspend fun unpairAll() = Unit

                    override suspend fun applyPendingSettings() = Unit

                    override suspend fun dismissPendingSettings() = Unit
                }
            }
        },
    )
}
