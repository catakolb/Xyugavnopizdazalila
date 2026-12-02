package com.example

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Low-latency multi-touch overlay for tactical FPS navigation over the Filament SurfaceView:
 * - Left half of screen: Floating virtual analog stick with deadzone & sprint ring indicator.
 * - Right half of screen: Independent swipe-to-look pad feeding smooth damped yaw/pitch deltas.
 */
class TouchControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onMoveStickChanged(strafe: Float, forward: Float)
        fun onLookSwipeDelta(deltaYawRad: Float, deltaPitchRad: Float)
    }

    var listener: Listener? = null

    private val density = resources.displayMetrics.density
    private val stickOuterRadiusPx = 68f * density
    private val stickThumbRadiusPx = 24f * density
    private val deadzoneFraction = 0.08f
    private val lookSensitivityRadPerDp = 0.0056f

    // Left-half floating joystick tracking
    private var movePointerId = MotionEvent.INVALID_POINTER_ID
    private var stickOriginX = 0f
    private var stickOriginY = 0f
    private var stickThumbX = 0f
    private var stickThumbY = 0f
    private var stickSprintEngaged = false

    // Right-half camera look tracking
    private var lookPointerId = MotionEvent.INVALID_POINTER_ID
    private var lastLookX = 0f
    private var lastLookY = 0f
    private var lookTouchActive = false

    private val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
        color = Color.argb(120, 230, 240, 250)
    }

    private val sprintRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.argb(200, 245, 183, 73) // Tactical Amber when sprinting
    }

    private val outerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 12, 18, 24)
    }

    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(190, 240, 244, 248)
    }

    private val thumbSprintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(225, 245, 183, 73)
    }

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = Color.argb(110, 240, 244, 248)
    }

    private val lookIndicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = Color.argb(72, 76, 214, 232)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val actionMasked = event.actionMasked
        val actionIndex = event.actionIndex
        val pointerId = event.getPointerId(actionIndex)

        when (actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(actionIndex)
                val y = event.getY(actionIndex)
                val splitX = width * 0.48f

                if (x < splitX && movePointerId == MotionEvent.INVALID_POINTER_ID) {
                    movePointerId = pointerId
                    stickOriginX = x
                    stickOriginY = y
                    stickThumbX = x
                    stickThumbY = y
                    stickSprintEngaged = false
                    invalidate()
                } else if (x >= splitX && lookPointerId == MotionEvent.INVALID_POINTER_ID) {
                    lookPointerId = pointerId
                    lastLookX = x
                    lastLookY = y
                    lookTouchActive = true
                    invalidate()
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val moveIndex = if (movePointerId != MotionEvent.INVALID_POINTER_ID) {
                    event.findPointerIndex(movePointerId)
                } else -1

                if (moveIndex >= 0) {
                    val x = event.getX(moveIndex)
                    val y = event.getY(moveIndex)
                    var dx = x - stickOriginX
                    var dy = y - stickOriginY
                    val dist = hypot(dx, dy)
                    if (dist > stickOuterRadiusPx) {
                        val scale = stickOuterRadiusPx / dist
                        dx *= scale
                        dy *= scale
                    }
                    stickThumbX = stickOriginX + dx
                    stickThumbY = stickOriginY + dy

                    val normMag = (dist / stickOuterRadiusPx).coerceIn(0f, 1f)
                    if (normMag < deadzoneFraction) {
                        stickSprintEngaged = false
                        listener?.onMoveStickChanged(0f, 0f)
                    } else {
                        val remapped = (normMag - deadzoneFraction) / (1f - deadzoneFraction)
                        val dirX = dx / dist.coerceAtLeast(1e-4f)
                        val dirY = dy / dist.coerceAtLeast(1e-4f)
                        val strafe = dirX * remapped
                        val forward = -dirY * remapped // Screen up (-Y) is forward (+1)
                        stickSprintEngaged = forward > 0.72f && remapped > 0.84f
                        listener?.onMoveStickChanged(strafe, forward)
                    }
                    invalidate()
                }

                val lookIndex = if (lookPointerId != MotionEvent.INVALID_POINTER_ID) {
                    event.findPointerIndex(lookPointerId)
                } else -1

                if (lookIndex >= 0) {
                    val x = event.getX(lookIndex)
                    val y = event.getY(lookIndex)
                    val dxDp = (x - lastLookX) / density
                    val dyDp = (y - lastLookY) / density
                    lastLookX = x
                    lastLookY = y
                    listener?.onLookSwipeDelta(
                        deltaYawRad = dxDp * lookSensitivityRadPerDp,
                        deltaPitchRad = dyDp * lookSensitivityRadPerDp
                    )
                    invalidate()
                }
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (actionMasked == MotionEvent.ACTION_CANCEL || pointerId == movePointerId) {
                    movePointerId = MotionEvent.INVALID_POINTER_ID
                    stickSprintEngaged = false
                    listener?.onMoveStickChanged(0f, 0f)
                    invalidate()
                }
                if (actionMasked == MotionEvent.ACTION_CANCEL || pointerId == lookPointerId) {
                    lookPointerId = MotionEvent.INVALID_POINTER_ID
                    lookTouchActive = false
                    invalidate()
                }
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Draw floating virtual joystick only while left thumb is active
        if (movePointerId != MotionEvent.INVALID_POINTER_ID) {
            canvas.drawCircle(stickOriginX, stickOriginY, stickOuterRadiusPx, outerFillPaint)
            canvas.drawCircle(
                stickOriginX,
                stickOriginY,
                stickOuterRadiusPx,
                if (stickSprintEngaged) sprintRingPaint else outerRingPaint
            )

            // Cardinal directional tactical ticks on stick ring
            val tickInner = stickOuterRadiusPx - 8f * density
            val tickOuter = stickOuterRadiusPx + 2f * density
            canvas.drawLine(stickOriginX, stickOriginY - tickInner, stickOriginX, stickOriginY - tickOuter, tickPaint)
            canvas.drawLine(stickOriginX, stickOriginY + tickInner, stickOriginX, stickOriginY + tickOuter, tickPaint)
            canvas.drawLine(stickOriginX - tickInner, stickOriginY, stickOriginX - tickOuter, stickOriginY, tickPaint)
            canvas.drawLine(stickOriginX + tickInner, stickOriginY, stickOriginX + tickOuter, stickOriginY, tickPaint)

            // Guide tether line from origin to thumb puck
            canvas.drawLine(stickOriginX, stickOriginY, stickThumbX, stickThumbY, tickPaint)

            // Thumb puck
            canvas.drawCircle(
                stickThumbX,
                stickThumbY,
                stickThumbRadiusPx,
                if (stickSprintEngaged) thumbSprintPaint else thumbFillPaint
            )
        }

        // Subtle cyan feedback halo under right-hand aim thumb
        if (lookTouchActive) {
            canvas.drawCircle(lastLookX, lastLookY, 22f * density, lookIndicatorPaint)
        }
    }
}
