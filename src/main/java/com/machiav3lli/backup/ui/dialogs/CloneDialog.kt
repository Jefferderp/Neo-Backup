package com.machiav3lli.backup.ui.dialogs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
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
import com.machiav3lli.backup.manager.actions.CloneAppAction.Preview
import com.machiav3lli.backup.ui.pages.pref_cloneProfiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal sealed interface CloneState {
    data object Checking : CloneState
    data object InvalidProfiles : CloneState
    class Browse(val route: CloneProfiles.Resolved, val apps: Map<String, Int>) : CloneState

    /**
     * Previews are in. The user must still confirm the batch; [overwrites] lists the
     * apps whose destination data would be replaced and need an explicit "yes".
     */
    data class Review(
        val route: CloneProfiles.Resolved,
        val items: List<Item>,
        val overwrites: List<String>,
        val overwriteAccepted: Boolean = false,
        /** Whole-batch blocker (e.g. insufficient storage). Nothing runs while set. */
        val blocked: String? = null,
        /** Selected apps that are not installed in the source profile; never silently dropped. */
        val unavailable: List<String> = emptyList(),
    ) : CloneState

    class Running(val request: Review) : CloneState
    class Success(val request: Review) : CloneState
    class Failure(val message: String?) : CloneState
}

// Owned by HomePage, not by the transient popup or the app's lazy grid item.
internal class CloneViewModel : ViewModel() {
    var state by mutableStateOf<CloneState?>(null)
        private set
    private var lookup: Job? = null

    fun request(app: Package) {
        if (CloneAppAction.canClone(app)) load(listOf(app))
    }

    /** Batch entry point from the selection FAB. */
    fun requestBatch(apps: List<Package>) {
        val eligible = apps.filter { CloneAppAction.canClone(it) }
        if (eligible.isNotEmpty()) load(eligible)
    }

    fun browse() = load(null)

    private fun load(apps: List<Package>?) = checkRequest {
        val route = pref_cloneProfiles.readForClone().resolve(CloneAppAction.profiles())
            ?: return@checkRequest CloneState.InvalidProfiles
        if (apps == null) {
            CloneState.Browse(route, CloneAppAction.sourceApps(route.ids.source))
        } else {
            // One inventory read for the whole batch rather than one per app.
            val inventory = CloneAppAction.sourceApps(route.ids.source)
            val items = mutableListOf<Item>()
            val unavailable = mutableListOf<String>()
            for (app in apps) {
                val appId = inventory[app.packageName]
                if (appId == null) {
                    unavailable += app.packageName
                    continue
                }
                val label = if (app.packageLabel == app.packageName) app.packageName
                else "${app.packageLabel} (${app.packageName})"
                items += Item(app.packageName, appId, label, CloneAppAction.preview(app.packageName, route, appId))
            }
            if (items.isEmpty()) {
                CloneState.Failure(
                    "None of the selected apps are installed in ${route.from}: " +
                        unavailable.joinToString(", ")
                )
            } else {
                review(items, route, unavailable)
            }
        }
    }

    /** Single-app flow from the remote-profile browser. */
    fun select(pkg: String) {
        val browser = state as? CloneState.Browse ?: return
        val appId = browser.apps[pkg] ?: return
        state = null
        checkRequest {
            val preview = CloneAppAction.preview(pkg, browser.route, appId)
            review(listOf(Item(pkg, appId, pkg, preview)), browser.route)
        }
    }

