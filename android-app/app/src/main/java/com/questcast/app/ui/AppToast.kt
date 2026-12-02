package com.questcast.app.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.questcast.app.discovery.DeviceProfileDetector
import com.questcast.app.protocol.CastProtocol

/**
 * Quest-safe notification banner / toast helper.
 *
 * On Meta Quest (Horizon OS), calling Android's native Toast.makeText(...).show() causes
 * VolumetricWindowPerDisplayAreaPolicy to create a TYPE_TOAST (2005 / vw type 8)
 * VolumetricToast window spanning the full 4128x2208 virtual display (~3.13m x 1.68m at
 * z=-0.96m) that lingers ~13 seconds as an invisible wall (visible=false, drawn=false,
 * active=true), blocking controller raycasts on the underlying panel.
 *
 * On Quest, this renders a non-blocking in-window pill TextView directly inside the
 * Activity's existing android.R.id.content container (zero new OS windows, zero touch
 * interception). On Phone/Tablet/TV it delegates to native Android Toast.
 */
object AppToast {
    const val LENGTH_SHORT = Toast.LENGTH_SHORT
    const val LENGTH_LONG = Toast.LENGTH_LONG

    private const val BANNER_TAG = "questcast_inline_toast_banner"
    private val mainHandler = Handler(Looper.getMainLooper())

    class Pending internal constructor(
        private val context: Context,
        private val text: CharSequence,
        private val duration: Int
    ) {
        fun show() {
            show(context, text, duration)
        }
    }

    fun makeText(context: Context, text: CharSequence, duration: Int): Pending =
        Pending(context, text, duration)

    fun makeText(context: Context, resId: Int, duration: Int): Pending =
        Pending(context, context.getString(resId), duration)

    fun show(context: Context, text: CharSequence, duration: Int = LENGTH_SHORT) {
        if (DeviceProfileDetector.detectDeviceType(context) == CastProtocol.DeviceType.QUEST) {
            val activity = context as? Activity ?: return
            showInlineBanner(activity, text, duration)
            return
        }
        Toast.makeText(context, text, duration).show()
    }

    fun dismissInline(activity: Activity) {
        val root = activity.findViewById<ViewGroup?>(android.R.id.content) ?: return
        val existing = root.findViewWithTag<View?>(BANNER_TAG) ?: return
        val pendingHide = existing.getTag(BANNER_TAG.hashCode()) as? Runnable
        if (pendingHide != null) {
            mainHandler.removeCallbacks(pendingHide)
            existing.setTag(BANNER_TAG.hashCode(), null)
        }
        existing.animate().cancel()
        existing.visibility = View.GONE
    }

    private fun showInlineBanner(activity: Activity, text: CharSequence, duration: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        val action = Runnable {
            if (activity.isFinishing || activity.isDestroyed) return@Runnable
            val root = activity.findViewById<ViewGroup?>(android.R.id.content) ?: return@Runnable
            val banner = root.findViewWithTag<TextView?>(BANNER_TAG) ?: createBannerView(activity).also {
                root.addView(it)
            }
            val oldHide = banner.getTag(BANNER_TAG.hashCode()) as? Runnable
            if (oldHide != null) {
                mainHandler.removeCallbacks(oldHide)
            }
            banner.text = text
            banner.animate().cancel()
            banner.alpha = 1f
            banner.visibility = View.VISIBLE
            banner.bringToFront()

            val delayMs = if (duration == LENGTH_LONG) 3200L else 2000L
            val hideRunnable = Runnable {
                banner.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .withEndAction {
                        banner.visibility = View.GONE
                        banner.alpha = 1f
                    }
                    .start()
            }
            banner.setTag(BANNER_TAG.hashCode(), hideRunnable)
            mainHandler.postDelayed(hideRunnable, delayMs)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun createBannerView(activity: Activity): TextView {
        val density = activity.resources.displayMetrics.density
        val padH = (18 * density).toInt()
        val padV = (10 * density).toInt()
        val marginBottom = (28 * density).toInt()
        val marginH = (24 * density).toInt()
        val radius = 22 * density

        return TextView(activity).apply {
            tag = BANNER_TAG
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(padH, padV, padH, padV)
            maxLines = 3
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6151B2C"))
                cornerRadius = radius
            }
            elevation = 12 * density
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                setMargins(marginH, 0, marginH, marginBottom)
            }
        }
    }
}
