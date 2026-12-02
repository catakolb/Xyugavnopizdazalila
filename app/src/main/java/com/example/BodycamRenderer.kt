package com.example

import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceView
import com.google.android.filament.Camera
import com.google.android.filament.ColorGrading
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderTarget
import com.google.android.filament.RenderableManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.Skybox
import com.google.android.filament.SwapChain
import com.google.android.filament.Texture
import com.google.android.filament.ToneMapper
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.utils.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.max

/**
 * Live telemetry & lifecycle status exposed from [BodycamRenderer] to the Compose tactical HUD.
 */
data class RendererTelemetry(
    val fps: Int = 60,
    val drawCalls: Int = 0,
    val instancedObjects: Int = 0,
    val renderWidth: Int = 0,
    val renderHeight: Int = 0,
    val headingDegrees: Int = 90,
    val isCrouched: Boolean = false,
    val isSprinting: Boolean = false,
    val isFlashlightOn: Boolean = true,
    val isOpticsEnabled: Boolean = true,
    val isInitialized: Boolean = false,
    val errorMessage: String? = null
)

/**
 * Native Google Filament PBR renderer engineered for instant launch and stable 60 FPS on mobile GPUs:
 * - Off-thread shader compilation & procedural PBR texture synthesis (zero UI-thread freeze/ANR)
 * - Explicit OpenGL ES 3.0 backend matching compiled shaders + safe null-guarded DisplayHelper
 * - 0.85x offscreen RenderTarget for Bodycam optical distortion/CA/grain pass, or direct 0.72x-0.85x
 *   Dynamic Resolution pass when RAW CAM is toggled
 * - MSAA 2x, Frustum Culling, 1024x1024 PCF soft shadows, ACES Tone Mapping, Bloom, Vignette
 * - Directional roof-skylight sun + Spherical Harmonics IBL + Dynamic shadow-casting Tactical Flashlight
 */
