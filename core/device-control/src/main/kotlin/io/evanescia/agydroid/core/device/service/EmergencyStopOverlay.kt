package io.evanescia.agydroid.core.device.service

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

class EmergencyStopOverlay(private val onTriggerEmergencyStop: () -> Unit) {
    enum class State { IDLE, ACTIVE_TURN, HALTED }
    data class Status(val state: State = State.IDLE, val lastLocalLatencyMs: Long? = null)
    private val rendered = MutableStateFlow(Status())
    val status = rendered.asStateFlow()
    private val attached = MutableStateFlow(false)
    val visible = attached.asStateFlow()
    private var view: TextView? = null
    private var manager: WindowManager? = null
    private val revision = AtomicLong()

    fun triggerStopNow() = onTriggerEmergencyStop()

    private fun main(action: () -> Unit) {
        val requested = revision.incrementAndGet()
        val render = Runnable { if (revision.get() == requested) action() }
        if (Looper.myLooper() == Looper.getMainLooper()) render.run()
        else Handler(Looper.getMainLooper()).post(render)
    }

    fun show(context: Context, state: State, latencyMs: Long?) = main {
        if (!canDrawOverlays(context)) { hide(); return@main }
        val app = context.applicationContext
        val ball = view ?: run {
            val wm = app.getSystemService(WindowManager::class.java) ?: return@main
            val size = (76 * app.resources.displayMetrics.density).roundToInt()
            val params = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                title = WINDOW_TITLE
                x = (app.resources.displayMetrics.widthPixels - size).coerceAtLeast(0)
                y = size * 2
            }
            val control = object : TextView(app) {
                private val slop = ViewConfiguration.get(app).scaledTouchSlop
                private var downX = 0f
                private var downY = 0f
                private var startX = 0
                private var startY = 0
                private var dragged = false

                override fun onAttachedToWindow() {
                    super.onAttachedToWindow()
                    attachedView = WeakReference(this)
                    windowAttached = true
                    attached.value = true
                    refreshAttachedWindowId()
                }
                override fun onDetachedFromWindow() {
                    if (attachedView?.get() === this) {
                        windowAttached = false
                        attachedId = -1
                        attachedView = null
                    }
                    attached.value = false
                    super.onDetachedFromWindow()
                }
                override fun performClick(): Boolean = super.performClick()

                override fun onTouchEvent(event: MotionEvent): Boolean {
                    val metrics = resources.displayMetrics
                    val maxX = (metrics.widthPixels - size).coerceAtLeast(0)
                    val maxY = (metrics.heightPixels - size).coerceAtLeast(0)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX; downY = event.rawY
                            startX = params.x; startY = params.y
                            dragged = false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            dragged = dragged || abs(dx) > slop || abs(dy) > slop
                            if (dragged) {
                                params.x = (startX + dx.roundToInt()).coerceIn(0, maxX)
                                params.y = (startY + dy.roundToInt()).coerceIn(0, maxY)
                                runCatching { wm.updateViewLayout(this, params) }
                            }
                        }
                        MotionEvent.ACTION_UP -> if (dragged) {
                            params.x = if (params.x < maxX / 2) 0 else maxX
                            runCatching { wm.updateViewLayout(this, params) }
                        } else performClick()
                    }
                    return true
                }

                override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info)
                    if (attachedView?.get() === this && isAttachedToWindow) attachedId = info.windowId
                }
            }.apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 13f
                setOnClickListener { triggerStopNow() }
            }
            if (runCatching { wm.addView(control, params) }.isFailure) return@main
            manager = wm
            view = control
            control.post { refreshAttachedWindowId() }
            control
        }
        ball.text = when (state) {
            State.IDLE -> "急停"
            State.ACTIVE_TURN -> "急停\n运行中"
            State.HALTED -> latencyMs?.let { "已熔断 · ${it}ms" } ?: "已熔断"
        }
        rendered.value = Status(state, latencyMs)
        ball.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (state == State.HALTED) 0xff5b2830.toInt() else 0xffb72136.toInt())
        }
    }

    fun hide() = main {
        view?.let {
            if (runCatching { manager?.removeViewImmediate(it) }.isFailure && it.isAttachedToWindow) return@main
        }
        view = null
        manager = null
        attached.value = false
    }
    companion object {
        const val WINDOW_TITLE = "AgyDroidEmergencyStopOverlay"
        // Accessibility reports APPLICATION_OVERLAY as TYPE_SYSTEM. Only our own attached
        // native view can attest that this ID really belongs to the 2038 window.
        @Volatile private var attachedId = -1
        @Volatile private var windowAttached = false
        private var attachedView: WeakReference<TextView>? = null
        @Suppress("DEPRECATION")
        internal fun refreshAttachedWindowId() {
            val control = attachedView?.get()?.takeIf { it.isAttachedToWindow } ?: return
            val info = control.createAccessibilityNodeInfo()
            try { attachedId = info.windowId } finally { info.recycle() }
        }
        fun isAttached() = windowAttached
        internal fun ownsWindowId(id: Int) = isAttached() && id >= 0 && id == attachedId
        fun canDrawOverlays(context: Context) = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        fun openOverlayPermissionSettings(context: Context) = open(context, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.fromParts("package", context.packageName, null)))
        fun openAccessibilitySettings(context: Context) = open(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        private fun open(context: Context, intent: Intent) =
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}
