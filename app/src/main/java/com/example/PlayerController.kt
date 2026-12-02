package com.example

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Snapshot of the Bodycam player rig for the current rendered frame.
 * Contains exact eye coordinates, forward/up camera basis (including head-bob,
 * breathing, look sway, and strafe roll), plus an inertially lagged tactical flashlight rig.
 */
data class CameraPose(
    val eyeX: Float,
    val eyeY: Float,
    val eyeZ: Float,
    val targetX: Float,
    val targetY: Float,
    val targetZ: Float,
    val upX: Float,
    val upY: Float,
    val upZ: Float,
    val flashPosX: Float,
    val flashPosY: Float,
    val flashPosZ: Float,
    val flashDirX: Float,
    val flashDirY: Float,
    val flashDirZ: Float,
    val headingDegrees: Int,
    val speedMetersPerSec: Float,
    val isCrouched: Boolean,
    val isSprinting: Boolean
)

/**
 * First-person tactical Bodycam physics & camera controller:
 * - Exponentially smoothed capsule locomotion with PhysicsWorld AABB sliding collision
 * - Damped touch-look yaw/pitch rotation with realistic rotational inertia sway
 * - Speed-dependent dual-frequency chest/head-bobbing + micro footstep impact dip
 * - Organic idle breathing oscillation when stationary
 * - Dynamic strafe & turn banking roll inertia
 * - Smooth crouch height interpolation with overhead headroom validation
 * - Inertially lagged shoulder/weapon tactical flashlight direction for realistic shadows
 */
