package com.dls.autopilot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.dls.autopilot.config.BotConfig
import com.dls.autopilot.engine.BotAction
import com.dls.autopilot.engine.GameButton
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.random.Random

class DlsAccessibilityService : AccessibilityService() {

    companion object {
        var instance: DlsAccessibilityService? = null
        val isRunning: Boolean get() = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gestureInFlight = AtomicBoolean(false)
    private var gestureStartedMs = 0L
    private var gestureToken = 0L

    private var activeJoystickStroke: GestureDescription.StrokeDescription? = null
    private var pendingMatchControl: BotAction.MatchControl? = null
    private var lastStickX = 0f
    private var lastStickY = 0f
    private var lastButtonTime = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // VisionAnalyzer handles visual state & OCR directly via MediaProjection frames
    }

    override fun onInterrupt() {
        activeJoystickStroke = null
        pendingMatchControl = null
        gestureInFlight.set(false)
    }

    override fun onDestroy() {
        instance = null
        activeJoystickStroke = null
        pendingMatchControl = null
        gestureInFlight.set(false)
        super.onDestroy()
    }

    private fun getRealScreenSize(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().toFloat() to bounds.height().toFloat()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
        }
    }

    fun executeBotAction(action: BotAction) {
        mainHandler.post { dispatchOnMain(action) }
    }

    private fun dispatchOnMain(action: BotAction) {
        val now = System.currentTimeMillis()
        if (gestureInFlight.get() && now - gestureStartedMs > 550L) {
            gestureInFlight.set(false)
            activeJoystickStroke = null
            pendingMatchControl = null
        }

        val (w, h) = getRealScreenSize()

        when (action) {
            is BotAction.MenuTap -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                tapPoint(action.normX * w, action.normY * h, humanizedDuration(75L))
            }
            is BotAction.TacticToggle -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                tapPoint(action.normX * w, action.normY * h, humanizedDuration(65L))
            }
            is BotAction.CurvedSwipe -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                dispatchCurvedSwipe(
                    action.startX * w,
                    action.startY * h,
                    action.ctrlX * w,
                    action.ctrlY * h,
                    action.endX * w,
                    action.endY * h,
                    humanizedDuration(action.durationMs)
                )
            }
            is BotAction.WatchdogReset -> {
                pendingMatchControl = null
                if (gestureInFlight.get()) return
                activeJoystickStroke = null
                if (action.useBackFallback) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else {
                    tapPoint(action.normX * w, action.normY * h, humanizedDuration(75L))
                }
            }
            is BotAction.MatchControl -> {
                val minGap = 230L + Random.nextLong(0L, 85L)
                val shouldPressBtn = action.button != GameButton.NONE && now - lastButtonTime > minGap
                if (gestureInFlight.get()) {
                    // Queue urgent A/B/C press so it fires immediately upon onCompleted() without cancelling active joystick!
                    if (shouldPressBtn) pendingMatchControl = action
                    return
                }
                if (shouldPressBtn) {
                    lastButtonTime = now
                    val (bx, by, dur) = when (action.button) {
                        GameButton.A_SHOOT -> Triple(BotConfig.BUTTON_A_X * w, BotConfig.BUTTON_A_Y * h, humanizedDuration(BotConfig.SHOT_HOLD_MS))
                        GameButton.B_PASS -> Triple(BotConfig.BUTTON_B_X * w, BotConfig.BUTTON_B_Y * h, humanizedDuration(BotConfig.PASS_HOLD_MS))
                        GameButton.C_LOB -> Triple(BotConfig.BUTTON_C_X * w, BotConfig.BUTTON_C_Y * h, humanizedDuration(110L))
                        GameButton.NONE -> Triple(0f, 0f, 0L)
                    }
                    steerAndTapTogether(w, h, action.joyDx, action.joyDy, bx, by, dur)
                } else {
                    steerJoystickBezier360(w, h, action.joyDx, action.joyDy)
                }
            }
            BotAction.Idle -> {
                pendingMatchControl = null
                if (!gestureInFlight.get()) releaseJoystick(w, h)
            }
        }
    }

    private fun runGesture(
        gesture: GestureDescription,
        nextActiveStroke: GestureDescription.StrokeDescription?
    ) {
        val token = ++gestureToken
        gestureInFlight.set(true)
        gestureStartedMs = System.currentTimeMillis()
        activeJoystickStroke = nextActiveStroke

        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (token == gestureToken) {
                    gestureInFlight.set(false)
                    val queued = pendingMatchControl
                    if (queued != null) {
                        pendingMatchControl = null
                        dispatchOnMain(queued)
                    }
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (token == gestureToken) {
                    gestureInFlight.set(false)
                    activeJoystickStroke = null
                    pendingMatchControl = null
                }
            }
        }, null)

        if (!dispatched && token == gestureToken) {
            gestureInFlight.set(false)
            activeJoystickStroke = null
            pendingMatchControl = null
        }
    }

    private fun steerAndTapTogether(
        screenW: Float,
        screenH: Float,
        dx: Float,
        dy: Float,
        btnX: Float,
        btnY: Float,
        btnDur: Long
    ) {
        if (btnDur <= 0L) {
            if (!gestureInFlight.get()) steerJoystickBezier360(screenW, screenH, dx, dy)
            return
        }
        val cx = BotConfig.JOYSTICK_X * screenW
        val cy = BotConfig.JOYSTICK_Y * screenH
        val radius = BotConfig.JOYSTICK_RADIUS_RATIO * screenH
        val mag = hypot(dx, dy).coerceAtLeast(0.001f)
        val targetX = cx + (dx / mag) * radius
        val targetY = cy + (dy / mag) * radius
        val joyDur = (btnDur + 40L).coerceAtLeast(115L)

        val prev = activeJoystickStroke
        val canContinue = prev != null && !gestureInFlight.get()
        val joyPath = Path()
        val joyStroke = if (canContinue) {
            joyPath.moveTo(lastStickX, lastStickY)
            joyPath.lineTo(targetX, targetY)
            prev!!.continueStroke(joyPath, 0L, joyDur, true)
        } else {
            joyPath.moveTo(cx, cy)
            joyPath.lineTo(targetX, targetY)
            GestureDescription.StrokeDescription(joyPath, 0L, joyDur, true)
        }

        lastStickX = targetX
        lastStickY = targetY

        val offsetX = Random.nextInt(-8, 9).toFloat()
        val offsetY = Random.nextInt(-8, 9).toFloat()
        val tx = (btnX + offsetX).coerceIn(1f, screenW - 2f)
        val ty = (btnY + offsetY).coerceIn(1f, screenH - 2f)
        val btnPath = Path().apply {
            moveTo(tx, ty)
            lineTo(tx + 1f, ty + 1f)
        }
        val btnStroke = GestureDescription.StrokeDescription(btnPath, 15L, btnDur)

        val gesture = GestureDescription.Builder()
            .addStroke(joyStroke)
            .addStroke(btnStroke)
            .build()
        runGesture(gesture, joyStroke)
    }

    private fun humanizedDuration(baseMs: Long): Long {
        val jitter = Random.nextLong(-BotConfig.HUMANIZED_JITTER_MS, BotConfig.HUMANIZED_JITTER_MS + 1)
        return (baseMs + jitter).coerceAtLeast(45L)
    }

    private fun steerJoystickBezier360(screenW: Float, screenH: Float, dx: Float, dy: Float) {
        val cx = BotConfig.JOYSTICK_X * screenW
        val cy = BotConfig.JOYSTICK_Y * screenH
        val radius = BotConfig.JOYSTICK_RADIUS_RATIO * screenH

        val mag = hypot(dx, dy).coerceAtLeast(0.001f)
        val jitterR = if (BotConfig.BEZIER_HUMANIZATION) Random.nextFloat() * 0.08f - 0.04f else 0f
        val targetX = cx + (dx / mag) * radius * (1f + jitterR)
        val targetY = cy + (dy / mag) * radius * (1f + jitterR)

        val path = Path()
        val prev = activeJoystickStroke
        val strokeDur = if (BotConfig.BEZIER_HUMANIZATION) Random.nextLong(90L, 125L) else 100L

        val nextStroke = if (prev == null) {
            path.moveTo(cx, cy)
            if (BotConfig.BEZIER_HUMANIZATION) {
                val midX = (cx + targetX) * 0.5f + (Random.nextFloat() - 0.5f) * 16f
                val midY = (cy + targetY) * 0.5f + (Random.nextFloat() - 0.5f) * 16f
                path.quadTo(midX, midY, targetX, targetY)
            } else {
                path.lineTo(targetX, targetY)
            }
            GestureDescription.StrokeDescription(path, 0L, strokeDur, true)
        } else {
            path.moveTo(lastStickX, lastStickY)
            if (BotConfig.BEZIER_HUMANIZATION) {
                val segDx = targetX - lastStickX
                val segDy = targetY - lastStickY
                val perpBias = (Random.nextFloat() - 0.5f) * 18f
                val len = hypot(segDx, segDy).coerceAtLeast(1f)
                val ctrlX = (lastStickX + targetX) * 0.5f + (-segDy / len) * perpBias
                val ctrlY = (lastStickY + targetY) * 0.5f + (segDx / len) * perpBias
                path.quadTo(ctrlX, ctrlY, targetX, targetY)
            } else {
                path.lineTo(targetX, targetY)
            }
            prev.continueStroke(path, 0L, strokeDur, true)
        }

        lastStickX = targetX
        lastStickY = targetY
        runGesture(GestureDescription.Builder().addStroke(nextStroke).build(), nextStroke)
    }

    private fun dispatchCurvedSwipe(
        sx: Float,
        sy: Float,
        cx: Float,
        cy: Float,
        ex: Float,
        ey: Float,
        durationMs: Long
    ) {
        val path = Path().apply {
            moveTo(sx, sy)
            quadTo(cx, cy, ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(140L, 420L))
        runGesture(GestureDescription.Builder().addStroke(stroke).build(), null)
    }

    private fun releaseJoystick(screenW: Float, screenH: Float) {
        val prev = activeJoystickStroke ?: return
        val path = Path().apply {
            moveTo(lastStickX, lastStickY)
            lineTo(BotConfig.JOYSTICK_X * screenW, BotConfig.JOYSTICK_Y * screenH)
        }
        val finalStroke = prev.continueStroke(path, 0L, 42L, false)
        runGesture(GestureDescription.Builder().addStroke(finalStroke).build(), null)
    }

    private fun tapPoint(x: Float, y: Float, durationMs: Long) {
        val offsetX = Random.nextInt(-9, 10).toFloat()
        val offsetY = Random.nextInt(-9, 10).toFloat()
        val tx = (x + offsetX).coerceAtLeast(1f)
        val ty = (y + offsetY).coerceAtLeast(1f)
        val path = Path().apply {
            moveTo(tx, ty)
            lineTo(tx + 1f, ty + 1f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        runGesture(GestureDescription.Builder().addStroke(stroke).build(), null)
    }
}
