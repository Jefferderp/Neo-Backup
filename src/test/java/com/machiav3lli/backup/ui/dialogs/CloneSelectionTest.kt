package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import com.machiav3lli.backup.ui.dialogs.CloneBatch.Candidate
import com.machiav3lli.backup.ui.dialogs.CloneBatch.Skip
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneSelectionTest {
    private val route = CloneProfiles.Resolved(CloneProfiles(12, 10), "Private", "Work")
    private val apps = mapOf("a" to 10001, "b" to 10002, "neo" to 10003)
    private val neo = Candidate("neo", "Neo Backup", eligible = false)
    private val catalog = listOf(Candidate("a"), Candidate("b"), neo, Candidate("missing")).associateBy { it.pkg }
    private val selection = linkedSetOf("b", "neo", "missing", "a", "stale")
    private val previews = mutableListOf<String>()

    private fun prepare(candidates: List<Candidate>, fail: String? = null) = runBlocking {
        CloneBatch.prepare(route, candidates, apps, preview = { pkg, id ->
            previews += pkg
            assertEquals(apps[pkg], id)
            if (pkg == fail) error("unreadable")
            Preview(if (pkg == "a") Operation.REPLACE else Operation.INSTALL, 2)
        }, freeBytes = { 8192 })
    }

    @Test
    fun `long pressing Neo Backup never falls back to a selected app`() {
        assertTrue(CloneBatch.targets(neo, setOf("a"), catalog).isEmpty())
        assertTrue(CloneBatch.targets(neo, selection, catalog).isEmpty())
        assertEquals(listOf(Candidate("b")), CloneBatch.targets(Candidate("b"), selection, catalog))
    }

    @Test
    fun `FAB selection includes all hidden packages and accounts for stale ineligible and missing entries`() {
        val candidates = CloneBatch.targets(null, selection, catalog)
        assertEquals(selection.toList(), candidates.map { it.pkg })
        val review = prepare(candidates) as CloneState.Review
        assertEquals(listOf("b", "a"), previews)
        assertEquals(previews, review.items.map { it.pkg })
        assertEquals(mapOf("neo" to Skip.INELIGIBLE, "missing" to Skip.UNAVAILABLE, "stale" to Skip.INELIGIBLE), review.skipped)
        assertEquals(listOf("a"), review.plan.overwrites)
    }

    @Test
    fun `all skipped selection reports why without a preview or confirmation`() {
        val result = prepare(listOf(neo, Candidate("missing"))) as CloneBatch.Report
        assertEquals(mapOf("neo" to Skip.INELIGIBLE, "missing" to Skip.UNAVAILABLE), result.skipped)
        assertTrue(previews.isEmpty())
    }

    @Test
    fun `initial preview failure retains even the skips after the failed package`() {
        val result = prepare(CloneBatch.targets(null, selection, catalog), fail = "b") as CloneBatch.Report
        assertEquals("b", result.failed)
        assertEquals("unreadable", result.detail)
        assertEquals(listOf("a"), result.unattempted)
        assertEquals(setOf("neo", "missing", "stale"), result.skipped.keys)
        assertEquals(listOf("b"), previews)
    }

    @Test
    fun `remote picks persist across queries and enter the same ordered overwrite review`() {
        val browser = CloneState.Browse(route, apps - "neo")
        val first = browser.toggle("b")
        assertEquals(listOf("a"), first.matches(" A "))
        val both = first.toggle("a").toggle("unknown")
        assertEquals(setOf("a"), both.toggle("b").selected)
        assertTrue(browser.selected.isEmpty())
        val review = prepare(both.candidates()) as CloneState.Review
        assertEquals(listOf("b", "a"), review.items.map { it.pkg })
        assertEquals(listOf("a"), review.plan.overwrites)
        assertEquals(8192L, review.plan.required)
    }
}
