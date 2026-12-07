package io.pushee.android

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.pushee.core.InAppButton
import io.pushee.core.InAppColors
import io.pushee.core.InAppInteraction
import io.pushee.core.InAppLayout
import io.pushee.core.InAppMessage
import io.pushee.core.InAppPlatform
import io.pushee.core.PusheeLogger
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Shows in-app messages with plain Views on the resumed activity: a full-window [Dialog] for
 * `modal`, `card` and `fullscreen`, a panel window attached to the activity for the banners (it
 * does not take focus and lets touches outside it reach the app). Colors follow the activity's
 * night mode (`dark_colors`, else `colors`). Everything UI runs on the main thread; the engine calls
 * in from its own thread.
 *
 * A message whose activity is destroyed is closed and reported as dismissed, except for a
 * configuration change (rotation, dark mode): it is shown again on the recreated activity.
 */
internal class InAppRenderer(context: Context, private val log: PusheeLogger) : InAppPlatform {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    // ---- main thread only ----
    private var resumed: WeakReference<Activity>? = null
    private var current: Showing? = null
    private var reshow: Pair<InAppMessage, InAppInteraction>? = null

    private class Showing(
        val message: InAppMessage,
        val interaction: InAppInteraction,
        val activity: Activity,
        val dialog: Dialog?,
        val banner: View?,
    )

    // ---- InAppPlatform (any thread) ----

    override fun present(message: InAppMessage, interaction: InAppInteraction, shown: (Boolean) -> Unit) {
        main.post {
            val activity = resumed?.get()
            val ok = activity != null && current == null && show(activity, message, interaction)
            shown(ok)
        }
    }

    override fun dismiss() {
        main.post {
            reshow = null
            close()
        }
    }

