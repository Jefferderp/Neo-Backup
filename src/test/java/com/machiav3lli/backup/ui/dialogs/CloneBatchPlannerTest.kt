package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneBatchPlannerTest {
    private fun preview(op: Operation, data: Long = 1_000, apk: Long = 0) = Preview(op, if (op == Operation.INSTALL) "none" else "apk", data, apk)

    private fun plan(previews: Map<String, Preview>, free: Long?, overwriteChoice: Boolean? = null) =
        CloneBatchPlanner.plan(previews, free, overwriteChoice)

    @Test
    fun `a single app that fits is scheduled without questions`() {
        val plan = plan(mapOf("a" to preview(Operation.INSTALL)), free = 20_000)
        assertEquals(listOf("a"), plan.ready)
        assertTrue(plan.questions.isEmpty())
        assertTrue(plan.skipped.isEmpty())
        assertNull(plan.blocked)
    }

    @Test
    fun `replacing is only ready when the user accepted the overwrite`() {
        val previews = mapOf("a" to preview(Operation.REPLACE))
        val asked = plan(previews, free = 20_000)
        assertNull(asked.ready)
        assertTrue(asked.questions.single().overwrites)
        assertEquals(listOf("a"), plan(previews, 20_000, overwriteChoice = true).ready)
        assertTrue(plan(previews, 20_000, overwriteChoice = false).skipped.containsKey("a"))
    }

    @Test
    fun `multiple apps are asked about together and cloned in order when accepted`() {
        val previews = linkedMapOf(
            "a" to preview(Operation.INSTALL),
            "b" to preview(Operation.REPLACE),
            "c" to preview(Operation.REPLACE),
        )
        val asked = plan(previews, free = Long.MAX_VALUE)
        assertEquals(listOf("b", "c"), asked.questions.single().packages)
        assertNull(asked.ready)
        val ok = plan(previews, Long.MAX_VALUE, overwriteChoice = true)
        assertEquals(listOf("a", "b", "c"), ok.ready)
        val no = plan(previews, Long.MAX_VALUE, overwriteChoice = false)
        assertEquals(listOf("a"), no.ready)
        assertEquals(setOf("b", "c"), no.skipped.keys)
        assertTrue(no.skipped.values.all { it.contains("replaced", ignoreCase = true) })
    }

    @Test
    fun `insufficient space blocks the whole batch instead of cloning partially`() {
        val previews = linkedMapOf(
            "a" to preview(Operation.INSTALL, data = 1_000, apk = 500),
            "b" to preview(Operation.INSTALL, data = 1_000, apk = 500),
        )
        // 2*(1000+1000) + 1000 apk = 5000
        val plan = plan(previews, free = 4_999)
        assertNull(plan.ready)
        assertTrue(plan.blocked!!.contains("4.9 KiB"), plan.blocked)
        assertTrue(plan.questions.isEmpty())
    }

    @Test
    fun `unknown free space never blocks`() {
        val previews = mapOf("a" to preview(Operation.INSTALL, data = Long.MAX_VALUE / 4))
        val plan = plan(previews, free = null)
        assertEquals(listOf("a"), plan.ready)
    }
}
