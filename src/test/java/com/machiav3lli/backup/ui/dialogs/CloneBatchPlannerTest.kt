package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import com.machiav3lli.backup.ui.dialogs.CloneBatchPlanner.Blocker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneBatchPlannerTest {
    private val install = Preview(Operation.INSTALL, 2)
    private val replace = Preview(Operation.REPLACE, 3)

    @Test
    fun `both operations charge two data copies in bytes with no APK charge`() {
        val previews = linkedMapOf("a" to install, "b" to replace)
        val exact = CloneBatchPlanner.plan(previews, free = 10_240)
        assertEquals(10_240L, exact.required)
        assertNull(exact.blocked)
        val short = CloneBatchPlanner.plan(previews, free = 10_239)
        assertEquals(Blocker.INSUFFICIENT, short.blocked)
        assertFalse(short.canRun(true))
    }

    @Test
    fun `all replacements require explicit approval before running`() {
        val previews = linkedMapOf("a" to install, "b" to replace, "c" to replace)
        val plan = CloneBatchPlanner.plan(previews, Long.MAX_VALUE)
        assertEquals(listOf("b", "c"), plan.overwrites)
        assertFalse(plan.canRun(false))
        assertTrue(plan.canRun(true))
        assertTrue(CloneBatchPlanner.plan(mapOf("a" to install), 4096).canRun(false))
    }

    @Test
    fun `unknown or negative space blocks even zero size and accepted replacements`() {
        val previews = mapOf("a" to replace.copy(copyKiB = 0))
        for (free in listOf(null, -1L)) {
            val plan = CloneBatchPlanner.plan(previews, free)
            assertEquals(Blocker.UNKNOWN_FREE, plan.blocked)
            assertFalse(plan.canRun(true))
        }
    }

    @Test
    fun `invalid sizes or overflow cannot authorize a batch`() {
        for (size in listOf(-1L, 1073741824L, Long.MAX_VALUE)) {
            val plan = CloneBatchPlanner.plan(mapOf("a" to install.copy(copyKiB = size)), Long.MAX_VALUE)
            assertEquals(Blocker.INVALID_SIZE, plan.blocked)
            assertFalse(plan.canRun(true))
        }
        assertNull(CloneBatchPlanner.requiredBytes(generateSequence { 1073741823L }.take(4_194_305)))
    }
}
