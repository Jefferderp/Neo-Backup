package com.machiav3lli.backup.ui.dialogs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewModelScope
import com.machiav3lli.backup.R
import com.machiav3lli.backup.data.entity.Package
import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction
import com.machiav3lli.backup.manager.actions.CloneAppAction.Item
import com.machiav3lli.backup.manager.actions.CloneAppAction.Outcome
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import com.machiav3lli.backup.ui.dialogs.CloneBatch.Candidate
import com.machiav3lli.backup.ui.pages.pref_cloneProfiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun Package.cloneCandidate() = Candidate(
    packageName, if (packageLabel == packageName) packageName else "$packageLabel ($packageName)",
    CloneAppAction.canClone(this),
)

internal sealed interface CloneState {
    data object Checking : CloneState
    data object InvalidProfiles : CloneState
    data class Browse(
        val route: CloneProfiles.Resolved,
        val apps: Map<String, Int>,
        val selected: Set<String> = emptySet(),
    ) : CloneState {
        fun matches(query: String) = apps.keys.filter { it.contains(query.trim(), ignoreCase = true) }.sorted()
        fun toggle(pkg: String) = when (pkg) {
            !in apps -> this
            in selected -> copy(selected = selected - pkg)
            else -> copy(selected = selected + pkg)
        }
        fun candidates() = selected.map { Candidate(it) }
    }

    data class Review(
        val route: CloneProfiles.Resolved,
        val items: List<Item>,
        val skipped: Map<String, CloneBatch.Skip>,
        val free: Long?,
        val overwriteAccepted: Boolean = false,
    ) : CloneState {
        val plan = CloneBatchPlanner.plan(items.associate { it.pkg to it.preview }, free)
    }

    class Running(val request: Review) : CloneState
    class Failure(val message: String?) : CloneState
}

// Owned by HomePage, not by the transient popup or the app's lazy grid item.
internal class CloneViewModel : ViewModel() {
    var state by mutableStateOf<CloneState?>(null)
        private set
    private var lookup: Job? = null

    fun request(app: Package) {
        if (CloneAppAction.canClone(app)) requestBatch(listOf(app.cloneCandidate()))
    }

    fun requestBatch(apps: List<Candidate>) = checkRequest {
        val route = pref_cloneProfiles.readForClone().resolve(CloneAppAction.profiles())
            ?: return@checkRequest CloneState.InvalidProfiles
        review(route, apps, CloneAppAction.sourceApps(route.ids.source))
    }

    fun browse() = checkRequest {
        val route = pref_cloneProfiles.readForClone().resolve(CloneAppAction.profiles())
            ?: return@checkRequest CloneState.InvalidProfiles
        CloneState.Browse(route, CloneAppAction.sourceApps(route.ids.source))
    }

    fun toggle(pkg: String) {
        val browser = state as? CloneState.Browse ?: return
        state = browser.toggle(pkg)
    }

    fun reviewSelected() {
        val browser = state as? CloneState.Browse ?: return
        if (browser.selected.isEmpty()) return
        state = null
        checkRequest { review(browser.route, browser.candidates(), browser.apps) }
    }

    private suspend fun review(route: CloneProfiles.Resolved, apps: List<Candidate>, inventory: Map<String, Int>) =
        CloneBatch.prepare(route, apps, inventory,
            preview = { pkg, id -> CloneAppAction.preview(pkg, route, id) },
            freeBytes = CloneAppAction::destinationFreeBytes,
        )

    private fun checkRequest(check: suspend () -> CloneState) {
        if (state != null) return
        state = CloneState.Checking
        lookup = viewModelScope.launch {
            state = try {
                check()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CloneState.Failure(e.message)
            }
        }
    }

    fun acceptOverwrites() {
        val review = state as? CloneState.Review ?: return
        if (review.plan.blocked == null && review.plan.overwrites.isNotEmpty()) {
            state = review.copy(overwriteAccepted = true)
        }
    }

    fun confirm() {
        val request = state as? CloneState.Review ?: return
        if (!request.plan.canRun(request.overwriteAccepted)) return
        state = CloneState.Running(request)
        viewModelScope.launch {
            val route = request.route
            state = CloneBatch.execute(
                request,
                currentRoute = { pref_cloneProfiles.readForClone().resolve(CloneAppAction.profiles()) },
                sourceApps = { CloneAppAction.sourceApps(route.ids.source) },
                preview = { CloneAppAction.preview(it.pkg, route, it.appId) },
                freeBytes = CloneAppAction::destinationFreeBytes,
                transfer = { CloneAppAction.run(it.pkg, route, it.appId, it.preview.operation) },
            )
        }
    }

    fun dismiss() {
        if (state is CloneState.Running) return
        lookup?.cancel()
        lookup = null
        state = null
    }
}

