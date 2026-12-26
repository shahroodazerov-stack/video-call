package com.aether.feature.stories.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.storyPreferences: DataStore<Preferences> by preferencesDataStore(name = "aether_story_preferences")
private val MUTED = stringSetPreferencesKey("muted_authors")

/** Contacts whose status updates are tucked away. Kept on this device only; the author is not told. */
@Singleton
class MutedStories @Inject constructor(@ApplicationContext private val context: Context) {
    val authors: Flow<Set<String>> = context.storyPreferences.data.map { it[MUTED].orEmpty() }

    suspend fun toggle(authorId: String) {
        context.storyPreferences.edit {
            val muted = it[MUTED].orEmpty()
            it[MUTED] = if (authorId in muted) muted - authorId else muted + authorId
        }
    }
}
