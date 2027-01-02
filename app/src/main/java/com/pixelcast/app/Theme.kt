package com.pixelcast.app

import androidx.compose.runtime.Composable
import dev.n2k02.theme.N2K02Theme
import dev.n2k02.theme.N2K02DashboardTheme

/** Shared Material 3 Expressive design system used by all N2K02 apps. */
@Composable
fun PixelCastTheme(content: @Composable () -> Unit) {
    N2K02Theme { N2K02DashboardTheme(content = content) }
}
