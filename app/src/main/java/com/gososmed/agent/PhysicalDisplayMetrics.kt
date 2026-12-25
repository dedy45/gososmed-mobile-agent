package com.gososmed.agent

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.view.WindowManager

/**
 * Canonical physical display size reader using WindowManager.maximumWindowMetrics
 * on API 30+ so coordinates do not shrink by navigation bar insets (~246px on 3-button nav).
 */
object PhysicalDisplayMetrics {

    fun getRealSize(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else if (wm != null) {
            val point = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(point)
            point.x to point.y
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }
}
