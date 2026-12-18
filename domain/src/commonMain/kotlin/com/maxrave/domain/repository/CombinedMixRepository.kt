package com.maxrave.domain.repository

import com.maxrave.domain.data.model.home.CombinedMix
import kotlinx.coroutines.flow.Flow

/**
 * Generates and caches YouTube + Spotify combined personalized mixes.
 */
interface CombinedMixRepository {
    /** Emits cached mixes immediately if available, then fresh combined mixes when [forceRefresh] or stale. */
    fun getCombinedMixes(forceRefresh: Boolean = false): Flow<List<CombinedMix>>

    suspend fun getMixById(id: String): CombinedMix?
}