    override fun openUrl(url: String) {
        main.post {
            val activity = resumed?.get()
            val intent = Intent(Intent.ACTION_VIEW, url.toUri())
            if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                (activity ?: app).startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                log.warn("No app can open the URL of an in-app message button.")
            } catch (e: SecurityException) {
                log.warn("The URL of an in-app message button could not be opened.")
            }
        }
    }

    override fun requestPushPermission() {
        main.post {
            val activity = resumed?.get()
            if (activity == null) {
                log.info("request_push_permission: no activity in the foreground; not asked.")
                return@post
            }
            Pushee.requestPermission(activity)
        }
    }

    override fun language(): String? = Locale.getDefault().toLanguageTag().takeIf { it.isNotEmpty() && it != "und" }

    // ---- activity lifecycle (main thread, from Pushee's lifecycle callbacks) ----

    fun onResumed(activity: Activity) {
        resumed = WeakReference(activity)
        val pending = reshow ?: return
        reshow = null
        if (current == null && !show(activity, pending.first, pending.second)) pending.second.dismissed()
    }

    fun onPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    fun onDestroyed(activity: Activity) {
        val showing = current ?: return
        if (showing.activity !== activity) return
        close()
        if (activity.isChangingConfigurations) {
            reshow = showing.message to showing.interaction
        } else {
            showing.interaction.dismissed()
        }
    }

    // ---- rendering (main thread) ----

    private fun show(activity: Activity, message: InAppMessage, interaction: InAppInteraction): Boolean {
        if (activity.isFinishing) return false
        return try {
            if (message.content.layout.isBanner) showBanner(activity, message, interaction) else showDialog(activity, message, interaction)
        } catch (e: RuntimeException) {
            // BadTokenException and friends: the activity's window went away meanwhile.
            log.warn("An in-app message could not be shown (${e::class.java.simpleName}).")
            false
        }
    }

    private fun close() {
        val showing = current ?: return
        current = null
        try {
            showing.dialog?.dismiss()
            showing.banner?.let { showing.activity.windowManager.removeViewImmediate(it) }
        } catch (e: RuntimeException) {
            // the window is already gone
        }
    }

    private fun showDialog(activity: Activity, message: InAppMessage, interaction: InAppInteraction): Boolean {
        val content = message.content
        val colors = colorsFor(activity, message)
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        val root = FrameLayout(activity)
        val panel: View
        when (content.layout) {
            InAppLayout.FULLSCREEN -> {
                root.setBackgroundColor(colors.background)
                root.fitsSystemWindows = true
                panel = fullscreen(activity, message, colors, interaction)
                root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            else -> {
                root.setBackgroundColor(colors.overlay)
                root.setOnClickListener { interaction.dismissed() } // a tap outside closes
                val card = content.layout == InAppLayout.CARD
                panel = panel(activity, message, colors, interaction, cornerDp = if (card) 24f else 20f, center = !card, vertical = card || content.buttons.size > 2)
                panel.isClickable = true // taps on the panel are not taps outside
                val screen = activity.resources.displayMetrics.widthPixels
                val width = if (card) minOf(screen - dp(activity, 24f), dp(activity, 480f)) else minOf(screen - dp(activity, 48f), dp(activity, 360f))
                val lp = FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, if (card) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER)
                lp.bottomMargin = if (card) dp(activity, 12f) else 0
                root.addView(panel, lp)
            }
        }
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
        }
        dialog.setOnCancelListener { interaction.dismissed() } // the back button
        dialog.show()
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(200).start()
        if (content.layout != InAppLayout.FULLSCREEN) {
            panel.scaleX = 0.94f
            panel.scaleY = 0.94f
            panel.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
        }
        current = Showing(message, interaction, activity, dialog, null)
        return true
    }

    private fun showBanner(activity: Activity, message: InAppMessage, interaction: InAppInteraction): Boolean {
        val decor = activity.window?.decorView ?: return false
        val token = decor.windowToken ?: return false
        val top = message.content.layout == InAppLayout.BANNER_TOP
        val colors = colorsFor(activity, message)
        val panel = banner(activity, message, colors, interaction)
        val frame = SwipeFrame(activity, top, dp(activity, 30f).toFloat()) { interaction.dismissed() }
        val insets = ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val h = dp(activity, 12f)
        val v = dp(activity, 8f)
        frame.setPadding(h, v + (if (top) insets?.top ?: 0 else 0), h, v + (if (!top) insets?.bottom ?: 0 else 0))
        frame.clipToPadding = false
        frame.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
            // Not focusable, not touch-modal: touches outside the banner go to the activity.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = if (top) Gravity.TOP else Gravity.BOTTOM
        params.token = token
        activity.windowManager.addView(frame, params)
        panel.translationY = (if (top) -1 else 1) * dp(activity, 160f).toFloat()
        panel.animate().translationY(0f).setDuration(250).start()
        current = Showing(message, interaction, activity, null, frame)
        message.content.dismissAfterSeconds?.let { seconds ->
            main.postDelayed({ if (current?.banner === frame) interaction.dismissed() }, seconds * 1000L)
        }
        return true
    }

    // ---- parts ----

    private fun panel(activity: Activity, message: InAppMessage, colors: InAppColors, interaction: InAppInteraction, cornerDp: Float, center: Boolean, vertical: Boolean): View {
        val content = message.content
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(activity, if (center) 24f else 20f)
            setPadding(pad, pad, pad, pad)
            background = rounded(colors.background, dp(activity, cornerDp).toFloat())
            elevation = dp(activity, 8f).toFloat()
        }
        image(activity, content.imageUrl, maxHeightDp = 200f)?.let { box.addView(it, spaced(activity, box.childCount)) }
        texts(activity, message, colors, center).forEach { box.addView(it, spaced(activity, box.childCount, 6f)) }
        buttons(activity, content.buttons, colors, vertical, interaction)?.let { box.addView(it, spaced(activity, box.childCount)) }
        return withClose(activity, box, message, colors, interaction)
    }

    private fun fullscreen(activity: Activity, message: InAppMessage, colors: InAppColors, interaction: InAppInteraction): View {
        val content = message.content
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = dp(activity, 24f)
            setPadding(pad, pad, pad, pad)
        }
        val middle = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        image(activity, content.imageUrl, maxHeightDp = 320f)?.let { middle.addView(it, spaced(activity, middle.childCount, 24f)) }
        texts(activity, message, colors, center = true).forEach { middle.addView(it, spaced(activity, middle.childCount, 6f)) }
        box.addView(middle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        buttons(activity, content.buttons, colors, vertical = true, interaction)?.let { box.addView(it, spaced(activity, 1, 24f)) }
        return withClose(activity, box, message, colors, interaction, fill = true)
    }

    private fun banner(activity: Activity, message: InAppMessage, colors: InAppColors, interaction: InAppInteraction): View {
        val content = message.content
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(activity, 16f)
            setPadding(pad, pad, pad, pad)
            background = rounded(colors.background, dp(activity, 16f).toFloat())
            elevation = dp(activity, 6f).toFloat()
            isClickable = true
        }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        content.imageUrl?.let { url ->
            val image = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = rounded(withAlpha(colors.text, 0.08f), dp(activity, 10f).toFloat())
                clipToOutline = true
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            load(url, image)
            val size = dp(activity, 48f)
            row.addView(image, LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(activity, 12f) })
        }
        val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        texts(activity, message, colors, center = false).forEach { texts.addView(it, spaced(activity, texts.childCount, 4f)) }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (content.closeButton) row.addView(closeIcon(activity, colors, interaction))
        box.addView(row)
        buttons(activity, content.buttons, colors, vertical = false, interaction)?.let { box.addView(it, spaced(activity, 1, 12f)) }
        return box
    }

    private fun texts(activity: Activity, message: InAppMessage, colors: InAppColors, center: Boolean): List<View> {
        val out = ArrayList<View>()
        val align = if (center) Gravity.CENTER_HORIZONTAL else Gravity.START
        message.content.title?.let { title ->
            out.add(
                TextView(activity).apply {
                    text = title
                    setTextColor(colors.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = align
                    ViewCompat.setAccessibilityHeading(this, true)
                },
            )
        }
        message.content.body?.let { body ->
            out.add(
                TextView(activity).apply {
                    text = body
                    setTextColor(withAlpha(colors.text, 0.85f))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = align
                },
            )
        }
        return out
    }

    private fun buttons(activity: Activity, buttons: List<InAppButton>, colors: InAppColors, vertical: Boolean, interaction: InAppInteraction): View? {
        if (buttons.isEmpty()) return null
        val row = LinearLayout(activity).apply { orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
        buttons.forEachIndexed { index, button ->
            val primary = button.style == InAppButton.Style.PRIMARY
            val view = TextView(activity).apply {
                text = button.label
                maxLines = 1
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(if (primary) colors.buttonText else colors.buttonBackground)
                minHeight = dp(activity, 44f)
                setPadding(dp(activity, 12f), 0, dp(activity, 12f), 0)
                background = GradientDrawable().apply {
                    cornerRadius = dp(activity, 12f).toFloat()
                    if (primary) setColor(colors.buttonBackground) else setStroke(dp(activity, 1.5f), colors.buttonBackground)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener { interaction.buttonTapped(button) }
            }
            val gap = if (index == 0) 0 else dp(activity, 8f)
            val lp = if (vertical) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = gap }
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = gap }
            }
            row.addView(view, lp)
        }
        return row
    }

    /** The × in the top-end corner, when `close_button` is set. [fill]: the body takes the whole height (fullscreen). */
    private fun withClose(activity: Activity, body: View, message: InAppMessage, colors: InAppColors, interaction: InAppInteraction, fill: Boolean = false): View {
        if (!message.content.closeButton) return body
        val frame = FrameLayout(activity)
        val height = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        frame.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        frame.addView(closeIcon(activity, colors, interaction))
        // The panel's background and elevation move to the frame, so the × sits on the panel.
        frame.background = body.background
        frame.elevation = body.elevation
        frame.clipToOutline = true
        body.background = null
        body.elevation = 0f
        return frame
    }

    private fun closeIcon(activity: Activity, colors: InAppColors, interaction: InAppInteraction): View {
        val size = dp(activity, 30f)
        val touch = dp(activity, 7f) // 30 dp drawn, 44 dp touch target
        return TextView(activity).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(withAlpha(colors.text, 0.7f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(withAlpha(colors.text, 0.08f))
            }
            contentDescription = activity.getString(R.string.pushee_in_app_close)
            isClickable = true
            isFocusable = true
            setOnClickListener { interaction.dismissed() }
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END).apply { setMargins(touch, touch, touch, touch) }
            minimumWidth = size
            minimumHeight = size
        }
    }

    private fun image(activity: Activity, url: String?, maxHeightDp: Float): View? {
        url ?: return null
        val view = ImageView(activity).apply {
            adjustViewBounds = true
            maxHeight = dp(activity, maxHeightDp)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE // shown once loaded
        }
        load(url, view)
        return view
    }

    /** Downloads an https image off the main thread; any failure leaves the view as it is. */
    private fun load(url: String, view: ImageView) {
        if (!url.startsWith("https://", ignoreCase = true)) return
        images.execute {
            val bitmap = download(url) ?: return@execute
            main.post {
                view.setImageBitmap(bitmap)
                view.visibility = View.VISIBLE
            }
        }
    }

    private fun download(url: String): Bitmap? = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = IMAGE_TIMEOUT_MS
            connection.readTimeout = IMAGE_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (connection.responseCode != 200) {
                null
            } else {
                val bytes = connection.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (out.size() <= MAX_IMAGE_BYTES) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray()
                }
                if (bytes.size > MAX_IMAGE_BYTES) null else decode(bytes)
            }
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    /** Decodes at most about the screen's width, so a huge image does not take the app's memory. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        val target = app.resources.displayMetrics.widthPixels.coerceAtLeast(1)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= target) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // ---- helpers ----

    private fun colorsFor(activity: Activity, message: InAppMessage): InAppColors {
        val night = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (night) message.content.darkColors ?: message.content.colors else message.content.colors
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun spaced(activity: Activity, index: Int, gapDp: Float = 16f) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (index > 0) topMargin = dp(activity, gapDp)
        }

    private fun withAlpha(color: Int, alpha: Float): Int = Color.argb((Color.alpha(color) * alpha).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    private fun dp(context: Context, value: Float): Int = Math.round(value * context.resources.displayMetrics.density)

    /** A banner's frame: a vertical swipe away from the screen's middle closes it; taps reach the children. */
    private class SwipeFrame(context: Context, private val top: Boolean, private val threshold: Float, private val onSwipe: () -> Unit) : FrameLayout(context) {
        private var downY = 0f
        private var swiped = false

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    swiped = false
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    val dy = event.rawY - downY
                    if (!swiped && (if (top) dy < -threshold else dy > threshold)) {
                        swiped = true
                        onSwipe()
                        // Cancel the children's pending tap.
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        return true
                    }
                }
            }
            return if (swiped) true else super.dispatchTouchEvent(event)
        }
    }

    private companion object {
        const val IMAGE_TIMEOUT_MS = 15_000
        const val MAX_IMAGE_BYTES = 5 * 1024 * 1024

        /** One background thread for image downloads. */
        val images = Executors.newSingleThreadExecutor { r -> Thread(r, "pushee-images").apply { isDaemon = true } }
    }
}
