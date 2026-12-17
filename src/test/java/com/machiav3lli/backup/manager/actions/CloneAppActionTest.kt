package com.machiav3lli.backup.manager.actions

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CloneAppActionTest {
    @Test
    fun `targets exclude source even when running in a secondary profile`() {
        val users = listOf(
            "Users:",
            "\tUserInfo{0:Owner:13} running",
            "\tUserInfo{10:Work: space:30} running",
            "\tUserInfo{11:Work:30}",
            "\tUserInfo{invalid:Unknown:20}",
        )
        assertEquals(mapOf(0 to "Owner (0)", 11 to "Work (11)"), CloneAppAction.parseTargets(users, 10))
        assertEquals("Work: space (10)", CloneAppAction.parseTargets(users, 0)[10])
    }
}
