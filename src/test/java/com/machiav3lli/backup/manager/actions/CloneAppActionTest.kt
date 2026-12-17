package com.machiav3lli.backup.manager.actions

import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import com.machiav3lli.backup.manager.actions.CloneAppAction.Outcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneAppActionTest {
    private val ce = "/data/user/0/.nb-clone.Abc12345"
    private val de = "/data/user_de/0/.nb-clone.Def56789"

    @Test
    fun `commit with retained previous data is not a cleanup warning`() {
        val out = listOf("Package org.example installed for user: 0", "NB_PENDING $ce", "NB_PENDING $de",
            "NB_COMMITTED", "NB_BACKUP $ce", "NB_BACKUP $de", "NB_FINISHED")
        assertEquals(Outcome.Committed(backups = listOf(ce, de)), CloneAppAction.parseOutcome(0, out, emptyList()))
        assertEquals(Outcome.Committed(), CloneAppAction.parseOutcome(0,
            listOf("NB_PENDING $ce", "NB_COMMITTED", "NB_FINISHED"), emptyList()))
    }

    @Test
    fun `cleanup warnings and rollback paths are independent on commit`() {
        val out = listOf("NB_PENDING $ce", "NB_PENDING $de", "NB_COMMITTED", "NB_CLEANUP $ce",
            "NB_BACKUP $de", "NB_FINISHED")
        assertEquals(Outcome.Committed(backups = listOf(de), cleanup = listOf(ce)),
            CloneAppAction.parseOutcome(0, out, listOf("rmdir failed")))
    }

    @Test
    fun `failure preserves diagnostics and incomplete rollback exposes every path`() {
        val err = listOf("copy failed", "destination changed")
        assertEquals(Outcome.Failed(err.joinToString("\n")), CloneAppAction.parseOutcome(1, emptyList(), err))
        assertEquals(Outcome.RecoveryRequired(listOf(ce, de), err.joinToString("\n")),
            CloneAppAction.parseOutcome(1, listOf("NB_PENDING $ce", "NB_PENDING $de", "NB_RECOVERY $ce",
                "NB_RECOVERY $de", "NB_FINISHED"), err))
    }

    @Test
    fun `signal and lost shell statuses require recovery unlike ordinary failures`() {
        fun parse(code: Int) = CloneAppAction.parseOutcome(code, emptyList(), emptyList())
        for (code in listOf(137, -1, 126)) {
            assertTrue(parse(code) is Outcome.RecoveryRequired, "Exit $code")
        }
        assertEquals(Outcome.Failed("Exit 125"), parse(125))
    }

    @Test
    fun `missing or conflicting commit evidence requires inspection instead of continuing`() {
        for (out in listOf(emptyList(), listOf("pm: NB_COMMITTED"), listOf("NB_COMMITTED "),
            listOf("NB_COMMITTED"), listOf("NB_COMMITTED", "NB_FINISHED"),
            listOf("NB_PENDING $ce", "NB_COMMITTED", "NB_BACKUP $de", "NB_FINISHED"),
            listOf("NB_PENDING $ce", "NB_BACKUP $ce", "NB_COMMITTED", "NB_FINISHED"),
            listOf("NB_PENDING $ce", "NB_COMMITTED", "NB_FINISHED", "NB_BACKUP $ce"),
            listOf("NB_PENDING $ce", "NB_COMMITTED", "NB_BACKUP $ce", "NB_CLEANUP $ce", "NB_FINISHED"),
            listOf("NB_COMMITTED", "NB_COMMITTED"), listOf("NB_COMMITTED", "NB_RECOVERY $ce"),
            listOf("NB_COMMITTED", "NB_BACKUP relative"))) {
            assertTrue(CloneAppAction.parseOutcome(0, out, emptyList()) is Outcome.RecoveryRequired, out.toString())
        }
        val partial = CloneAppAction.parseOutcome(1, listOf("NB_COMMITTED", "NB_BACKUP $ce"), emptyList())
        assertEquals(listOf(ce), (partial as Outcome.RecoveryRequired).paths)
    }

    @Test
    fun `interruption during publication preserves pending paths until cleanup finishes`() {
        val pending = listOf("NB_PENDING $ce", "NB_PENDING $de")
        for (code in listOf(1, 137, -1)) {
            assertEquals(Outcome.RecoveryRequired(listOf(ce, de), null),
                CloneAppAction.parseOutcome(code, pending, emptyList()))
        }
        val committed = pending + listOf("NB_COMMITTED", "NB_BACKUP $ce")
        assertEquals(Outcome.RecoveryRequired(listOf(ce, de), null),
            CloneAppAction.parseOutcome(0, committed, emptyList()))
        assertEquals(Outcome.Committed(backups = listOf(ce)),
            CloneAppAction.parseOutcome(0, committed + "NB_FINISHED", emptyList()))
        assertEquals(Outcome.RecoveryRequired(listOf(de), null),
            CloneAppAction.parseOutcome(1, pending + listOf("NB_RECOVERY $de", "NB_FINISHED"), emptyList()))
        assertEquals(Outcome.Failed("Exit 1"),
            CloneAppAction.parseOutcome(1, pending + "NB_FINISHED", emptyList()))
    }

    @Test
    fun `only an unambiguous preview can authorize the corresponding action`() {
        assertEquals(Operation.INSTALL, CloneAppAction.parsePreview(listOf("install 0"))?.operation)
        assertEquals(Operation.REPLACE, CloneAppAction.parsePreview(listOf("replace\t1073741823"))?.operation)
        assertNull(CloneAppAction.parsePreview(emptyList()))
        assertNull(CloneAppAction.parsePreview(listOf("install 0", "replace 1")))
        for (bad in listOf("install none 0 0", "replace apk 0 0", "other 1", "install", "replace 1 2",
            "replace -1", "install +1", "install 1073741824", "replace 99999999999999999999")) {
            assertNull(CloneAppAction.parsePreview(listOf(bad)), bad)
        }
    }

    @Test
    fun `preview sizes are KiB and replacement is destructive even for residual data`() {
        val install = checkNotNull(CloneAppAction.parsePreview(listOf("install 123")))
        assertEquals(123L, install.copyKiB)
        assertFalse(install.overwrites)
        assertEquals("--install", install.operation.argument)
        val replace = checkNotNull(CloneAppAction.parsePreview(listOf("replace 0")))
        assertTrue(replace.overwrites)
        assertEquals("--replace", replace.operation.argument)
    }

    @Test
    fun `only successful unambiguous KiB df for data supplies free bytes`() {
        val header = "Filesystem 1024-blocks Used Available Capacity Mounted on"
        val row = "/dev/block/dm-1   2000  1500  500  75%  /data"
        fun parse(vararg lines: String) = CloneAppAction.parseFreeBytes(true, lines.toList())
        assertEquals(500L * 1024, parse(header, row))
        assertEquals(0L, parse(header, row.replace(" 500 ", " 0 ")))
        assertNull(CloneAppAction.parseFreeBytes(false, listOf(header, row)))
        assertNull(parse())
        assertNull(parse(header))
        assertNull(parse(header, row, row))
        assertNull(parse(header.replace("1024", "512"), row))
        for (bad in listOf("a b c 42", row.replace("/data", "/cache"), "$row extra",
            row.replace("75%", "?"), row.replace("1500", "oops"), row.replace("2000", "10"))) {
            assertNull(parse(header, bad), bad)
        }
        for (value in listOf("", "-1", "+1", "0.5", "abc", "9007199254740992", "999999999999999999999")) {
            assertNull(parse(header, "/dev/test 9999999999999999 0 $value 0% /data"), value)
        }
    }

    @Test
    fun `df accepts only canonical bounded quantities and a consistent nonzero total`() {
        fun parse(fields: String) = CloneAppAction.parseFreeBytes(true, listOf(
            "Filesystem 1K-blocks Used Available Use% Mounted on", "/dev/block/dm-1 $fields /data",
        ))
        assertEquals(9_007_199_254_740_991L * 1024, parse("9007199254740991 0 9007199254740991 0%"))
        assertEquals(0L, parse("9999999999999999 9999999999999999 0 100%"))
        for (bad in listOf(
            "0 0 0 0%", "01 0 1 0%", "1 00 1 0%", "1 1 00 100%", "1 0 1 00%", "1 1 0 101%",
            "10000000000000000 0 1 0%", "9999999999999999 0 9007199254740992 0%",
            "9999999999999999 9999999999999999 1 100%", "5 4 2 80%",
        )) assertNull(parse(bad), bad)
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