    private suspend fun review(
        items: List<Item>,
        route: CloneProfiles.Resolved,
        unavailable: List<String> = emptyList(),
    ): CloneState {
        val plan = CloneBatchPlanner.plan(
            previews = items.associate { it.pkg to it.preview },
            free = CloneAppAction.destinationFreeBytes(),
        )
        return CloneState.Review(
            route = route,
            items = items,
            overwrites = plan.questions.singleOrNull()?.packages ?: emptyList(),
            blocked = plan.blocked,
            unavailable = unavailable,
        )
    }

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
        if (review.blocked == null && review.overwrites.isNotEmpty()) {
            state = review.copy(overwriteAccepted = true)
        }
    }

    fun confirm() {
        val request = state as? CloneState.Review ?: return
        if (request.blocked != null) return
        if (request.overwrites.isNotEmpty() && !request.overwriteAccepted) return
        state = CloneState.Running(request)
        viewModelScope.launch {
            state = try {
                // Never silently substitute either endpoint after confirmation.
                if (pref_cloneProfiles.readForClone() != request.route.ids) {
                    CloneState.InvalidProfiles
                } else {
                    runBatch(request)
                    CloneState.Success(request)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CloneState.Failure(e.message)
            }
        }
    }

    private suspend fun runBatch(request: CloneState.Review) {
        // One after another: the device-wide lock only serializes the script, and a
        // partial failure must leave the remaining apps untouched, not half-cloned.
        for (item in request.items) {
            CloneAppAction.run(item.pkg, request.route, item.appId, item.preview.operation)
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
    // Cancel pending lookups when leaving Home; dismiss() preserves running clones.
    LifecycleStartEffect(model) {
        onStopOrDispose { model.dismiss() }
    }
    val state = model.state ?: return
    when (state) {
        is CloneState.Review -> ReviewDialog(state, model)
        is CloneState.Browse -> SourceAppPicker(state, model::select, model::dismiss)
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
        is CloneState.Success -> successMessage(state.request)
        is CloneState.Failure -> stringResource(R.string.clone_error) + (state.message?.let { "\n$it" } ?: "")
        else -> ""
    }
    AlertDialog(
        onDismissRequest = model::dismiss,
        title = { Text(stringResource(R.string.clone_to_profile)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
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
private fun successMessage(request: CloneState.Review): String {
    val single = request.items.singleOrNull()
    return if (single != null) {
        stringResource(R.string.clone_success, single.label, request.route.from, request.route.to)
    } else {
        stringResource(R.string.clone_batch_success, request.items.size, request.route.from, request.route.to)
    }
}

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

                if (state.items.size > 1) {
                    spaceNeeded(state)?.let { need ->
                        Text(
                            stringResource(R.string.clone_batch_space, CloneBatchPlanner.formatBytes(need)),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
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

                if (state.unavailable.isNotEmpty()) {
                    Text(
                        stringResource(R.string.clone_batch_unavailable, state.unavailable.joinToString(", ")),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                state.blocked?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }

                if (state.blocked == null) {
                    // "Are you sure?" for anything that replaces destination data.
                    if (state.overwrites.isNotEmpty()) {
                        val names = state.items.filter { it.pkg in state.overwrites }.joinToString(", ") { it.label }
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
                }
            }
        },
        confirmButton = {
            when {
                state.blocked != null -> TextButton(onClick = model::dismiss) {
                    Text(stringResource(R.string.dialogOK))
                }
                // Asking first, running second: the primary button only ever does one.
                state.overwrites.isNotEmpty() && !state.overwriteAccepted -> TextButton(onClick = model::acceptOverwrites) {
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
private fun operationLabel(preview: Preview): String = stringResource(
    when (preview.operation) {
        CloneAppAction.Operation.INSTALL -> R.string.clone_install_short
        CloneAppAction.Operation.REPLACE -> R.string.clone_replace_short
    }
)

private fun spaceNeeded(state: CloneState.Review): Long? = runCatching {
    CloneAppAction.StorageNeed.sum(
        state.items.mapNotNull {
            CloneAppAction.StorageNeed.of(it.preview.bytesToCopy, it.preview.apkState, it.preview.apkBytes)
        }
    ).required
}.getOrNull()

@Composable
private fun SourceAppPicker(state: CloneState.Browse, select: (String) -> Unit, dismiss: () -> Unit) {
    // Do not persist Private Space's inventory in the local database or saved UI state.
    var query by remember { mutableStateOf("") }
    val matches = remember(state, query) {
        state.apps.keys.filter { it.contains(query.trim(), ignoreCase = true) }.sorted()
    }
    AlertDialog(
        onDismissRequest = dismiss,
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
                        TextButton(onClick = { select(pkg) }, modifier = Modifier.fillMaxWidth()) {
                            Text(pkg, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.dialogCancel)) }
        },
    )
}
