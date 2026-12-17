package com.machiav3lli.backup.ui.compose.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.machiav3lli.backup.R
import com.machiav3lli.backup.data.preferences.PrefCloneProfiles
import com.machiav3lli.backup.manager.actions.CloneAppAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun CloneProfilesPreference(pref: PrefCloneProfiles, index: Int, size: Int) {
    val selected by pref.state
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf<Map<Int, String>?>(null) }
    var loadFailed by remember { mutableStateOf(false) }

    // Refresh on entry and when opening the editor, including stopped profiles.
    LaunchedEffect(open) {
        if (!open && profiles != null) return@LaunchedEffect
        loadFailed = false
        profiles = null
        try {
            profiles = CloneAppAction.profiles()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
        }
    }

    val options = profiles.orEmpty()
    val status = when {
        loadFailed -> stringResource(R.string.clone_profiles_error)
        profiles == null -> stringResource(R.string.loading_list)
        options.size < 2 -> stringResource(R.string.clone_no_profiles)
        else -> null
    }
    BasePreference(
        pref = pref,
        titleId = pref.titleId,
        index = index,
        groupSize = size,
        valueShown = status ?: "${profileLabel(options, selected.source)} → ${profileLabel(options, selected.target)}",
        onClick = { open = true },
    )
    if (!open) return

    var draft by remember(selected) { mutableStateOf(selected) }
    var saveFailed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!saving) open = false },
        title = { Text(stringResource(pref.titleId)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (status != null) {
                    Text(status)
                } else {
                    ProfileDropdown(R.string.prefs_clone_source, options, draft.source, !saving) {
                        draft = if (it == draft.target) draft.swapped() else draft.copy(source = it)
                    }
                    TextButton(enabled = !saving, onClick = { draft = draft.swapped() }) {
                        Text(stringResource(R.string.clone_swap))
                    }
                    ProfileDropdown(R.string.prefs_clone_target, options, draft.target, !saving) {
                        draft = if (it == draft.source) draft.swapped() else draft.copy(target = it)
                    }
                }
                if (saveFailed) Text(stringResource(R.string.clone_save_error))
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && draft.resolve(options) != null,
                onClick = {
                    saving = true
                    scope.launch {
                        try {
                            pref.set(draft)
                            open = false
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            saveFailed = true
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.dialogSave)) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = { open = false }) {
                Text(stringResource(R.string.dialogCancel))
            }
        },
    )
}

@Composable
private fun profileLabel(options: Map<Int, String>, id: Int) =
    options[id] ?: stringResource(R.string.clone_unavailable, id)

@Composable
private fun ProfileDropdown(
    title: Int,
    options: Map<Int, String>,
    selected: Int,
    enabled: Boolean,
    choose: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Text(stringResource(title))
    Box {
        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            onClick = { expanded = true },
        ) { Text(profileLabel(options, selected) + " ▾") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (id, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        choose(id)
                    },
                )
            }
        }
    }
}