class PlayerController(
    private val physicsWorld: PhysicsWorld
) {
    companion object {
        private const val SPAWN_X = -25.0f
        private const val SPAWN_Z = 0.0f
        private const val SPAWN_YAW_RAD = (-PI * 0.5).toFloat() // Facing +X down the central hangar lane

        private const val CAPSULE_RADIUS = 0.42f
        private const val STANDING_HEIGHT = 1.75f
        private const val CROUCH_HEIGHT = 1.05f
        private const val STANDING_EYE_Y = 1.54f // Tactical chest/shoulder bodycam height
        private const val CROUCH_EYE_Y = 0.92f

        private const val WALK_SPEED = 3.65f
        private const val SPRINT_SPEED = 5.65f
        private const val CROUCH_SPEED = 2.05f

        private const val MAX_PITCH_RAD = (76.0 * PI / 180.0).toFloat()
        private const val LOOK_DAMPING = 18.0f
        private const val MOVE_ACCEL = 11.5f
        private const val MOVE_FRICTION = 13.0f
    }

    // World position & horizontal velocity
    private var posX = SPAWN_X
    private var posZ = SPAWN_Z
    private var velX = 0f
    private var velZ = 0f

    // Target vs damped camera Euler angles (radians)
    private var targetYaw = SPAWN_YAW_RAD
    private var targetPitch = -0.04f
    private var yaw = SPAWN_YAW_RAD
    private var pitch = -0.04f

    // Inertial flashlight angles (trails bodycam slightly for authentic rig feel)
    private var flashYaw = SPAWN_YAW_RAD
    private var flashPitch = -0.04f

    // Crouch state & smooth eye height
    private var crouchRequested = false
    private var currentEyeY = STANDING_EYE_Y

    // Procedural bodycam animation accumulators
    private var bobPhase = 0f
    private var breathPhase = 0f
    private var currentRoll = 0f
    private var swayPitchOffset = 0f
    private var swayYawOffset = 0f

    // Normalized touch input (thread-safe volatile writes from UI thread)
    @Volatile
    private var moveInputX = 0f // -1 left, +1 right
    @Volatile
    private var moveInputY = 0f // -1 backward, +1 forward

    private val lookLock = Any()
    private var pendingLookYaw = 0f
    private var pendingLookPitch = 0f

    private val collisionOut = FloatArray(2)

    fun setMoveInput(strafe: Float, forward: Float) {
        moveInputX = strafe.coerceIn(-1f, 1f)
        moveInputY = forward.coerceIn(-1f, 1f)
    }

    fun addLookDelta(deltaYawRad: Float, deltaPitchRad: Float) {
        synchronized(lookLock) {
            pendingLookYaw += deltaYawRad
            pendingLookPitch += deltaPitchRad
        }
    }

    fun toggleCrouch(): Boolean {
        val next = !crouchRequested
        if (!next) {
            // Verify headroom before standing back up
            val clear = physicsWorld.hasVerticalClearance(posX, posZ, CAPSULE_RADIUS, 0f, STANDING_HEIGHT)
            if (clear) {
                crouchRequested = false
            }
        } else {
            crouchRequested = true
        }
        return crouchRequested
    }

    fun isCrouched(): Boolean = crouchRequested

    fun resetSpawn() {
        posX = SPAWN_X
        posZ = SPAWN_Z
        velX = 0f
        velZ = 0f
        targetYaw = SPAWN_YAW_RAD
        targetPitch = -0.04f
        yaw = SPAWN_YAW_RAD
        pitch = -0.04f
        flashYaw = SPAWN_YAW_RAD
        flashPitch = -0.04f
        crouchRequested = false
        currentEyeY = STANDING_EYE_Y
        currentRoll = 0f
        swayPitchOffset = 0f
        swayYawOffset = 0f
        synchronized(lookLock) {
            pendingLookYaw = 0f
            pendingLookPitch = 0f
        }
    }

    /**
     * Advances bodycam locomotion, collision, head-bobbing, breathing, roll inertia,
     * and tactical flashlight lag for [dtSec] seconds.
     */
    fun update(dtSec: Float): CameraPose {
        val dt = dtSec.coerceIn(0.0005f, 0.05f)

        // 1. Consume pending look swipe deltas
        val dYaw: Float
        val dPitch: Float
        synchronized(lookLock) {
            dYaw = pendingLookYaw
            dPitch = pendingLookPitch
            pendingLookYaw = 0f
            pendingLookPitch = 0f
        }
        targetYaw -= dYaw
        targetPitch = (targetPitch - dPitch).coerceIn(-MAX_PITCH_RAD, MAX_PITCH_RAD)

        val prevYaw = yaw
        val prevPitch = pitch

        // Smooth exponential look damping
        val lookAlpha = 1f - exp(-LOOK_DAMPING * dt)
        yaw += (targetYaw - yaw) * lookAlpha
        pitch += (targetPitch - pitch) * lookAlpha

        val yawVelocity = (yaw - prevYaw) / dt
        val pitchVelocity = (pitch - prevPitch) / dt

        // 2. Smooth inertial sway during fast camera pans
        val swayAlpha = 1f - exp(-9.5f * dt)
        val desiredSwayYaw = (-yawVelocity * 0.016f).coerceIn(-0.045f, 0.045f)
        val desiredSwayPitch = (-pitchVelocity * 0.014f).coerceIn(-0.035f, 0.035f)
        swayYawOffset += (desiredSwayYaw - swayYawOffset) * swayAlpha
        swayPitchOffset += (desiredSwayPitch - swayPitchOffset) * swayAlpha

        // 3. Horizontal movement basis from yaw (OpenGL/Filament right-handed: yaw=0 looks down -Z)
        val fwdX = -sin(yaw)
        val fwdZ = -cos(yaw)
        val rightX = cos(yaw)
        val rightZ = -sin(yaw)

        val inStrafe = moveInputX
        val inForward = moveInputY
        val stickMag = hypot(inStrafe, inForward).coerceIn(0f, 1f)
        val isSprinting = !crouchRequested && inForward > 0.72f && stickMag > 0.84f

        val maxSpeed = when {
            crouchRequested -> CROUCH_SPEED
            isSprinting -> SPRINT_SPEED
            else -> WALK_SPEED
        }

        val wishDirX = rightX * inStrafe + fwdX * inForward
        val wishDirZ = rightZ * inStrafe + fwdZ * inForward
        val wishLen = hypot(wishDirX, wishDirZ)
        val normWishX = if (wishLen > 1e-4f) wishDirX / wishLen else 0f
        val normWishZ = if (wishLen > 1e-4f) wishDirZ / wishLen else 0f

        val targetVelX = normWishX * (maxSpeed * stickMag)
        val targetVelZ = normWishZ * (maxSpeed * stickMag)
        val accelRate = if (stickMag > 0.04f) MOVE_ACCEL else MOVE_FRICTION
        val velAlpha = 1f - exp(-accelRate * dt)

        velX += (targetVelX - velX) * velAlpha
        velZ += (targetVelZ - velZ) * velAlpha

        // 4. Capsule-vs-AABB sliding collision resolution
        val activeCapsuleHeight = if (crouchRequested) CROUCH_HEIGHT else STANDING_HEIGHT
        val proposedX = posX + velX * dt
        val proposedZ = posZ + velZ * dt
        physicsWorld.resolveCapsuleXZ(
            targetX = proposedX,
            targetZ = proposedZ,
            radius = CAPSULE_RADIUS,
            capsuleBottomY = 0f,
            capsuleHeight = activeCapsuleHeight,
            outPos = collisionOut
        )
        val actualMoveX = collisionOut[0] - posX
        val actualMoveZ = collisionOut[1] - posZ
        posX = collisionOut[0]
        posZ = collisionOut[1]

        val actualSpeed = hypot(actualMoveX, actualMoveZ) / dt

        // 5. Smooth Crouch Eye-Height Transition
        val targetEye = if (crouchRequested) CROUCH_EYE_Y else STANDING_EYE_Y
        val crouchAlpha = 1f - exp(-10.5f * dt)
        currentEyeY += (targetEye - currentEyeY) * crouchAlpha

        // 6. Bodycam Procedural Head-Bobbing + Organic Idle Breathing
        breathPhase += dt * 1.65f
        val idleBreathY = sin(breathPhase) * 0.0085f
        val idleBreathPitch = sin(breathPhase * 0.85f) * 0.0032f
        val idleBreathYaw = cos(breathPhase * 0.62f) * 0.0022f

        val speedNorm = (actualSpeed / WALK_SPEED).coerceIn(0f, 1.65f)
        val bobFreq = when {
            crouchRequested -> 7.2f
            isSprinting -> 12.2f
            else -> 9.4f
        }
        if (speedNorm > 0.08f) {
            bobPhase += dt * bobFreq * (0.65f + 0.35f * speedNorm)
        } else {
            // Gently settle phase toward neutral rest
            bobPhase += dt * 1.5f
        }

        val stanceBobScale = if (crouchRequested) 0.55f else 1.0f
        val bobAmpY = (0.042f * speedNorm * stanceBobScale).coerceAtMost(0.075f)
        val bobAmpX = (0.026f * speedNorm * stanceBobScale).coerceAtMost(0.046f)
        // Sharp micro-dip at footstep contact gives real chest-mounted bodycam gait feel
        val stepSin = sin(bobPhase * 2f)
        val bobY = stepSin * bobAmpY - (stepSin * stepSin) * 0.012f * speedNorm * stanceBobScale
        val bobX = cos(bobPhase) * bobAmpX
        val bobRoll = sin(bobPhase) * (0.014f * speedNorm * stanceBobScale)
        val bobPitchJolt = cos(bobPhase * 2f) * (0.0075f * speedNorm * stanceBobScale)

        // 7. Strafe & Turn Roll Inertia
        val localStrafeSpeed = velX * rightX + velZ * rightZ
        val strafeRollTarget = (-localStrafeSpeed / WALK_SPEED) * 0.044f
        val turnRollTarget = (yawVelocity * 0.018f).coerceIn(-0.032f, 0.032f)
        val desiredRoll = (strafeRollTarget + turnRollTarget + bobRoll).coerceIn(-0.072f, 0.072f)
        val rollAlpha = 1f - exp(-9.0f * dt)
        currentRoll += (desiredRoll - currentRoll) * rollAlpha

        // 8. Compose Final Bodycam Eye Position & Orthonormal Orientation
        val finalYaw = yaw + swayYawOffset + idleBreathYaw
        val finalPitch = (pitch + swayPitchOffset + idleBreathPitch + bobPitchJolt)
            .coerceIn(-MAX_PITCH_RAD, MAX_PITCH_RAD)

        val cosP = cos(finalPitch)
        val sinP = sin(finalPitch)
        val sinY = sin(finalYaw)
        val cosY = cos(finalYaw)

        val lookDirX = -sinY * cosP
        val lookDirY = sinP
        val lookDirZ = -cosY * cosP

        val camRightX = cosY
        val camRightZ = -sinY

        val eyeX = posX + camRightX * bobX
        val eyeY = currentEyeY + bobY + idleBreathY
        val eyeZ = posZ + camRightZ * bobX

        // Compute rolled Up vector from world up (0,1,0) rotated around lookDir by currentRoll
        val baseUpX = sinY * sinP
        val baseUpY = cosP
        val baseUpZ = cosY * sinP
        val cosR = cos(currentRoll)
        val sinR = sin(currentRoll)
        val upX = baseUpX * cosR + camRightX * sinR
        val upY = baseUpY * cosR
        val upZ = baseUpZ * cosR + camRightZ * sinR

        // 9. Inertially Lagged Tactical Flashlight Rig (mounted slightly lower-right of chest lens)
        val flashAlpha = 1f - exp(-11.0f * dt)
        flashYaw += (yaw - flashYaw) * flashAlpha
        flashPitch += (pitch - flashPitch) * flashAlpha

        val fCosP = cos(flashPitch)
        val fSinP = sin(flashPitch)
        val fDirX = -sin(flashYaw) * fCosP
        val fDirY = fSinP
        val fDirZ = -cos(flashYaw) * fCosP

        // Normalize flash direction defensively
        val fLen = sqrt(fDirX * fDirX + fDirY * fDirY + fDirZ * fDirZ).coerceAtLeast(1e-5f)

        val flashPosX = eyeX + camRightX * 0.16f + lookDirX * 0.12f
        val flashPosY = eyeY - 0.12f
        val flashPosZ = eyeZ + camRightZ * 0.16f + lookDirZ * 0.12f

        // Compass heading [0..359] where 0° = North (-Z), 90° = East (+X)
        val rawDeg = ((-finalYaw * 180.0 / PI) % 360.0).toInt()
        val headingDeg = if (rawDeg < 0) rawDeg + 360 else rawDeg

        return CameraPose(
            eyeX = eyeX,
            eyeY = eyeY,
            eyeZ = eyeZ,
            targetX = eyeX + lookDirX,
            targetY = eyeY + lookDirY,
            targetZ = eyeZ + lookDirZ,
            upX = upX,
            upY = upY,
            upZ = upZ,
            flashPosX = flashPosX,
            flashPosY = flashPosY,
            flashPosZ = flashPosZ,
            flashDirX = fDirX / fLen,
            flashDirY = fDirY / fLen,
            flashDirZ = fDirZ / fLen,
            headingDegrees = headingDeg,
            speedMetersPerSec = abs(actualSpeed),
            isCrouched = crouchRequested,
            isSprinting = isSprinting && actualSpeed > WALK_SPEED * 1.05f
        )
    }
}
