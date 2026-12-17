package com.machiav3lli.backup.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CloneProfilesTest {
    @Test
    fun `preserve a saved destination and persist swaps together`(@TempDir dir: File) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "clone.preferences_pb") }
            val pref = PrefCloneProfiles(store)
            assertEquals(CloneProfiles(0, 10), pref.flow().first())
            store.edit { it[UserPrefKey.CLONE_TARGET] = -1 }
            assertEquals(CloneProfiles(0, 10), pref.flow().first())
            store.edit { it[UserPrefKey.CLONE_TARGET] = 11 }
            assertEquals(CloneProfiles(0, 11), pref.flow().first())
            store.edit { it[UserPrefKey.CLONE_TARGET] = 0 }
            assertEquals(CloneProfiles(10, 0), pref.flow().first())
            pref.set(CloneProfiles(11, 0))
            assertEquals(CloneProfiles(11, 0), PrefCloneProfiles(store).flow().first())
            pref.set(pref.flow().first().swapped())
            assertEquals(CloneProfiles(0, 11), PrefCloneProfiles(store).flow().first())
        } finally {
            scope.cancel()
        }
    }
}
