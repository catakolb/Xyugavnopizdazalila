package com.example

import android.os.Bundle
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Camera
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.KeyboardDoubleArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.example.ui.theme.BodycamOpsTheme
import com.example.ui.theme.TacticalAmber
import com.example.ui.theme.TacticalAmberContainer
import com.example.ui.theme.TacticalCyan
import com.example.ui.theme.TacticalCyanContainer
import com.example.ui.theme.TacticalObsidian
import com.example.ui.theme.TacticalOkGreen
import com.example.ui.theme.TacticalOutline
import com.example.ui.theme.TacticalRecRed
import com.example.ui.theme.TacticalSurface
import com.example.ui.theme.TacticalTextMuted
import com.example.ui.theme.TacticalTextPrimary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var bodycamRenderer: BodycamRenderer? = null
    private val telemetryState = MutableStateFlow(RendererTelemetry())
    private var initStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        configureImmersiveFullscreen()

        setContent {
            BodycamOpsTheme {
                val telemetry by telemetryState.collectAsState()
                BodycamViewportScreen(
                    telemetry = telemetry,
                    onAttachSurface = { surfaceView, touchView ->
                        if (!initStarted) {
                            initStarted = true
                            val renderer = BodycamRenderer(surfaceView) { updated ->
                                telemetryState.value = updated
                            }
                            touchView.listener = object : TouchControlsView.Listener {
                                override fun onMoveStickChanged(strafe: Float, forward: Float) {
                                    renderer.playerController.setMoveInput(strafe, forward)
                                }

                                override fun onLookSwipeDelta(deltaYawRad: Float, deltaPitchRad: Float) {
                                    renderer.playerController.addLookDelta(deltaYawRad, deltaPitchRad)
                                }
                            }
                            bodycamRenderer = renderer

                            // Compile shaders & synthesize PBR textures off the main thread so the app opens instantly
                            lifecycleScope.launch {
                                try {
                                    val prepared = renderer.prepareAssetsAsync()
                                    if (!isDestroyed && !isFinishing) {
                                        renderer.initializeOnMainThread(prepared)
                                    }
                                } catch (t: Throwable) {
                                    telemetryState.value = telemetryState.value.copy(
                                        isInitialized = false,
                                        errorMessage = "${t.javaClass.simpleName}: ${t.message ?: "Initialization failed"}"
                                    )
                                }
                            }
                        }
                    },
                    onToggleFlashlight = {
                        bodycamRenderer?.let { r ->
                            val next = !r.isFlashlightEnabled()
                            r.setFlashlightEnabled(next)
                            telemetryState.value = telemetryState.value.copy(isFlashlightOn = next)
                        }
                    },
                    onToggleCrouch = {
                        bodycamRenderer?.let { r ->
                            val crouched = r.playerController.toggleCrouch()
                            telemetryState.value = telemetryState.value.copy(isCrouched = crouched)
                        }
                    },
                    onToggleOptics = {
                        bodycamRenderer?.let { r ->
                            val next = !r.isOpticsEnabled()
                            r.setOpticsEnabled(next)
                            telemetryState.value = telemetryState.value.copy(isOpticsEnabled = r.isOpticsEnabled())
                        }
                    },
                    onResetSpawn = {
                        bodycamRenderer?.playerController?.resetSpawn()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        configureImmersiveFullscreen()
        bodycamRenderer?.onResume()
    }

    override fun onPause() {
        bodycamRenderer?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        bodycamRenderer?.destroy()
        bodycamRenderer = null
        super.onDestroy()
    }

    private fun configureImmersiveFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun BodycamViewportScreen(
    telemetry: RendererTelemetry,
    onAttachSurface: (SurfaceView, TouchControlsView) -> Unit,
    onToggleFlashlight: () -> Unit,
    onToggleCrouch: () -> Unit,
    onToggleOptics: () -> Unit,
    onResetSpawn: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TacticalObsidian)
    ) {
        // Native Filament SurfaceView + Low-latency Multi-Touch Controls Layer
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("filament_viewport"),
            factory = { ctx ->
                val container = FrameLayout(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                val surfaceView = SurfaceView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val touchView = TouchControlsView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                container.addView(surfaceView)
                container.addView(touchView)
                onAttachSurface(surfaceView, touchView)
                container
            }
        )

        // Subtle optical framing corner brackets
        BodycamViewfinderBrackets(modifier = Modifier.fillMaxSize())

        // Non-blocking tactical boot screen while shaders compile off the UI thread
        AnimatedVisibility(
            visible = !telemetry.isInitialized,
            enter = fadeIn(),
            exit = fadeOut(animationSpec = tween(260))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(TacticalObsidian.copy(alpha = 0.92f)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    if (telemetry.errorMessage == null) {
                        CircularProgressIndicator(
                            color = TacticalAmber,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(34.dp)
                        )
                        Text(
                            text = stringResource(R.string.hud_loading_shaders),
                            style = MaterialTheme.typography.labelMedium,
                            color = TacticalTextPrimary
                        )
                    } else {
                        Text(
                            text = "RENDERER DIAGNOSTIC",
                            style = MaterialTheme.typography.titleMedium,
                            color = TacticalRecRed
                        )
                        Text(
                            text = telemetry.errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = TacticalTextMuted
                        )
                    }
                }
            }
        }

        // Tactical Bodycam HUD Layer respecting notch/display cutouts & gesture insets
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            BodycamTimestampHeader(
                headingDegrees = telemetry.headingDegrees,
                isSprinting = telemetry.isSprinting,
                modifier = Modifier.align(Alignment.TopStart)
            )

            EngineTelemetryBadge(
                telemetry = telemetry,
                modifier = Modifier.align(Alignment.TopEnd)
            )

            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(bottom = 4.dp)
                    .alpha(0.65f),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.hud_hint_move),
                    style = MaterialTheme.typography.labelSmall,
                    color = TacticalTextMuted
                )
                Text(
                    text = "•",
                    style = MaterialTheme.typography.labelSmall,
                    color = TacticalTextMuted
                )
                Text(
                    text = stringResource(R.string.hud_hint_look),
                    style = MaterialTheme.typography.labelSmall,
                    color = TacticalTextMuted
                )
            }

            Column(
                modifier = Modifier.align(Alignment.BottomEnd),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TacticalMiniIconButton(
                        icon = Icons.Filled.Refresh,
                        contentDesc = stringResource(R.string.hud_cd_reset),
                        testTag = "reset_spawn_button",
                        onClick = onResetSpawn
                    )
                    TacticalToggleButton(
                        icon = Icons.Filled.Camera,
                        label = stringResource(
                            if (telemetry.isOpticsEnabled) R.string.hud_optics_on else R.string.hud_optics_off
                        ),
                        contentDesc = stringResource(R.string.hud_cd_optics),
                        active = telemetry.isOpticsEnabled,
                        activeAccent = TacticalCyan,
                        activeContainer = TacticalCyanContainer,
                        testTag = "optics_toggle_button",
                        onClick = onToggleOptics
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TacticalToggleButton(
                        icon = if (telemetry.isCrouched) Icons.Filled.KeyboardDoubleArrowDown else Icons.Filled.AccessibilityNew,
                        label = stringResource(
                            if (telemetry.isCrouched) R.string.hud_stance_crouch else R.string.hud_stance_stand
                        ),
                        contentDesc = stringResource(R.string.hud_cd_crouch),
                        active = telemetry.isCrouched,
                        activeAccent = TacticalCyan,
                        activeContainer = TacticalCyanContainer,
                        testTag = "crouch_toggle_button",
                        onClick = onToggleCrouch
                    )

                    TacticalToggleButton(
                        icon = if (telemetry.isFlashlightOn) Icons.Filled.FlashlightOn else Icons.Filled.FlashlightOff,
                        label = stringResource(
                            if (telemetry.isFlashlightOn) R.string.hud_flashlight_on else R.string.hud_flashlight_off
                        ),
                        contentDesc = stringResource(R.string.hud_cd_flashlight),
                        active = telemetry.isFlashlightOn,
                        activeAccent = TacticalAmber,
                        activeContainer = TacticalAmberContainer,
                        testTag = "flashlight_toggle_button",
                        onClick = onToggleFlashlight
                    )
                }
            }
        }
    }
}

