package com.example.architecture.security

import android.app.Activity
import android.os.Build
import android.view.WindowManager

/** Prevent location and account screens from appearing in Android's recent-apps snapshot. */
object ScreenPrivacy {
    fun apply(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(false)
        else activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}
