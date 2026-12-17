package com.machiav3lli.backup.data.preferences

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CloneProfilesTest {
    private fun withStore(dir: File, test: suspend (PrefCloneProfiles) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { File(dir, "clone.preferences_pb") }
            test(PrefCloneProfiles(store))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `settings round trip restores the direction and both IDs`(@TempDir dir: File) = withStore(dir) { pref ->
        for (ids in listOf(CloneProfiles(), CloneProfiles(10, 0), CloneProfiles(12, 11))) {
            pref.set(ids)
            val json = buildJsonObject { pref.exportTo(this) }.toString()
            val settings = Json.parseToJsonElement(json).jsonObject
            assertEquals(JsonPrimitive(ids.source), settings["user.cloneSource"])
            assertEquals(JsonPrimitive(ids.target), settings["user.cloneTarget"])
            pref.set(ids.swapped())
            pref.importFrom(settings)
            assertEquals(ids, pref.readForClone())
        }
    }

    @Test
    fun `old or malformed settings leave both IDs unchanged`(@TempDir dir: File) = withStore(dir) { pref ->
        val current = CloneProfiles(12, 0)
        pref.set(current)
        for (json in listOf(
            """{"sort_home":1}""",
            """{"user.cloneSource":11}""",
            """{"user.cloneTarget":11}""",
            """{"user.cloneSource":11,"user.cloneTarget":11}""",
            """{"user.cloneSource":0,"user.cloneTarget":-1}""",
            """{"user.cloneSource":"10","user.cloneTarget":0}""",
            """{"user.cloneSource":null,"user.cloneTarget":10}""",
            """{"user.cloneSource":0,"user.cloneTarget":2147483648}""",
        )) {
            pref.importFrom(Json.parseToJsonElement(json).jsonObject)
            assertEquals(current, pref.readForClone(), json)
        }
    }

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
