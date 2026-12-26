package com.pixelcast.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Android 17 blocks apps that target it from the local network until the user allows it: the TV
 * search, the TV's controls and the TV reading the file from the phone all fail without it.
 */
object LocalNetworkAccess {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val FIRST_SDK = 37

    const val BLOCKED_HINT = "Android is blocking local network access, so PixelCast can't see your TV. Allow it to continue."

    fun needed(sdk: Int, granted: Boolean): Boolean = sdk >= FIRST_SDK && !granted

    fun needed(context: Context): Boolean = needed(
        Build.VERSION.SDK_INT,
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED,
    )
}
