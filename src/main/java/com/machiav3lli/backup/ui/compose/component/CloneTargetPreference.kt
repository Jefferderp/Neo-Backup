package com.machiav3lli.backup.ui.compose.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.machiav3lli.backup.R
import com.machiav3lli.backup.data.preferences.PrefInt
import com.machiav3lli.backup.manager.actions.CloneAppAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CloneTargetPreference(pref: PrefInt, index: Int, size: Int) {
    val selected by pref.state
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var targets by remember { mutableStateOf<Map<Int, String>?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    // Resolve the saved ID on entry and refresh the list each time the picker opens.
    LaunchedEffect(open, selected) {
        if (!open && (selected == pref.defaultValue || targets != null)) return@LaunchedEffect
        targets = null
        loadFailed = false
        try {
            targets = CloneAppAction.targets()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
        }
    }

    val none = stringResource(R.string.clone_no_selection)
    val status = when {
        loadFailed -> stringResource(R.string.clone_profiles_error)
        targets == null -> stringResource(R.string.loading_list)
        targets?.isEmpty() == true -> stringResource(R.string.clone_no_profiles)
        else -> null
    }
    BasePreference(
        pref = pref,
        titleId = pref.titleId,
        index = index,
        groupSize = size,
        valueShown = if (selected == pref.defaultValue) none else
            status ?: targets?.get(selected) ?: stringResource(R.string.clone_unavailable, selected),
        onClick = {
            saveFailed = false
            open = true
        },
    )
    if (!open) return

    fun choose(id: Int) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                pref.set(id)
                open = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!saving) open = false },
        title = { Text(stringResource(pref.titleId)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                status?.let { Text(it) }
                if (saveFailed) Text(stringResource(R.string.clone_save_error))
                val options = mapOf(pref.defaultValue to none) + targets.orEmpty()
                options.forEach { (id, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = id == selected,
                                enabled = !saving,
                                role = Role.RadioButton,
                                onClick = { choose(id) },
                            )
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = id == selected, onClick = null)
                        Text(label, Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = { open = false }) {
                Text(stringResource(R.string.dialogCancel))
            }
        },
    )
}
