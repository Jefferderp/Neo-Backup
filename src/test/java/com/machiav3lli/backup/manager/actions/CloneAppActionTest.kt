package com.machiav3lli.backup.manager.actions

import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneAppActionTest {
    @Test
    fun `only an unambiguous preview can authorize the corresponding action`() {
        assertEquals(Operation.INSTALL, CloneAppAction.parsePreview(listOf("install none 0 0"))?.operation)
        assertEquals(Operation.REPLACE, CloneAppAction.parsePreview(listOf("replace apk 0 0"))?.operation)
        assertNull(CloneAppAction.parsePreview(emptyList()))
        assertNull(CloneAppAction.parsePreview(listOf("install none 0 0", "replace apk 0 0")))
        assertNull(CloneAppAction.parsePreview(listOf("error")))
    }

    @Test
    fun `preview reports what will be overwritten and how much must be copied`() {
        val install = CloneAppAction.parsePreview(listOf("install none 123 456"))
        assertEquals(Operation.INSTALL, install?.operation)
        assertEquals("none", install?.apkState)
        assertEquals(123L, install?.bytesToCopy)
        assertEquals(456L, install?.apkBytes)
        assertFalse(install!!.overwrites)
        assertEquals("--install", install.operation.argument)

        val replace = CloneAppAction.parsePreview(listOf("replace apk 789 456"))
        assertEquals(Operation.REPLACE, replace?.operation)
        assertEquals("apk", replace?.apkState)
        assertEquals(789L, replace?.bytesToCopy)
        assertTrue(replace!!.overwrites)

        assertNull(CloneAppAction.parsePreview(listOf("replace bogus 123 1")))
        assertNull(CloneAppAction.parsePreview(listOf("replace apk -1 1")))
        assertNull(CloneAppAction.parsePreview(listOf("replace apk 1 -1")))
        assertNull(CloneAppAction.parsePreview(listOf("replace apk 1")))
        assertNull(CloneAppAction.parsePreview(listOf("replace apk 1 2 3")))
        assertNull(CloneAppAction.parsePreview(listOf("replace apk 1 99999999999999999999")))
    }

    @Test
    fun `data needs two copies and the apk is only charged when the destination lacks it`() {
        // Staging holds a copy next to the destination while the old data still exists.
        val replace = CloneAppAction.StorageNeed.of(10_000, "apk", apkBytes = 7_000)
        assertEquals(20_000L, replace?.required)
        assertEquals(0L, replace?.requiredForApk)
        assertEquals(20_000L, replace?.requiredForData)

        val install = CloneAppAction.StorageNeed.of(10_000, "none", apkBytes = 7_000)
        assertEquals(27_000L, install?.required)
        assertEquals(7_000L, install?.requiredForApk)
        assertEquals(20_000L, install?.requiredForData)

        assertNull(CloneAppAction.StorageNeed.of(-1, "apk", 0))
        assertNull(CloneAppAction.StorageNeed.of(1, "apk", -1))
        assertNull(CloneAppAction.StorageNeed.of(1, "bogus", 0))
    }

    @Test
    fun `the batch total adds every app and keeps the worst-case apk`() {
        val one = checkNotNull(CloneAppAction.StorageNeed.of(1_000, "none", apkBytes = 500))
        val two = checkNotNull(CloneAppAction.StorageNeed.of(3_000, "apk", apkBytes = 9_999))
        val total = CloneAppAction.StorageNeed.sum(listOf(one, two))
        assertEquals(8_500L, total.required) // 2*(1000+3000) + 500: only the app missing its APK is charged
        assertEquals(4_000L, total.bytesToCopy)
        assertEquals("none", total.apkState)
        assertTrue(total.insufficient(8_499))
        assertFalse(total.insufficient(8_500))
        assertThrows(IllegalArgumentException::class.java) { CloneAppAction.StorageNeed.sum(emptyList()) }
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
