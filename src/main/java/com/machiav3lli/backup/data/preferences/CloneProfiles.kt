package com.machiav3lli.backup.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import com.machiav3lli.backup.R
import com.machiav3lli.backup.ui.compose.component.CloneProfilesPreference
import com.machiav3lli.backup.ui.compose.icons.Phosphor
import com.machiav3lli.backup.ui.compose.icons.phosphor.User
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

data class CloneProfiles(val source: Int = 0, val target: Int = 10) {
    internal fun isValid() = source >= 0 && target >= 0 && source != target

    fun swapped() = CloneProfiles(target, source)

    fun resolve(profiles: Map<Int, String>): Resolved? {
        if (!isValid()) return null
        return Resolved(this, profiles[source] ?: return null, profiles[target] ?: return null)
    }

    data class Resolved(val ids: CloneProfiles, val from: String, val to: String)
}

// Persist both endpoints in a single edit, including when restoring settings.
class PrefCloneProfiles(private val store: DataStore<Preferences>) : PrefDelegate<CloneProfiles>(
    titleId = R.string.prefs_clone_profiles,
    summaryId = -1,
    icon = Phosphor.User,
    defaultValue = CloneProfiles(),
    private = true,
    dataStore = store,
    dataStoreKey = UserPrefKey.CLONE_SOURCE,
    UI = { pref, _, index, size -> CloneProfilesPreference(pref as PrefCloneProfiles, index, size) },
) {
    override fun decode(preferences: Preferences): CloneProfiles {
        // Earlier builds only saved the destination (-1 meant unset).
        val target = preferences[UserPrefKey.CLONE_TARGET]?.takeUnless { it == -1 } ?: defaultValue.target
        val source = preferences[UserPrefKey.CLONE_SOURCE]
            ?: if (target == defaultValue.source) defaultValue.target else defaultValue.source
        return CloneProfiles(source, target)
    }

    override fun MutablePreferences.encode(value: CloneProfiles) {
        require(value.isValid())
        this[UserPrefKey.CLONE_SOURCE] = value.source
        this[UserPrefKey.CLONE_TARGET] = value.target
    }

    internal fun exportTo(settings: JsonObjectBuilder) {
        val profiles = value
        settings.put(UserPrefKey.CLONE_SOURCE.name, profiles.source)
        settings.put(UserPrefKey.CLONE_TARGET.name, profiles.target)
    }

    internal suspend fun importFrom(settings: JsonObject) {
        fun profileId(key: Preferences.Key<Int>): Int? {
            val id = settings[key.name] as? JsonPrimitive ?: return null
            return if (id.isString) null else id.content.toIntOrNull()
        }

        // Never combine a partial export with a local endpoint or a default.
        val source = profileId(UserPrefKey.CLONE_SOURCE) ?: return
        val target = profileId(UserPrefKey.CLONE_TARGET) ?: return
        val profiles = CloneProfiles(source, target)
        if (profiles.isValid()) set(profiles)
    }

    // A read failure must not silently switch a destructive operation to the defaults.
    suspend fun readForClone() = decode(store.data.first())
}
