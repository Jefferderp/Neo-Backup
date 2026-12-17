package com.machiav3lli.backup.ui.dialogs

import com.machiav3lli.backup.data.preferences.CloneProfiles.Resolved
import com.machiav3lli.backup.manager.actions.CloneAppAction.Item
import com.machiav3lli.backup.manager.actions.CloneAppAction.Outcome
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object CloneBatch {
    enum class Skip { INELIGIBLE, UNAVAILABLE }
    enum class Problem { ROUTE, IDENTITY, OPERATION, PREFLIGHT, STORAGE, NOT_CONFIRMED }

    data class Report(
        val route: Resolved,
        val outcomes: Map<String, Outcome>,
        val failed: String?,
        val unattempted: List<String>,
        val skipped: Map<String, Skip>,
        val problem: Problem?,
        val detail: String? = null,
        val storage: CloneBatchPlanner.Plan? = null,
    ) : CloneState

    data class Candidate(val pkg: String, val label: String = pkg, val eligible: Boolean = true)

    fun targets(pressed: Candidate?, selection: Set<String>, catalog: Map<String, Candidate>): List<Candidate> {
        if (pressed != null) return listOfNotNull(pressed.takeIf { it.eligible })
        return selection.map { catalog[it] ?: Candidate(it, eligible = false) }
    }

    suspend fun prepare(
        route: Resolved,
        candidates: List<Candidate>,
        inventory: Map<String, Int>,
        preview: suspend (String, Int) -> Preview,
        freeBytes: suspend () -> Long?,
    ): CloneState {
        val skipped = linkedMapOf<String, Skip>()
        val ready = candidates.distinctBy { it.pkg }.filter { app ->
            when {
                !app.eligible -> skipped[app.pkg] = Skip.INELIGIBLE
                app.pkg !in inventory -> skipped[app.pkg] = Skip.UNAVAILABLE
                else -> return@filter true
            }
            false
        }
        if (ready.isEmpty()) return Report(route, emptyMap(), null, emptyList(), skipped, null)
        var active: String? = null
        return try {
            val items = ready.map { app ->
                active = app.pkg
                val id = inventory.getValue(app.pkg)
                Item(app.pkg, id, app.label, preview(app.pkg, id))
            }
            active = null
            CloneState.Review(route, items, skipped, freeBytes())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Report(route, emptyMap(), active, ready.map { it.pkg }.filterNot { it == active },
                skipped, Problem.PREFLIGHT, e.message)
        }
    }

    // Serialize the entire confirmed run, not just individual invocations of the script.
    private val batchLock = Mutex()

    suspend fun execute(
        request: CloneState.Review,
        currentRoute: suspend () -> Resolved?,
        sourceApps: suspend () -> Map<String, Int>,
        preview: suspend (Item) -> Preview,
        freeBytes: suspend () -> Long?,
        transfer: suspend (Item) -> Outcome,
    ): Report = batchLock.withLock {
        val outcomes = linkedMapOf<String, Outcome>()
        var active: String? = null
        fun report(problem: Problem?, detail: String? = null, storage: CloneBatchPlanner.Plan? = null) = Report(
            request.route, outcomes, active,
            request.items.drop(outcomes.size).map { it.pkg }.filterNot { it == active },
            request.skipped, problem, detail, storage,
        )

        if (!request.plan.canRun(request.overwriteAccepted)) return report(Problem.NOT_CONFIRMED)
        try {
            if (currentRoute() != request.route) return report(Problem.ROUTE)
            val inventory = sourceApps()
            val fresh = linkedMapOf<String, Preview>()
            for (item in request.items) {
                active = item.pkg
                if (inventory[item.pkg] != item.appId) return report(Problem.IDENTITY)
                val checked = preview(item)
                if (checked.operation != item.preview.operation) return report(Problem.OPERATION)
                fresh[item.pkg] = checked
            }
            active = null
            if (currentRoute() != request.route) return report(Problem.ROUTE)
            val plan = CloneBatchPlanner.plan(fresh, freeBytes())
            if (plan.blocked != null) return report(Problem.STORAGE, storage = plan)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return report(Problem.PREFLIGHT, e.message)
        }

        for (item in request.items) {
            val outcome = try {
                transfer(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome.Failed(e.message)
            }
            outcomes[item.pkg] = outcome
            if (outcome !is Outcome.Committed) break
        }
        report(null)
    }
}
