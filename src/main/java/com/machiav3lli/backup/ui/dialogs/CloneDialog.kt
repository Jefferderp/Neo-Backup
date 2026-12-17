package com.machiav3lli.backup.ui.dialogs

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.machiav3lli.backup.R
import com.machiav3lli.backup.data.entity.Package
import com.machiav3lli.backup.manager.actions.CloneAppAction
import com.machiav3lli.backup.ui.pages.pref_cloneTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal sealed interface CloneState {
    data object Checking : CloneState
    data object NoTarget : CloneState
    class Confirm(val app: Package, val target: Int, val label: String) : CloneState
    class Running(val request: Confirm) : CloneState
    class Success(val request: Confirm) : CloneState
    class Failure(val message: String?, val loading: Boolean = false) : CloneState
}

// Owned by HomePage, not by the transient popup or the app's lazy grid item.
internal class CloneViewModel : ViewModel() {
    var state by mutableStateOf<CloneState?>(null)
        private set
    private var lookup: Job? = null

    fun request(app: Package) {
        if (state != null || !CloneAppAction.canClone(app)) return
        state = CloneState.Checking
        lookup = viewModelScope.launch {
            state = try {
                val target = pref_cloneTarget.flow().first()
                val label = if (target >= 0) CloneAppAction.targets()[target] else null
                if (label == null) CloneState.NoTarget else CloneState.Confirm(app, target, label)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CloneState.Failure(e.message, loading = true)
            }
        }
    }

    fun confirm() {
        val request = state as? CloneState.Confirm ?: return
        state = CloneState.Running(request)
        viewModelScope.launch {
            state = try {
                // Never silently substitute a changed destination after confirmation.
                if (pref_cloneTarget.flow().first() != request.target ||
                    CloneAppAction.targets()[request.target] != request.label
                ) {
                    CloneState.NoTarget
                } else {
                    CloneAppAction.run(request.app, request.target)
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
    val state = model.state ?: return
    val message = when (state) {
        CloneState.Checking -> stringResource(R.string.loading_list)
        CloneState.NoTarget -> stringResource(
            R.string.clone_choose_target,
            stringResource(R.string.prefs_user_short),
            stringResource(R.string.prefs_clone_target),
        )
        is CloneState.Confirm -> stringResource(
            R.string.clone_confirm, state.app.packageLabel, state.app.packageName, state.label
        )
        is CloneState.Running -> stringResource(
            R.string.clone_progress, state.request.app.packageLabel, state.request.label
        )
        is CloneState.Success -> stringResource(
            R.string.clone_success, state.request.app.packageLabel, state.request.label
        )
        is CloneState.Failure -> stringResource(
            if (state.loading) R.string.clone_profiles_error else R.string.clone_error
        ) + (state.message?.let { "\n$it" } ?: "")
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
                TextButton(onClick = model::confirm) { Text(stringResource(R.string.clone_button)) }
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