@Composable
private fun BodycamTimestampHeader(
    headingDegrees: Int,
    isSprinting: Boolean,
    modifier: Modifier = Modifier
) {
    var timeString by remember { mutableStateOf(formatBodycamTimestamp()) }
    LaunchedEffect(Unit) {
        while (true) {
            timeString = formatBodycamTimestamp()
            delay(1000L)
        }
    }

    val pulseTransition = rememberInfiniteTransition(label = "rec_pulse")
    val recAlpha by pulseTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 720),
            repeatMode = RepeatMode.Reverse
        ),
        label = "rec_dot_alpha"
    )

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(TacticalSurface)
            .border(1.dp, TacticalOutline, RoundedCornerShape(6.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("bodycam_timestamp_header")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .alpha(recAlpha)
                    .clip(CircleShape)
                    .background(TacticalRecRed)
            )
            Text(
                text = stringResource(R.string.hud_rec_label),
                style = MaterialTheme.typography.labelMedium,
                color = TacticalRecRed
            )
            Text(
                text = timeString,
                style = MaterialTheme.typography.bodyMedium,
                color = TacticalTextPrimary
            )
        }

        Spacer(modifier = Modifier.height(3.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.hud_unit_id),
                style = MaterialTheme.typography.labelSmall,
                color = TacticalTextMuted
            )
            Text(
                text = "HDG %03d° %s".format(headingDegrees, headingToCardinal(headingDegrees)),
                style = MaterialTheme.typography.labelSmall,
                color = TacticalAmber
            )
            if (isSprinting) {
                Text(
                    text = stringResource(R.string.hud_sprint_indicator),
                    style = MaterialTheme.typography.labelSmall,
                    color = TacticalCyan
                )
            }
        }
    }
}

