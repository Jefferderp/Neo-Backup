package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneBatchPlannerTest {
    private val install = Preview(Operation.INSTALL, 2)
    private val replace = Preview(Operation.REPLACE, 3)

    @Test
    fun `estimate includes two data copies and no shared APK charge`() {
        val previews = linkedMapOf("a" to install, "b" to replace)
        assertEquals(10_240L, CloneBatchPlanner.plan(previews).required)
    }

    @Test
    fun `all replacements require explicit approval before running`() {
        val previews = linkedMapOf("a" to install, "b" to replace, "c" to replace)
        val plan = CloneBatchPlanner.plan(previews)
        assertEquals(listOf("b", "c"), plan.overwrites)
        assertFalse(plan.canRun(false))
        assertTrue(plan.canRun(true))
        assertTrue(CloneBatchPlanner.plan(mapOf("a" to install)).canRun(false))
    }

    @Test
    fun `unknown estimate hides the total without waiving overwrite consent`() {
        val previews = mapOf("a" to install, "b" to replace.copy(copyKiB = null))
        val plan = CloneBatchPlanner.plan(previews)
        assertNull(plan.required)
        assertFalse(plan.canRun(false))
        assertTrue(plan.canRun(true))
    }

    @Test
    fun `invalid sizes or overflow do not display a misleading estimate`() {
        for (size in listOf(-1L, 1073741824L, Long.MAX_VALUE)) {
            assertNull(CloneBatchPlanner.plan(mapOf("a" to install.copy(copyKiB = size))).required)
        }
        assertNull(CloneBatchPlanner.requiredBytes(generateSequence { 1073741823L }.take(4_194_305)))
    }
}
