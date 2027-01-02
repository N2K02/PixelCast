package com.pixelcast.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.n2k02.theme.N2K02SettingsGroup
import dev.n2k02.theme.N2K02SettingsRow
import dev.n2k02.theme.N2K02SettingsToggleRow
import dev.n2k02.theme.N2K02SettingsDivider

/** Under a video without subtitles: offer to write them down from its sound, or show how far that is. */
@Composable
internal fun MakeSubtitles(state: UiState, item: CastItem, actions: UiActions) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    val work = state.subtitleWork
    val mine = work.video == item.uri
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (work.busy) {
            val what = if (work.phase == SubtitleWork.Phase.DOWNLOADING) "Downloading ${work.language.label}" else "Making subtitles"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (mine) "$what · ${(work.progress * 100).toInt()}%" else "$what for another video",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = actions.cancelSubtitles) { Text("Cancel") }
            }
            LinearProgressIndicator(progress = { work.progress }, modifier = Modifier.fillMaxWidth())
        } else {
            if (mine && work.phase == SubtitleWork.Phase.FAILED) Text(work.problem,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { choosing = true }) { Text("Make subtitles from the sound") }
        }
    }
    if (choosing) LanguageDialog(state, { choosing = false }) { choosing = false; actions.makeSubtitles(it) }
}

@Composable
private fun LanguageDialog(state: UiState, close: () -> Unit, start: (SpeechLanguage) -> Unit) {
    var chosen by remember { mutableStateOf(state.suggestedLanguage) }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Which language is spoken?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Your phone listens to the video and writes the subtitles. The video stays on your phone. " +
                    "They will contain mistakes, most of all with music or noise.")
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    SpeechLanguage.entries.forEach { language ->
                        Row(
                            Modifier.fillMaxWidth().selectable(chosen == language, role = Role.RadioButton) { chosen = language }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = chosen == language, onClick = null)
                            Text(language.label, Modifier.weight(1f))
                            Text(if (language in state.readyLanguages) "Ready" else "${language.megabytes} MB",
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { start(chosen) }) {
                Text(if (chosen in state.readyLanguages) "Make subtitles" else "Download and make")
            }
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
    )
}

@Composable
internal fun SubtitleSettings(state: UiState, actions: UiActions) {
    val possible = state.readyLanguages.isNotEmpty()
    N2K02SettingsGroup(title = "Subtitles") {
        N2K02SettingsToggleRow(
            title = "Make subtitles by itself",
            subtitle = if (possible) "For every video you choose without subtitles, on this phone. Waits when the battery is below ${AutoSubtitles.MIN_BATTERY}%."
                else "Make subtitles for one video first, so the language is on this phone.",
            icon = Icons.Rounded.Subtitles,
            checked = state.autoSubtitles,
            enabled = possible,
            onCheckedChange = actions.setAutoSubtitles,
        )
        state.readyLanguages.sortedBy { it.label }.forEach { language ->
            N2K02SettingsDivider()
            N2K02SettingsRow(
                title = language.label,
                subtitle = "Downloaded language",
                icon = Icons.Rounded.Subtitles,
                showChevron = false,
            )
            // The model removal remains an explicit, separately reachable action.
            Row(Modifier.fillMaxWidth().padding(end = 16.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { actions.removeLanguage(language) },
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove") }
            }
        }
    }
}
