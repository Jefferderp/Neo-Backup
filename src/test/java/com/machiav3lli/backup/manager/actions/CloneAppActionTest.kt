package com.machiav3lli.backup.manager.actions

import com.machiav3lli.backup.data.preferences.CloneProfiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CloneAppActionTest {
    @Test
    fun `only an unambiguous preview can authorize the corresponding action`() {
        assertEquals("--install", CloneAppAction.parsePreview(listOf("install"))?.argument)
        assertEquals("--replace", CloneAppAction.parsePreview(listOf("replace"))?.argument)
        assertNull(CloneAppAction.parsePreview(emptyList()))
        assertNull(CloneAppAction.parsePreview(listOf("install", "replace")))
        assertNull(CloneAppAction.parsePreview(listOf("error")))
    }

    private val users = listOf(
        "Users:",
        "\tUserInfo{0:Owner:13} running",
        "\tUserInfo{10:Private: space:1030} running",
        "\tUserInfo{11:Work:30}",
        "\tUserInfo{invalid:Unknown:20}",
    )

    @Test
    fun `include all profiles including the one hosting Neo Backup`() {
        val expected = mapOf(0 to "Owner (0)", 10 to "Private: space (10)", 11 to "Work (11)")
        assertEquals(expected, CloneAppAction.parseProfiles(users))
    }

    @Test
    fun `use actual type rather than guessing Private Space from id 10`() {
        val output = listOf(
            "3 users:",
            "0: id=0, name=Owner, type=full.SYSTEM, flags=ADMIN (running)",
            "1: id=10, name=Work, type=profile.MANAGED, flags=PROFILE (parentId=0)",
            "2: id=13, name=null, type=profile.PRIVATE, flags=PROFILE (parentId=0)",
        )
        assertEquals(mapOf(0 to "Owner (0)", 10 to "Work (10)", 13 to "Private Space (13)"),
            CloneAppAction.parseProfiles(output))
    }

    @Test
    fun `defaults and swap do not depend on the running user`() {
        val profiles = CloneAppAction.parseProfiles(users)
        val defaults = CloneProfiles()
        assertEquals(CloneProfiles(0, 10), defaults)
        assertEquals(CloneProfiles(10, 0), defaults.swapped())
        assertEquals("Owner (0)", defaults.resolve(profiles)?.from)
        assertEquals("Owner (0)", defaults.swapped().resolve(profiles)?.to)
        assertEquals("Work (11)", CloneProfiles(11, 10).resolve(profiles)?.from)
    }

    @Test
    fun `never substitute an unavailable endpoint or clone into the same profile`() {
        val profiles = CloneAppAction.parseProfiles(users)
        assertNull(CloneProfiles(10, 10).resolve(profiles))
        assertNull(CloneProfiles(0, 12).resolve(profiles))
        assertNull(CloneProfiles(12, 0).resolve(profiles))
    }

    @Test
    fun `only accept an exact package and uid belonging to the configured source`() {
        val output = listOf(
            "package:org.example.app.debug uid:1010101",
            "package:org.example.app uid:1010123",
            "package:org.example.local uid:10123",
            "package:org.example.bad uid:1010100,10100",
            "package:org.example.overflow uid:4294967296",
        )
        val apps = CloneAppAction.parsePackages(output, 10, ownAppId = 10101)
        assertEquals(mapOf("org.example.app" to 10123), apps)
        assertNull(apps["org.example"])
        assertEquals(mapOf("org.example.local" to 10123),
            CloneAppAction.parsePackages(output, 0, ownAppId = 10101))
    }
}
