package com.machiav3lli.backup.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import com.machiav3lli.backup.R
import com.machiav3lli.backup.ui.compose.component.CloneProfilesPreference
import com.machiav3lli.backup.ui.compose.icons.Phosphor
import com.machiav3lli.backup.ui.compose.icons.phosphor.User
import kotlinx.coroutines.flow.first

data class CloneProfiles(val source: Int = 0, val target: Int = 10) {
    fun swapped() = CloneProfiles(target, source)

    fun resolve(profiles: Map<Int, String>): Resolved? {
        if (source == target) return null
        return Resolved(this, profiles[source] ?: return null, profiles[target] ?: return null)
    }

    data class Resolved(val ids: CloneProfiles, val from: String, val to: String)
}

// Persist both endpoints in a single edit. These IDs are device-local, not exportable.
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
        require(value.source >= 0 && value.target >= 0 && value.source != value.target)
        this[UserPrefKey.CLONE_SOURCE] = value.source
        this[UserPrefKey.CLONE_TARGET] = value.target
    }

    // A read failure must not silently switch a destructive operation to the defaults.
    suspend fun readForClone() = decode(store.data.first())
}
