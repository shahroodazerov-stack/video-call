package com.aether.core.sync.stories

import com.aether.core.common.id.Ulid
import com.aether.core.network.nqe.NetworkProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * How much story media to fetch ahead of the viewer for one network profile (Phase 162). Every story already carries
 * its ~25-byte ThumbHash inside the encrypted frame, so 2G/3G viewers see a placeholder at zero cost and only the
 * **next** story's ~8 KB micro-preview is fetched ahead; Wi-Fi fetches the full media of every unseen story.
 */
data class StoryPrefetchPlan(
    /** Fetch the story on screen in full (after its micro-preview when [previewFirst]). */
    val currentFull: Boolean,
    val previewFirst: Boolean,
    /** Upcoming stories in the viewer that get their micro-preview / full media ahead of time. */
    val previewAhead: Int,
    val fullAhead: Int,
    /** Unseen stories prefetched in the background, without the viewer open: previews / full media. */
    val backgroundPreviews: Int,
    val backgroundFull: Int,
)

object StoryPrefetchPolicy {
    /** Background queue bound on Wi-Fi (oldest unseen first, like the playback order). */
    const val WIFI_BACKGROUND_LIMIT = 30

    fun plan(profile: NetworkProfile): StoryPrefetchPlan = when (profile) {
        NetworkProfile.OFFLINE -> StoryPrefetchPlan(false, false, 0, 0, 0, 0)
        NetworkProfile.SURVIVAL_2G, NetworkProfile.CONSTRAINED_3G -> StoryPrefetchPlan(
            currentFull = true,
            previewFirst = true,
            previewAhead = 1,
            fullAhead = 0,
            backgroundPreviews = 0,
            backgroundFull = 0,
        )
        NetworkProfile.STANDARD_4G -> StoryPrefetchPlan(
            currentFull = true,
            previewFirst = false,
            previewAhead = 2,
            fullAhead = 1,
            backgroundPreviews = 3,
            backgroundFull = 0,
        )
        NetworkProfile.UNLIMITED_WIFI -> StoryPrefetchPlan(
            currentFull = true,
            previewFirst = false,
            previewAhead = 0,
            fullAhead = 3,
            backgroundPreviews = 0,
            backgroundFull = WIFI_BACKGROUND_LIMIT,
        )
    }
}

/**
 * Progressive story prefetch (Phase 162): [prefetchAround] while the viewer is open, and a background queue that
 * follows new stories and network changes ([start]). Downloads go through [StoryRepository.fetchMedia], which is
 * idempotent (an object already on disk is never fetched again).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoryPrefetcher(private val repository: StoryRepository, internal val profile: StateFlow<NetworkProfile>) {
    val currentProfile: NetworkProfile get() = profile.value

    fun start(scope: CoroutineScope): Job = scope.launch {
        combine(profile, repository.observeAuthors().map { list -> list.sumOf { it.unseenCount } }) { p, _ -> p }
            .collectLatest { prefetchBackground(it) }
    }

    /** Fetches what the plan allows for unseen stories while nobody is watching; returns the objects fetched. */
    suspend fun prefetchBackground(profile: NetworkProfile = this.profile.value): Int {
        val plan = StoryPrefetchPolicy.plan(profile)
        val limit = maxOf(plan.backgroundFull, plan.backgroundPreviews)
        if (limit == 0) return 0
        val candidates = repository.prefetchCandidates(limit)
        return candidates.take(plan.backgroundFull).count { repository.fetchMedia(it, preview = false) != null } +
            candidates.take(plan.backgroundPreviews).count { repository.fetchMedia(it, preview = true) != null }
    }

    /**
     * The viewer shows [playlist]`[index]`: makes it available (micro-preview first on 2G/3G) and fetches what the
     * plan allows for the stories after it. Returns the objects that are now on disk for the current story.
     */
    suspend fun prefetchAround(playlist: List<Ulid>, index: Int, profile: NetworkProfile = this.profile.value): Int {
        val current = playlist.getOrNull(index) ?: return 0
        val plan = StoryPrefetchPolicy.plan(profile)
        var ready = 0
        if (plan.previewFirst && repository.fetchMedia(current, preview = true) != null) ready++
        if (plan.currentFull && repository.fetchMedia(current, preview = false) != null) ready++
        val ahead = playlist.drop(index + 1)
        ahead.take(plan.fullAhead).forEach { repository.fetchMedia(it, preview = false) }
        ahead.drop(plan.fullAhead).take(plan.previewAhead).forEach { repository.fetchMedia(it, preview = true) }
        return ready
    }
}