@Composable
private fun EngineTelemetryBadge(
    telemetry: RendererTelemetry,
    modifier: Modifier = Modifier
) {
    val fpsColor = when {
        telemetry.fps >= 50 -> TacticalOkGreen
        telemetry.fps >= 35 -> TacticalAmber
        else -> TacticalRecRed
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(TacticalSurface)
            .border(1.dp, TacticalOutline, RoundedCornerShape(6.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("engine_telemetry_badge"),
        horizontalAlignment = Alignment.End
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "${telemetry.fps} FPS",
                style = MaterialTheme.typography.labelMedium,
                color = fpsColor
            )
            Text(
                text = "MSAA 2x • 0.85x",
                style = MaterialTheme.typography.labelSmall,
                color = TacticalTextPrimary
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "${telemetry.drawCalls} DC • ${telemetry.instancedObjects} INST • ${stringResource(R.string.hud_sector_label)}",
            style = MaterialTheme.typography.labelSmall,
            color = TacticalTextMuted
        )
    }
}

@Composable
private fun TacticalToggleButton(
    icon: ImageVector,
    label: String,
    contentDesc: String,
    active: Boolean,
    activeAccent: Color,
    activeContainer: Color,
    testTag: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    val bgColor = if (active) activeContainer else TacticalSurface
    val borderColor = if (active) activeAccent else TacticalOutline
    val contentColor = if (active) activeAccent else TacticalTextPrimary

    Row(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .height(52.dp)
            .clip(shape)
            .background(bgColor)
            .border(1.5.dp, borderColor, shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = activeAccent),
                role = Role.Button,
                onClick = onClick
            )
            .semantics { contentDescription = contentDesc }
            .padding(horizontal = 14.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor
        )
    }
}

@Composable
private fun TacticalMiniIconButton(
    icon: ImageVector,
    contentDesc: String,
    testTag: String,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(shape)
            .background(TacticalSurface)
            .border(1.dp, TacticalOutline, shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = TacticalTextPrimary),
                role = Role.Button,
                onClick = onClick
            )
            .semantics { contentDescription = contentDesc }
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = TacticalTextMuted,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun BodycamViewfinderBrackets(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val margin = 22.dp.toPx()
        val arm = 18.dp.toPx()
        val stroke = 1.5.dp.toPx()
        val bracketColor = Color(0x40F0F4F8)

        drawLine(bracketColor, Offset(margin, margin), Offset(margin + arm, margin), stroke)
        drawLine(bracketColor, Offset(margin, margin), Offset(margin, margin + arm), stroke)
        drawLine(bracketColor, Offset(size.width - margin, margin), Offset(size.width - margin - arm, margin), stroke)
        drawLine(bracketColor, Offset(size.width - margin, margin), Offset(size.width - margin, margin + arm), stroke)
        drawLine(bracketColor, Offset(margin, size.height - margin), Offset(margin + arm, size.height - margin), stroke)
        drawLine(bracketColor, Offset(margin, size.height - margin), Offset(margin, size.height - margin - arm), stroke)
        drawLine(bracketColor, Offset(size.width - margin, size.height - margin), Offset(size.width - margin - arm, size.height - margin), stroke)
        drawLine(bracketColor, Offset(size.width - margin, size.height - margin), Offset(size.width - margin, size.height - margin - arm), stroke)

        drawCircle(
            color = Color(0x55F0F4F8),
            radius = 1.8.dp.toPx(),
            center = Offset(size.width * 0.5f, size.height * 0.5f)
        )
    }
}

private fun formatBodycamTimestamp(): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    return fmt.format(Date())
}

private fun headingToCardinal(deg: Int): String = when (((deg + 22) % 360) / 45) {
    0 -> "N"
    1 -> "NE"
    2 -> "E"
    3 -> "SE"
    4 -> "S"
    5 -> "SW"
    6 -> "W"
    else -> "NW"
}
