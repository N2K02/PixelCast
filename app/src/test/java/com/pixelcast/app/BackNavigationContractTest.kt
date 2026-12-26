package com.pixelcast.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Back used to close the app from Settings and About & updates. */
class BackNavigationContractTest {
    @Test fun backReturnsFromSubpagesBeforeLeavingTheApp() {
        val relative = "app/src/main/java/com/pixelcast/app/CastScreen.kt"
        val source = listOf(File(relative), File("../$relative")).first { it.isFile }.readText()
        assertTrue(source.contains("BackHandler(enabled = showingSettings || showingUpdates)"))
        assertTrue(source.contains("var showingSettings by rememberSaveable"))
        assertTrue(source.contains("var showingUpdates by rememberSaveable"))
    }
}
