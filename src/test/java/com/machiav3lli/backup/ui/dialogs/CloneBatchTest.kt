package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction.Item
import com.machiav3lli.backup.manager.actions.CloneAppAction.Operation
import com.machiav3lli.backup.manager.actions.CloneAppAction.Outcome
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CloneBatchTest {
    private val route = CloneProfiles.Resolved(CloneProfiles(10, 0), "Work", "Owner")
    private val items = listOf("a", "b", "c").mapIndexed { index, pkg ->
        Item(pkg, 10001 + index, pkg, Preview(Operation.INSTALL, 1))
    }
    private val events = mutableListOf<String>()
    private val inventory = items.associate { it.pkg to it.appId }
    private val skipped = mapOf("missing" to CloneBatch.Skip.UNAVAILABLE)
    private val review = CloneState.Review(route, items, skipped)

    @Test
    fun `stop peers are restricted to confirmed packages with the same app ID`() {
        val suite = listOf("com.termux", "com.termux.widget", "com.termux.tasker", "com.termux.boot", "com.termux.api")
            .map { items.first().copy(pkg = it) }
        val request = review.copy(items = suite + items.last())
        for (item in suite) {
            assertEquals(suite.map { it.pkg } - item.pkg, request.stopPeers(item))
        }
        assertTrue(request.stopPeers(items.last()).isEmpty())
        assertTrue(request.copy(items = suite.take(1)).stopPeers(suite.first()).isEmpty())
    }

    private fun execute(
        request: CloneState.Review = review,
        current: CloneProfiles.Resolved? = route,
        apps: Map<String, Int> = inventory,
        preview: (Item) -> Preview = { it.preview },
        run: (Item) -> Outcome = { Outcome.Committed() },
    ) = runBlocking {
        CloneBatch.execute(request,
            currentRoute = { current },
            sourceApps = { apps },
            preview = { events += "preview ${it.pkg}"; preview(it) },
            transfer = { events += "run ${it.pkg}"; run(it) },
        )
    }

    @Test
    fun `clean results retain the app name and the operation that actually ran`() {
        for (operation in Operation.entries) {
            val app = items.first().copy(label = "Notes", preview = Preview(operation, null))
            val request = review.copy(items = listOf(app), skipped = emptyMap(), overwriteAccepted = true)
            val report = execute(request)
            assertTrue(report.complete)
            assertEquals(app, report.items.getValue("a"))
            assertEquals("Notes (a)", app.qualifiedLabel)
        }
        val batch = execute(review.copy(skipped = emptyMap()))
        assertTrue(batch.complete)
        assertEquals(items, batch.items.values.toList())
        assertEquals("a", batch.items.getValue("a").qualifiedLabel)
    }

    @Test
    fun `a skip warning failure or recovery never gets the clean success heading`() {
        val all = review.copy(skipped = emptyMap())
        assertEquals(false, execute().complete)
        assertEquals(false, execute(all, current = null).complete)
        for (other in listOf(Outcome.Committed(listOf("/data/work")), Outcome.Failed("error"),
            Outcome.RecoveryRequired(listOf("/data/work"), null))) {
            val report = execute(all) { if (it.pkg == "b") other else Outcome.Committed() }
            assertEquals(false, report.complete)
            assertEquals(other, report.outcomes["b"])
        }
    }

    @Test
    fun `open is offered for committed clones only even in partial batches`() {
        val single = execute(review.copy(items = items.take(1), skipped = emptyMap()))
        assertEquals(items.first(), single.clonedApp("a"))
        for (stop in listOf(Outcome.Failed("failed"), Outcome.RecoveryRequired(emptyList(), null))) {
            val report = execute { if (it.pkg == "a") Outcome.Committed(listOf("/data/work")) else stop }
            assertEquals(items.first(), report.clonedApp("a"))
            assertNull(report.clonedApp("b"))
            assertNull(report.clonedApp("c"))
            assertNull(report.clonedApp("missing"))
        }
        assertNull(execute(current = null).clonedApp("a"))
    }

    @Test
    fun `missing size estimate never blocks an install batch`() {
        val request = review.copy(items = items.map { it.copy(preview = it.preview.copy(copyKiB = null)) })
        assertNull(request.plan.required)
        val report = execute(request)
        assertEquals(inventory.mapValues { Outcome.Committed() }, report.outcomes)
    }

    @Test
    fun `recheck every operation before running in order without a storage query`() {
        val report = execute(preview = { it.preview.copy(copyKiB = null) })
        assertEquals(listOf("preview a", "preview b", "preview c", "run a", "run b", "run c"), events)
        assertEquals(inventory.mapValues { Outcome.Committed() }, report.outcomes)
        assertEquals(skipped, report.skipped)
        assertNull(report.problem)
        assertTrue(report.unattempted.isEmpty())
    }

    @Test
    fun `acceptance for one replacement does not cover operation changes on another app`() {
        val replacements = items.map { if (it.pkg == "a") it.copy(preview = Preview(Operation.REPLACE, 1)) else it }
        val request = review.copy(items = replacements)
        assertTrue(execute(request).outcomes.isEmpty())
        assertTrue(events.isEmpty())
        val approved = request.copy(overwriteAccepted = true)
        for (changed in listOf("a", "c")) {
            val result = execute(approved, preview = {
                if (it.pkg != changed) it.preview else Preview(if (it.preview.overwrites) Operation.INSTALL else Operation.REPLACE, 1)
            })
            assertEquals(changed, result.failed)
            assertEquals(CloneBatch.Problem.OPERATION, result.problem)
            assertTrue(events.none { it.startsWith("run") })
        }
        assertEquals(listOf("a", "b", "c"), execute(approved).outcomes.keys.toList())
    }

    @Test
    fun `changed profile or missing or changed source identity blocks all transfers`() {
        assertEquals(CloneBatch.Problem.ROUTE, execute(current = route.copy(from = "New")).problem)
        for (apps in listOf(inventory - "b", inventory + ("b" to 12345))) {
            val report = execute(apps = apps)
            assertEquals("b", report.failed)
            assertEquals(CloneBatch.Problem.IDENTITY, report.problem)
            assertEquals(listOf("a", "c"), report.unattempted)
        }
        assertTrue(events.none { it.startsWith("run") })
    }

    @Test
    fun `later preflight failure accounts for earlier previews as unattempted`() {
        val result = execute(preview = { if (it.pkg == "b") error("locked") else it.preview })
        assertEquals("b", result.failed)
        assertEquals("locked", result.detail)
        assertEquals(CloneBatch.Problem.PREFLIGHT, result.problem)
        assertEquals(listOf("a", "c"), result.unattempted)
        assertEquals(skipped, result.skipped)
        assertTrue(result.outcomes.isEmpty())
        assertTrue(events.none { it.startsWith("run") })
    }

    @Test
    fun `continue after cleanup warnings and report paths per app`() {
        val first = Outcome.Committed(cleanup = listOf("/data/other"))
        val second = Outcome.Committed(cleanup = listOf("/data/work"))
        val result = execute {
            when (it.pkg) {
                "a" -> first
                "b" -> second
                else -> Outcome.Committed()
            }
        }
        assertEquals(mapOf("a" to first, "b" to second, "c" to Outcome.Committed()), result.outcomes)
        assertTrue(result.unattempted.isEmpty())
        assertNull(result.problem)
    }

    @Test
    fun `failure or manual recovery stops after earlier commit with warning`() {
        val first = Outcome.Committed(cleanup = listOf("/data/work"))
        val recovery = Outcome.RecoveryRequired(listOf("/data/one", "/data/two"), "rollback incomplete")
        for (stop in listOf(Outcome.Failed("copy failed"), recovery)) {
            events.clear()
            val result = execute { if (it.pkg == "a") first else stop }
            assertEquals(mapOf("a" to first, "b" to stop), result.outcomes)
            assertEquals(listOf("c"), result.unattempted)
            assertEquals(skipped, result.skipped)
            assertEquals("run b", events.last())
        }
    }

    @Test
    fun `exception before script invocation is a transfer failure`() {
        val result = execute { if (it.pkg == "b") error("copy failed") else Outcome.Committed() }
        assertEquals(mapOf("a" to Outcome.Committed(), "b" to Outcome.Failed("copy failed")), result.outcomes)
        assertEquals(listOf("c"), result.unattempted)
        assertEquals(skipped, result.skipped)
        assertEquals("run b", events.last())
    }

    @Test
    fun `cancellation is not converted to a transfer failure`() {
        assertThrows(CancellationException::class.java) { execute(run = { throw CancellationException() }) }
    }
}
