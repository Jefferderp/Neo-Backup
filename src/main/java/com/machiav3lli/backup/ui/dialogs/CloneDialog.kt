package com.machiav3lli.backup.ui.dialogs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.viewModelScope
import com.machiav3lli.backup.R
import com.machiav3lli.backup.data.entity.Package
import com.machiav3lli.backup.data.preferences.CloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction
import com.machiav3lli.backup.ui.pages.pref_cloneProfiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal sealed interface CloneState {
    data object Checking : CloneState
    data object InvalidProfiles : CloneState
    class Browse(val route: CloneProfiles.Resolved, val apps: Map<String, Int>) : CloneState
    class Confirm(
        val route: CloneProfiles.Resolved,
        val pkg: String,
        val appId: Int,
        val label: String,
        val operation: CloneAppAction.Operation,
    ) : CloneState
    class Running(val request: Confirm) : CloneState
    class Success(val request: Confirm) : CloneState
    class Failure(val message: String?) : CloneState
}

// Owned by HomePage, not by the transient popup or the app's lazy grid item.
internal class CloneViewModel : ViewModel() {
    var state by mutableStateOf<CloneState?>(null)
        private set
    private var lookup: Job? = null

    fun request(app: Package) {
        if (CloneAppAction.canClone(app)) load(app)
    }

    fun browse() = load(null)

    private fun load(app: Package?) = checkRequest {
        val route = pref_cloneProfiles.readForClone().resolve(CloneAppAction.profiles())
            ?: return@checkRequest CloneState.InvalidProfiles
        if (app == null) {
            CloneState.Browse(route, CloneAppAction.sourceApps(route.ids.source))
        } else {
            val pkg = app.packageName
            val appId = checkNotNull(CloneAppAction.sourceApps(route.ids.source, pkg)[pkg]) {
                "$pkg is not available in ${route.from}"
            }
            val label = if (app.packageLabel == pkg) pkg else "${app.packageLabel} ($pkg)"
            preview(route, pkg, appId, label)
        }
    }

    private suspend fun preview(route: CloneProfiles.Resolved, pkg: String, appId: Int, label: String) =
        CloneState.Confirm(route, pkg, appId, label, CloneAppAction.preview(pkg, route, appId))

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

    fun select(pkg: String) {
        val browser = state as? CloneState.Browse ?: return
        val appId = browser.apps[pkg] ?: return
        state = null
        checkRequest { preview(browser.route, pkg, appId, pkg) }
    }

    fun confirm() {
        val request = state as? CloneState.Confirm ?: return
        state = CloneState.Running(request)
        viewModelScope.launch {
            state = try {
                // Never silently substitute either endpoint after confirmation.
                if (pref_cloneProfiles.readForClone() != request.route.ids) {
                    CloneState.InvalidProfiles
                } else {
                    CloneAppAction.run(request.pkg, request.route, request.appId, request.operation)
                    CloneState.Success(request)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CloneState.Failure(e.message)
            }
        }
    }

    fun dismiss() {
        if (state is CloneState.Running) return
        lookup?.cancel()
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
    val message = when (state) {
        CloneState.Checking -> stringResource(R.string.loading_list)
        CloneState.InvalidProfiles -> stringResource(
            R.string.clone_choose_profiles,
            stringResource(R.string.prefs_user_short),
            stringResource(R.string.prefs_clone_profiles),
        )
        is CloneState.Confirm -> state.message(R.string.clone_confirm) + "\n\n" + stringResource(
            when (state.operation) {
                CloneAppAction.Operation.INSTALL -> R.string.clone_install_notice
                CloneAppAction.Operation.REPLACE -> R.string.clone_replace_notice
            },
        )
        is CloneState.Running -> state.request.message(R.string.clone_progress)
        is CloneState.Success -> state.request.message(R.string.clone_success)
        is CloneState.Failure -> stringResource(R.string.clone_error) + (state.message?.let { "\n$it" } ?: "")
        is CloneState.Browse -> {
            SourceAppPicker(state, model::select, model::dismiss)
            return
        }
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
            if (state is CloneState.Confirm) {
                val action = when (state.operation) {
                    CloneAppAction.Operation.INSTALL -> R.string.clone_install_button
                    CloneAppAction.Operation.REPLACE -> R.string.clone_replace_button
                }
                TextButton(onClick = model::confirm) { Text(stringResource(action)) }
            } else if (state !is CloneState.Running && state !is CloneState.Checking) {
                TextButton(onClick = model::dismiss) { Text(stringResource(R.string.dialogOK)) }
            }
        },
        dismissButton = {
            if (state is CloneState.Confirm || state is CloneState.Checking) {
                TextButton(onClick = model::dismiss) { Text(stringResource(R.string.dialogCancel)) }
            }
        },
    )
}

@Composable
private fun CloneState.Confirm.message(id: Int) = stringResource(id, label, route.from, route.to)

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
