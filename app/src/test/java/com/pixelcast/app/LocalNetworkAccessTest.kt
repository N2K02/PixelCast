package com.pixelcast.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkAccessTest {
    private fun source(path: String): String = listOf(File(path), File("../$path")).first { it.exists() }.readText()

    @Test fun onlyAndroid17AndLaterAskAndOnlyUntilAllowed() {
        assertTrue(LocalNetworkAccess.needed(sdk = 37, granted = false))
        assertTrue(LocalNetworkAccess.needed(sdk = 38, granted = false))
        assertFalse(LocalNetworkAccess.needed(sdk = 37, granted = true))
        assertFalse(LocalNetworkAccess.needed(sdk = 36, granted = false))
    }

    @Test fun permissionIsDeclaredAndAskedBeforeSearchingAndCasting() {
        assertTrue(source("app/src/main/AndroidManifest.xml").contains(LocalNetworkAccess.PERMISSION))
        val main = source("app/src/main/java/com/pixelcast/app/MainActivity.kt")
        listOf("private fun findTvs(", "private fun cast(").forEach { start ->
            val body = main.substringAfter(start).substringBefore("\n    }")
            assertTrue("$start must ask first", body.contains("LocalNetworkAccess.needed(this)"))
        }
    }
}
