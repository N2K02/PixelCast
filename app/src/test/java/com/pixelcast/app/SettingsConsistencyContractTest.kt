package com.pixelcast.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guard shared grouped settings, real callbacks and no duplicate updater title. */
class SettingsConsistencyContractTest {
    private fun source(name: String): String {
        val relative = "app/src/main/java/com/pixelcast/app/$name"
        return listOf(File(relative), File("../$relative")).firstOrNull { it.isFile }?.readText()
            ?: error("Missing $relative")
    }

    @Test fun settingsUsesConsistentRowsAndUpdatePlacement() {
        val menu = source("CastScreen.kt").substringAfter("} else if (showingSettings) {", "")
            .substringBefore("} else LazyColumn")
        assertTrue(menu.isNotBlank())
        assertTrue(menu.contains("N2K02SettingsGroup(title = \"Casting\")"))
        assertTrue(menu.contains("N2K02SettingsToggleRow("))
        assertTrue(menu.contains("onCheckedChange = actions.setResume"))
        assertTrue(menu.contains("N2K02SettingsGroup(title = \"App information\")"))
        assertTrue(menu.indexOf("SubtitleSettings(state, actions)") < menu.indexOf("title = \"About & updates\""))
        assertTrue(menu.contains("onClick = { showingUpdates = true }"))
        val subtitles = source("SubtitleUi.kt").substringAfter("internal fun SubtitleSettings")
        assertTrue(subtitles.contains("N2K02SettingsGroup(title = \"Subtitles\")"))
        assertTrue(subtitles.contains("enabled = possible"))
        assertTrue(subtitles.contains("onCheckedChange = actions.setAutoSubtitles"))
        assertTrue(subtitles.contains("actions.removeLanguage(language)"))
        assertTrue(subtitles.contains("N2K02SettingsDivider()"))
    }
}
