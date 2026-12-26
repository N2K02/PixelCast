package com.pixelcast.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class CastForegroundContractTest {
    @Test fun foregroundPromotionSupportsAndroidOThroughPAndKeepsTypedPromotionOnQ() {
        val relative = "app/src/main/java/com/pixelcast/app/CastService.kt"
        val source = listOf(File(relative), File("../$relative"))
            .firstOrNull { it.isFile }?.readText() ?: error("Missing $relative")
        val castAction = source.substringAfter("ACTION_CAST -> {").substringBefore("ACTION_PLAY ->")
        val promotion = Regex(
            """if\s*\(Build\.VERSION\.SDK_INT >= Build\.VERSION_CODES\.Q\)\s*\{\s*""" +
                """startForeground\(\s*NOTIFICATION_ID,\s*notification,\s*""" +
                """ServiceInfo\.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,\s*\)\s*\}\s*""" +
                """else\s*\{\s*startForeground\(NOTIFICATION_ID,\s*notification\)\s*\}""",
        ).find(castAction) ?: error("Expected typed foreground promotion on Android Q+ and the legacy overload below Q")
        val loadIndex = castAction.indexOf("io.execute { load(")
        assertTrue("Promote before asynchronous cast setup", loadIndex > promotion.range.last)
    }
}