class BodycamRenderer(
    private val surfaceView: SurfaceView,
    private val onTelemetryUpdate: (RendererTelemetry) -> Unit
) {
    companion object {
        private const val TAG = "BodycamRenderer"
        private const val RENDER_SCALE = 0.85f
        private const val FLASHLIGHT_INTENSITY_LUX = 320_000.0f
        private const val SKYLIGHT_INTENSITY_LUX = 26_000.0f
        private const val BODYCAM_VERTICAL_FOV_DEG = 72.0
    }

    val physicsWorld = PhysicsWorld()
    val playerController = PlayerController(physicsWorld)

    private var engine: Engine? = null
    private var renderer: Renderer? = null
    private var uiHelper: UiHelper? = null
    private var displayHelper: DisplayHelper? = null

    // Primary 3D PBR Pass
    private var mainScene: Scene? = null
    private var mainView: View? = null
    private var mainCamera: Camera? = null
    private var mainCameraEntity = 0

    // Optional Secondary Fullscreen Optical Bodycam Pass
    private var postScene: Scene? = null
    private var postView: View? = null
    private var postCamera: Camera? = null
    private var postCameraEntity = 0
    private var postQuadEntity = 0
    private var postQuadMesh: ProceduralMesh? = null
    private var postMaterialInstance: MaterialInstance? = null

    // Offscreen 0.85x COLOR-only RenderTarget (used when Optics pass is active)
    private var offscreenColorTex: Texture? = null
    private var offscreenRenderTarget: RenderTarget? = null
    private var offscreenWidth = 0
    private var offscreenHeight = 0
    private var surfaceWidth = 0
    private var surfaceHeight = 0

    // Scene resources
    private var materialLibrary: PbrMaterialLibrary? = null
    private var hangarLevel: BuiltHangarLevel? = null
    private var colorGrading: ColorGrading? = null
    private var indirectLight: IndirectLight? = null
    private var skybox: Skybox? = null
    private var sunLightEntity = 0
    private var flashlightEntity = 0

    private var swapChain: SwapChain? = null
    private val choreographer = Choreographer.getInstance()
    private var isInitialized = false
    private var isRunning = false
    private var isDestroyed = false

    @Volatile
    private var flashlightEnabled = true
    @Volatile
    private var opticsEnabled = true
    @Volatile
    private var opticsModeDirty = false

    private var lastFrameNanos = 0L
    private var elapsedSeconds = 0f
    private var fpsFrameCount = 0
    private var fpsAccumNanos = 0L
    private var currentFps = 60
    private var lastHudDispatchNanos = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isRunning || isDestroyed) return
            choreographer.postFrameCallback(this)
            renderFrame(frameTimeNanos)
        }
    }

    /**
     * Stage 1 (Background Thread): Compiles OpenGL ES shaders via filamat-android and
     * synthesizes all 6 procedural PBR texture families in parallel with zero main-thread lag.
     */
    suspend fun prepareAssetsAsync(): PreparedRenderAssets = withContext(Dispatchers.Default) {
        coroutineScope {
            val shadersDeferred = async { PbrMaterialLibrary.compileMaterialsOnBackground() }
            val floorDeferred = async { ProceduralTextureGenerator.generateConcreteFloorRaw() }
            val blockDeferred = async { ProceduralTextureGenerator.generateConcreteBlockRaw() }
            val containerDeferred = async { ProceduralTextureGenerator.generateCorrugatedContainerRaw() }
            val steelDeferred = async { ProceduralTextureGenerator.generateHangarSteelRaw() }
            val woodDeferred = async { ProceduralTextureGenerator.generateWeatheredWoodRaw() }
            val tireDeferred = async { ProceduralTextureGenerator.generateTireRubberRaw() }

            val (pbrBytes, skylightBytes, postBytes) = shadersDeferred.await()
            PreparedRenderAssets(
                pbrMaterialBytes = pbrBytes,
                skylightMaterialBytes = skylightBytes,
                bodycamPostMaterialBytes = postBytes,
                concreteFloorRaw = floorDeferred.await(),
                concreteBlockRaw = blockDeferred.await(),
                corrugatedContainerRaw = containerDeferred.await(),
                hangarSteelRaw = steelDeferred.await(),
                woodRaw = woodDeferred.await(),
                tireRubberRaw = tireDeferred.await()
            )
        }
    }

    /**
     * Stage 2 (Main Thread): Initializes Filament OpenGL ES Engine, uploads pre-built shaders &
     * textures, constructs the 60x40x12m Hangar, and binds UiHelper to SurfaceView.
     */
    fun initializeOnMainThread(assets: PreparedRenderAssets) {
        if (isDestroyed || isInitialized) return
        try {
            Filament.init()
            Utils.init()

            val eng = Engine.Builder()
                .backend(Engine.Backend.OPENGL)
                .build()
            engine = eng
            val rend = eng.createRenderer()
            renderer = rend
            val dispHelper = DisplayHelper(surfaceView.context)
            displayHelper = dispHelper

            val mScene = eng.createScene()
            val mView = eng.createView()
            mainScene = mScene
            mainView = mView

            mainCameraEntity = EntityManager.get().create()
            val mCam = eng.createCamera(mainCameraEntity)
            mCam.setExposure(2.8f, 1.0f / 60.0f, 320.0f)
            mainCamera = mCam

            mView.scene = mScene
            mView.camera = mCam

            configureMainViewOptimizationsAndPostProcessing(eng, mView)

            val matLib = PbrMaterialLibrary(eng, assets)
            materialLibrary = matLib
            hangarLevel = HangarLevelBuilder.build(eng, mScene, matLib, physicsWorld)

            setupHangarLighting(eng, mScene)
            setupBodycamPostPass(eng, matLib)

            if (postMaterialInstance == null) {
                opticsEnabled = false
            }

            uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK).apply {
                renderCallback = object : UiHelper.RendererCallback {
                    override fun onNativeWindowChanged(surface: Surface) {
                        if (isDestroyed) return
                        swapChain?.let { eng.destroySwapChain(it) }
                        swapChain = eng.createSwapChain(surface)
                        val currentDisplay = surfaceView.display
                        if (currentDisplay != null) {
                            dispHelper.attach(rend, currentDisplay)
                        } else {
                            surfaceView.post {
                                if (!isDestroyed) {
                                    surfaceView.display?.let { dispHelper.attach(rend, it) }
                                }
                            }
                        }
                    }

                    override fun onDetachedFromSurface() {
                        dispHelper.detach()
                        swapChain?.let {
                            eng.destroySwapChain(it)
                            eng.flushAndWait()
                            swapChain = null
                        }
                    }

                    override fun onResized(width: Int, height: Int) {
                        if (isDestroyed) return
                        handleSurfaceResize(width, height)
                    }
                }
                attachTo(surfaceView)
            }

            isInitialized = true
            dispatchTelemetry(playerController.update(0.016f), force = true)
            onResume()
        } catch (t: Throwable) {
            Log.e(TAG, "Filament initialization failed", t)
            onTelemetryUpdate(
                RendererTelemetry(
                    isInitialized = false,
                    errorMessage = "${t.javaClass.simpleName}: ${t.message ?: "OpenGL ES 3.0 init error"}"
                )
            )
        }
    }

    private fun configureMainViewOptimizationsAndPostProcessing(eng: Engine, mView: View) {
        mView.setShadowingEnabled(true)
        mView.setShadowType(View.ShadowType.PCF)
        mView.isPostProcessingEnabled = true

        // MSAA 2x instead of heavy 4x for mobile GPU tile memory efficiency
        mView.multiSampleAntiAliasingOptions = mView.multiSampleAntiAliasingOptions.apply {
            enabled = true
            sampleCount = 2
        }

        // Disable expensive SSAO; procedural ORM ambient occlusion + PCF shadows preserve 60 FPS
        mView.ambientOcclusionOptions = mView.ambientOcclusionOptions.apply {
            enabled = false
        }

        // ACES Tone Mapping + cool desaturated tactical Bodycam Color Grading
        colorGrading = ColorGrading.Builder()
            .toneMapper(ToneMapper.ACES())
            .whiteBalance(-0.08f, 0.02f)
            .contrast(1.08f)
            .saturation(0.86f)
            .nightAdaptation(0.18f)
            .build(eng)
        mView.colorGrading = colorGrading

        // Subtle Bloom for specular flashlight highlights and HDR roof skylights
        mView.bloomOptions = mView.bloomOptions.apply {
            enabled = true
            strength = 0.14f
            threshold = true
            levels = 5
            lensFlare = false
        }

        // Native Filament Vignette
        mView.vignetteOptions = mView.vignetteOptions.apply {
            enabled = true
            midPoint = 0.56f
            roundness = 0.45f
            feather = 0.55f
            color = floatArrayOf(0.0f, 0.0f, 0.0f, 0.35f)
        }
    }

    private fun setupHangarLighting(eng: Engine, mScene: Scene) {
        skybox = Skybox.Builder()
            .color(0.02f, 0.026f, 0.035f, 1.0f)
            .build(eng)
        mScene.skybox = skybox

        val shBands = floatArrayOf(
            0.22f, 0.25f, 0.31f,
            0.14f, 0.16f, 0.20f,
            0.06f, 0.07f, 0.09f,
            -0.02f, -0.02f, -0.02f,
            0.01f, 0.01f, 0.02f,
            0.02f, 0.02f, 0.03f,
            0.04f, 0.05f, 0.06f,
            -0.01f, -0.01f, -0.01f,
            0.01f, 0.01f, 0.01f
        )
        indirectLight = IndirectLight.Builder()
            .irradiance(3, shBands)
            .intensity(4_800.0f)
            .build(eng)
        mScene.indirectLight = indirectLight

        // 1. Directional Skylight from high clerestory roof windows (1024x1024 PCF soft shadows)
        sunLightEntity = EntityManager.get().create()
        val sunShadowOpts = LightManager.ShadowOptions().apply {
            mapSize = 1024
            shadowCascades = 2
            shadowFar = 40.0f
            shadowFarHint = 34.0f
            constantBias = 0.002f
            normalBias = 0.65f
            stable = true
        }
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(0.76f, 0.85f, 0.98f)
            .intensity(SKYLIGHT_INTENSITY_LUX)
            .direction(0.24f, -0.78f, -0.58f)
            .castShadows(true)
            .shadowOptions(sunShadowOpts)
            .build(eng, sunLightEntity)
        mScene.addEntity(sunLightEntity)

        // 2. Dynamic Shadow-Casting Tactical Flashlight (SpotLight attached to Bodycam rig)
        flashlightEntity = EntityManager.get().create()
        val flashShadowOpts = LightManager.ShadowOptions().apply {
            mapSize = 1024
            shadowNearHint = 0.35f
            shadowFarHint = 32.0f
            constantBias = 0.0012f
            normalBias = 0.5f
        }
        LightManager.Builder(LightManager.Type.SPOT)
            .color(1.0f, 0.96f, 0.88f)
            .intensity(FLASHLIGHT_INTENSITY_LUX)
            .position(0f, 1.5f, 0f)
            .direction(1f, 0f, 0f)
            .falloff(34.0f)
            .spotLightCone(
                (13.0 * PI / 180.0).toFloat(),
                (29.0 * PI / 180.0).toFloat()
            )
            .castShadows(true)
            .shadowOptions(flashShadowOpts)
            .build(eng, flashlightEntity)
        mScene.addEntity(flashlightEntity)
    }

    private fun setupBodycamPostPass(eng: Engine, matLib: PbrMaterialLibrary) {
        val postMatInst = matLib.createPostProcessInstance() ?: return
        postMaterialInstance = postMatInst

        val pScene = eng.createScene()
        val pView = eng.createView()
        postScene = pScene
        postView = pView

        postCameraEntity = EntityManager.get().create()
        val pCam = eng.createCamera(postCameraEntity)
        pCam.setProjection(Camera.Projection.ORTHO, -1.0, 1.0, -1.0, 1.0, -1.0, 1.0)
        postCamera = pCam

        pView.scene = pScene
        pView.camera = pCam
        pView.isPostProcessingEnabled = false
        pView.setShadowingEnabled(false)

        val quadMesh = MeshFactory.createFullscreenTriangleMesh(eng)
        postQuadMesh = quadMesh

        postQuadEntity = EntityManager.get().create()
        RenderableManager.Builder(1)
            .boundingBox(quadMesh.boundingBox)
            .geometry(
                0,
                RenderableManager.PrimitiveType.TRIANGLES,
                quadMesh.vertexBuffer,
                quadMesh.indexBuffer,
                0,
                quadMesh.indexCount
            )
            .material(0, postMatInst)
            .culling(false)
            .castShadows(false)
            .receiveShadows(false)
            .build(eng, postQuadEntity)
        pScene.addEntity(postQuadEntity)
    }

    private fun handleSurfaceResize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        surfaceWidth = width
        surfaceHeight = height

        val aspect = width.toDouble() / height.toDouble()
        mainCamera?.setProjection(
            BODYCAM_VERTICAL_FOV_DEG,
            aspect,
            0.12,
            95.0,
            Camera.Fov.VERTICAL
        )

        applyRenderTargetConfiguration()
    }

    /**
     * Switches cleanly between:
     * - OPTICS ON: 0.85x offscreen COLOR RenderTarget -> Fullscreen Fisheye + CA + Film Grain pass
     * - RAW CAM: Direct SwapChain rendering with Filament Dynamic Resolution (0.72x..0.85x)
     */
    private fun applyRenderTargetConfiguration() {
        val eng = engine ?: return
        val mView = mainView ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return

        val useTwoPassOptics = opticsEnabled && postMaterialInstance != null && postView != null
        if (useTwoPassOptics) {
            postView?.viewport = Viewport(0, 0, surfaceWidth, surfaceHeight)

            val targetW = max(128, (surfaceWidth * RENDER_SCALE).toInt())
            val targetH = max(128, (surfaceHeight * RENDER_SCALE).toInt())

            if (targetW != offscreenWidth || targetH != offscreenHeight || offscreenRenderTarget == null) {
                destroyOffscreenTarget()
                offscreenWidth = targetW
                offscreenHeight = targetH

                val colorTex = Texture.Builder()
                    .width(targetW)
                    .height(targetH)
                    .levels(1)
                    .sampler(Texture.Sampler.SAMPLER_2D)
                    .format(Texture.InternalFormat.RGBA8)
                    .usage(Texture.Usage.COLOR_ATTACHMENT or Texture.Usage.SAMPLEABLE)
                    .build(eng)

                val rt = RenderTarget.Builder()
                    .texture(RenderTarget.AttachmentPoint.COLOR, colorTex)
                    .build(eng)

                offscreenColorTex = colorTex
                offscreenRenderTarget = rt
                materialLibrary?.let { lib ->
                    postMaterialInstance?.setParameter("colorBuffer", colorTex, lib.postProcessSampler)
                }
            }

            // Offscreen target already enforces 0.85x render scale; avoid DynamicResolution conflict on custom RT
            mView.dynamicResolutionOptions = mView.dynamicResolutionOptions.apply {
                enabled = false
            }
            mView.renderTarget = offscreenRenderTarget
            mView.viewport = Viewport(0, 0, offscreenWidth, offscreenHeight)
        } else {
            mView.renderTarget = null
            mView.viewport = Viewport(0, 0, surfaceWidth, surfaceHeight)
            mView.dynamicResolutionOptions = mView.dynamicResolutionOptions.apply {
                enabled = true
                homogeneousScaling = true
                minScale = 0.72f
                maxScale = RENDER_SCALE
                quality = View.QualityLevel.MEDIUM
            }
            offscreenWidth = (surfaceWidth * RENDER_SCALE).toInt()
            offscreenHeight = (surfaceHeight * RENDER_SCALE).toInt()
        }
        opticsModeDirty = false
    }

    fun setFlashlightEnabled(enabled: Boolean) {
        flashlightEnabled = enabled
    }

    fun isFlashlightEnabled(): Boolean = flashlightEnabled

    fun setOpticsEnabled(enabled: Boolean) {
        opticsEnabled = enabled && (postMaterialInstance != null)
        opticsModeDirty = true
    }

    fun isOpticsEnabled(): Boolean = opticsEnabled

    fun onResume() {
        if (isDestroyed || !isInitialized) return
        if (!isRunning) {
            isRunning = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    fun onPause() {
        isRunning = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun renderFrame(frameTimeNanos: Long) {
        val eng = engine ?: return
        val rend = renderer ?: return
        val mView = mainView ?: return
        val mCam = mainCamera ?: return
        val chain = swapChain ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return

        if (opticsModeDirty) {
            applyRenderTargetConfiguration()
        }

        val dtSec = if (lastFrameNanos == 0L) {
            0.016f
        } else {
            ((frameTimeNanos - lastFrameNanos) * 1e-9f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNanos = frameTimeNanos
        elapsedSeconds += dtSec

        val pose = playerController.update(dtSec)

        mCam.lookAt(
            pose.eyeX.toDouble(), pose.eyeY.toDouble(), pose.eyeZ.toDouble(),
            pose.targetX.toDouble(), pose.targetY.toDouble(), pose.targetZ.toDouble(),
            pose.upX.toDouble(), pose.upY.toDouble(), pose.upZ.toDouble()
        )

        val lm = eng.lightManager
        val flashInst = lm.getInstance(flashlightEntity)
        if (flashInst != 0) {
            lm.setPosition(flashInst, pose.flashPosX, pose.flashPosY, pose.flashPosZ)
            lm.setDirection(flashInst, pose.flashDirX, pose.flashDirY, pose.flashDirZ)
            lm.setIntensity(flashInst, if (flashlightEnabled) FLASHLIGHT_INTENSITY_LUX else 0.0f)
        }

        val useTwoPass = opticsEnabled && offscreenRenderTarget != null && postView != null
        if (useTwoPass) {
            postMaterialInstance?.setParameter("uTime", elapsedSeconds % 1000.0f)
        }

        try {
            if (rend.beginFrame(chain, frameTimeNanos)) {
                rend.render(mView)
                if (useTwoPass) {
                    postView?.let { rend.render(it) }
                }
                rend.endFrame()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Render frame error", t)
            onPause()
            onTelemetryUpdate(
                RendererTelemetry(
                    isInitialized = false,
                    errorMessage = "${t.javaClass.simpleName}: ${t.message ?: "Frame render failed"}"
                )
            )
            return
        }

        fpsFrameCount++
        if (fpsAccumNanos == 0L) {
            fpsAccumNanos = frameTimeNanos
        } else {
            val windowNanos = frameTimeNanos - fpsAccumNanos
            if (windowNanos >= 500_000_000L) {
                currentFps = ((fpsFrameCount * 1_000_000_000.0) / windowNanos).toInt().coerceIn(1, 120)
                fpsFrameCount = 0
                fpsAccumNanos = frameTimeNanos
            }
        }

        if (frameTimeNanos - lastHudDispatchNanos >= 80_000_000L) {
            lastHudDispatchNanos = frameTimeNanos
            dispatchTelemetry(pose, force = false)
        }
    }

    private fun dispatchTelemetry(pose: CameraPose, force: Boolean) {
        if (!force && isDestroyed) return
        val level = hangarLevel
        val postExtraDc = if (opticsEnabled && postView != null) 1 else 0
        onTelemetryUpdate(
            RendererTelemetry(
                fps = currentFps,
                drawCalls = (level?.drawCallCount ?: 0) + postExtraDc,
                instancedObjects = level?.totalInstancedObjects ?: 0,
                renderWidth = offscreenWidth,
                renderHeight = offscreenHeight,
                headingDegrees = pose.headingDegrees,
                isCrouched = pose.isCrouched,
                isSprinting = pose.isSprinting,
                isFlashlightOn = flashlightEnabled,
                isOpticsEnabled = opticsEnabled,
                isInitialized = true,
                errorMessage = null
            )
        )
    }

    private fun destroyOffscreenTarget() {
        val eng = engine ?: return
        offscreenRenderTarget?.let { eng.destroyRenderTarget(it) }
        offscreenColorTex?.let { eng.destroyTexture(it) }
        offscreenRenderTarget = null
        offscreenColorTex = null
    }

    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        onPause()

        uiHelper?.detach()
        uiHelper = null

        val eng = engine ?: return
        destroyOffscreenTarget()

        val mScene = mainScene
        if (mScene != null) {
            hangarLevel?.destroy(eng, mScene)
        }
        hangarLevel = null

        val em = EntityManager.get()
        postScene?.let { pScene ->
            if (postQuadEntity != 0) {
                pScene.removeEntity(postQuadEntity)
                eng.destroyEntity(postQuadEntity)
                em.destroy(postQuadEntity)
                postQuadEntity = 0
            }
        }
        postQuadMesh?.destroy(eng)
        postQuadMesh = null

        if (mScene != null) {
            if (sunLightEntity != 0) {
                mScene.removeEntity(sunLightEntity)
                eng.destroyEntity(sunLightEntity)
                em.destroy(sunLightEntity)
                sunLightEntity = 0
            }
            if (flashlightEntity != 0) {
                mScene.removeEntity(flashlightEntity)
                eng.destroyEntity(flashlightEntity)
                em.destroy(flashlightEntity)
                flashlightEntity = 0
            }
        }

        indirectLight?.let { eng.destroyIndirectLight(it) }
        skybox?.let { eng.destroySkybox(it) }
        colorGrading?.let { eng.destroyColorGrading(it) }
        materialLibrary?.destroy()

        if (mainCameraEntity != 0) {
            eng.destroyCameraComponent(mainCameraEntity)
            em.destroy(mainCameraEntity)
            mainCameraEntity = 0
        }
        if (postCameraEntity != 0) {
            eng.destroyCameraComponent(postCameraEntity)
            em.destroy(postCameraEntity)
            postCameraEntity = 0
        }

        mainView?.let { eng.destroyView(it) }
        postView?.let { eng.destroyView(it) }
        mainScene?.let { eng.destroyScene(it) }
        postScene?.let { eng.destroyScene(it) }
        renderer?.let { eng.destroyRenderer(it) }
        swapChain?.let { eng.destroySwapChain(it) }
        eng.destroy()

        engine = null
        renderer = null
        mainView = null
        postView = null
        mainScene = null
        postScene = null
        swapChain = null
    }
}