@Composable
internal fun CloneDialog(model: CloneViewModel) {
    // Cancel lookups and discard unconfirmed requests, but keep recovery paths until dismissed.
    LifecycleStartEffect(model) {
        onStopOrDispose { if (model.state !is CloneBatch.Report) model.dismiss() }
    }
    val state = model.state ?: return
    when (state) {
        is CloneState.Review -> ReviewDialog(state, model)
        is CloneState.Browse -> SourceAppPicker(state, model)
        else -> SimpleDialog(state, model)
    }
}

@Composable
private fun SimpleDialog(state: CloneState, model: CloneViewModel) {
    val message = when (state) {
        CloneState.Checking -> stringResource(R.string.loading_list)
        CloneState.InvalidProfiles -> stringResource(
            R.string.clone_choose_profiles,
            stringResource(R.string.prefs_user_short),
            stringResource(R.string.prefs_clone_profiles),
        )
        is CloneState.Running -> progressMessage(state.request)
        is CloneBatch.Report -> reportMessage(state)
        is CloneState.Failure -> stringResource(R.string.clone_error) + (state.message?.let { "\n$it" } ?: "")
        else -> ""
    }
    AlertDialog(
        onDismissRequest = model::dismiss,
        title = { Text(stringResource(R.string.clone_to_profile)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val announcement = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                if (state is CloneBatch.Report) {
                    SelectionContainer { Text(message, announcement) }
                } else {
                    Text(message, announcement)
                }
                if (state is CloneState.Running || state is CloneState.Checking) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            if (state !is CloneState.Running && state !is CloneState.Checking) {
                TextButton(onClick = model::dismiss) { Text(stringResource(R.string.dialogOK)) }
            }
        },
        dismissButton = {
            if (state is CloneState.Checking) {
                TextButton(onClick = model::dismiss) { Text(stringResource(R.string.dialogCancel)) }
            }
        },
    )
}

@Composable
private fun progressMessage(request: CloneState.Review): String {
    val single = request.items.singleOrNull()
    return if (single != null) {
        stringResource(R.string.clone_progress, single.label, request.route.from, request.route.to)
    } else {
        stringResource(R.string.clone_batch_progress, request.items.size, request.route.from, request.route.to)
    }
}

@Composable
private fun skippedMessage(skipped: Map<String, CloneBatch.Skip>): String = buildList {
    for (reason in CloneBatch.Skip.entries) {
        val names = skipped.filterValues { it == reason }.keys
        if (names.isNotEmpty()) {
            val id = when (reason) {
                CloneBatch.Skip.UNAVAILABLE -> R.string.clone_batch_unavailable
                CloneBatch.Skip.INELIGIBLE -> R.string.clone_batch_ineligible
            }
            add(stringResource(id, names.joinToString(", ")))
        }
    }
}.joinToString("\n")

@Composable
private fun reportMessage(report: CloneBatch.Report): String = buildList {
    add("${report.route.from} → ${report.route.to}")
    for ((pkg, outcome) in report.outcomes) {
        add(outcomeMessage(pkg, outcome))
    }
    val reason = when (report.problem) {
        CloneBatch.Problem.ROUTE -> stringResource(R.string.clone_route_changed)
        CloneBatch.Problem.IDENTITY -> stringResource(R.string.clone_identity_changed)
        CloneBatch.Problem.OPERATION -> stringResource(R.string.clone_operation_changed)
        CloneBatch.Problem.STORAGE -> blockerMessage(checkNotNull(report.storage))
        CloneBatch.Problem.NOT_CONFIRMED -> stringResource(R.string.clone_not_confirmed)
        CloneBatch.Problem.PREFLIGHT -> stringResource(R.string.clone_preflight_failed)
        null -> null
    }
    if (reason != null) {
        add(if (report.failed == null) reason else stringResource(R.string.clone_failed_app, report.failed, reason))
        report.detail?.takeIf { it.isNotBlank() }?.let { add(it) }
    }
    if (report.unattempted.isNotEmpty()) {
        add(stringResource(R.string.clone_unattempted, report.unattempted.joinToString(", ")))
    }
    if (report.skipped.isNotEmpty()) add(skippedMessage(report.skipped))
}.joinToString("\n\n")

@Composable
private fun outcomeMessage(pkg: String, outcome: Outcome): String = buildList {
    when (outcome) {
        is Outcome.Committed -> {
            val label = if (outcome.cleanup.isEmpty()) R.string.clone_committed else R.string.clone_cleanup_warning
            add(stringResource(label, pkg))
            if (outcome.backups.isNotEmpty()) {
                add(stringResource(R.string.clone_previous_data_kept))
                addAll(outcome.backups)
            }
            if (outcome.cleanup.isNotEmpty()) {
                add(stringResource(R.string.clone_cleanup_paths))
                addAll(outcome.cleanup)
            }
        }
        is Outcome.Failed -> {
            val detail = outcome.detail ?: stringResource(R.string.clone_error)
            add(stringResource(R.string.clone_failed_app, pkg, detail))
        }
        is Outcome.RecoveryRequired -> {
            add(stringResource(R.string.clone_recovery_required, pkg))
            addAll(outcome.paths)
            outcome.detail?.let { add(it) }
        }
    }
}.joinToString("\n")

@Composable
private fun ReviewDialog(state: CloneState.Review, model: CloneViewModel) {
    val single = state.items.singleOrNull()
    val title = if (single != null) stringResource(R.string.clone_to_profile)
    else stringResource(R.string.clone_batch_title, state.items.size)
    val intro = if (single != null) {
        stringResource(R.string.clone_confirm, single.label, state.route.from, state.route.to)
    } else {
        stringResource(R.string.clone_batch_confirm, state.route.from, state.route.to)
    }

    AlertDialog(
        onDismissRequest = model::dismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(intro, Modifier.semantics { liveRegion = LiveRegionMode.Polite })

                state.plan.required?.let { need ->
                    Text(
                        stringResource(R.string.clone_batch_space, CloneBatchPlanner.formatBytes(need)),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (state.items.size > 1) {
                    state.items.forEach { item ->
                        Text(
                            "• ${item.label} — ${operationLabel(item.preview)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else {
                    Text(
                        stringResource(
                            when (single!!.preview.operation) {
                                CloneAppAction.Operation.INSTALL -> R.string.clone_install_notice
                                CloneAppAction.Operation.REPLACE -> R.string.clone_replace_notice
                            },
                        ),
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }

                if (state.skipped.isNotEmpty()) {
                    Text(
                        skippedMessage(state.skipped),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                state.plan.blocked?.let {
                    Text(
                        blockerMessage(state.plan),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (state.plan.blocked == null) {
                    // "Are you sure?" for anything that replaces destination data.
                    if (state.plan.overwrites.isNotEmpty()) {
                        val names = state.items.filter { it.pkg in state.plan.overwrites }.joinToString(", ") { it.label }
                        Text(
                            stringResource(R.string.clone_batch_overwrite_warning, names, state.route.to),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        if (!state.overwriteAccepted) {
                            Text(
                                stringResource(R.string.clone_batch_overwrite_question),
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.clone_confirm_warning),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    Text(
                        stringResource(R.string.clone_retention_notice),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            when {
                state.plan.blocked != null -> TextButton(onClick = model::dismiss) {
                    Text(stringResource(R.string.dialogOK))
                }
                // Asking first, running second: the primary button only ever does one.
                state.plan.overwrites.isNotEmpty() && !state.overwriteAccepted -> TextButton(onClick = model::acceptOverwrites) {
                    Text(stringResource(R.string.clone_batch_overwrite_yes))
                }
                else -> TextButton(onClick = model::confirm) {
                    Text(pluralStringResource(R.plurals.clone_batch_go, state.items.size, state.items.size))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = model::dismiss) { Text(stringResource(R.string.dialogCancel)) }
        },
    )
}

@Composable
private fun blockerMessage(plan: CloneBatchPlanner.Plan): String = when (checkNotNull(plan.blocked)) {
    CloneBatchPlanner.Blocker.INVALID_SIZE -> stringResource(R.string.clone_size_invalid)
    CloneBatchPlanner.Blocker.UNKNOWN_FREE -> stringResource(R.string.clone_free_unknown)
    CloneBatchPlanner.Blocker.INSUFFICIENT -> stringResource(
        R.string.clone_space_insufficient,
        CloneBatchPlanner.formatBytes(checkNotNull(plan.required)),
        CloneBatchPlanner.formatBytes(checkNotNull(plan.free)),
    )
}

@Composable
private fun operationLabel(preview: Preview): String = stringResource(
    when (preview.operation) {
        CloneAppAction.Operation.INSTALL -> R.string.clone_install_short
        CloneAppAction.Operation.REPLACE -> R.string.clone_replace_short
    }
)

@Composable
private fun SourceAppPicker(state: CloneState.Browse, model: CloneViewModel) {
    // Do not persist Private Space's inventory in the local database or saved UI state.
    var query by remember { mutableStateOf("") }
    val matches = remember(state.apps, query) { state.matches(query) }
    AlertDialog(
        onDismissRequest = model::dismiss,
        title = { Text("${state.route.from} → ${state.route.to}") },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.searchHint)) },
                    singleLine = true,
                )
                if (matches.isEmpty()) Text(stringResource(R.string.clone_no_apps))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(matches, key = { it }) { pkg ->
                        val checked = pkg in state.selected
                        Row(
                            Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) { model.toggle(pkg) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            Text(pkg, Modifier.padding(12.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            val count = state.selected.size
            TextButton(onClick = model::reviewSelected, enabled = count > 0) {
                Text(pluralStringResource(R.plurals.clone_review_selected, count, count))
            }
        },
        dismissButton = {
            TextButton(onClick = model::dismiss) { Text(stringResource(R.string.dialogCancel)) }
        },
    )
}
