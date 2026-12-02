package com.questcast.app.ui

import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Installs smooth D-Pad / TV remote focus scale and elevation animation on interactive views.
 */
fun installFocusScale(vararg views: View, scaleFactor: Float = 1.04f) {
    val interpolator = DecelerateInterpolator()
    for (view in views) {
        view.setOnFocusChangeListener { v, hasFocus ->
            val targetScale = if (hasFocus) scaleFactor else 1.0f
            val targetZ = if (hasFocus) 10f else 0f
            v.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .translationZ(targetZ)
                .setDuration(120L)
                .setInterpolator(interpolator)
                .start()
        }
    }
}
