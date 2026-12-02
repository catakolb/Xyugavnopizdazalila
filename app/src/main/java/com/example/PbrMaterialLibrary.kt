package com.example

import android.util.Log
import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.TextureSampler
import com.google.android.filament.filamat.MaterialBuilder
import java.nio.ByteBuffer

/**
 * Pre-compiled CPU payloads and procedural pixel arrays built on a background worker thread
 * so the main UI thread never stalls during app startup.
 */
class PreparedRenderAssets(
    val pbrMaterialBytes: ByteArray,
    val skylightMaterialBytes: ByteArray,
    val bodycamPostMaterialBytes: ByteArray?,
    val concreteFloorRaw: RawPbrTextureData,
    val concreteBlockRaw: RawPbrTextureData,
    val corrugatedContainerRaw: RawPbrTextureData,
    val hangarSteelRaw: RawPbrTextureData,
    val woodRaw: RawPbrTextureData,
    val tireRubberRaw: RawPbrTextureData
)

/**
 * Uploads pre-compiled Filament PBR, emissive, and optical Bodycam post-processing shaders
 * and procedural PBR texture sets to the active OpenGL ES Filament Engine.
 */
class PbrMaterialLibrary(
    private val engine: Engine,
    assets: PreparedRenderAssets
) {
    val pbrMaterial: Material
    val skylightMaterial: Material
    val bodycamPostMaterial: Material?

    private val texturesToDestroy = ArrayList<PbrTextureSet>()
    private val instancesToDestroy = ArrayList<MaterialInstance>()

    val concreteFloorTex: PbrTextureSet
    val concreteBlockTex: PbrTextureSet
    val corrugatedContainerTex: PbrTextureSet
    val hangarSteelTex: PbrTextureSet
    val woodTex: PbrTextureSet
    val tireRubberTex: PbrTextureSet

    private val linearMipRepeatSampler = TextureSampler(
        TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR,
        TextureSampler.MagFilter.LINEAR,
        TextureSampler.WrapMode.REPEAT
    ).apply {
        anisotropy = 4.0f
    }

    private val linearNoMipRepeatSampler = TextureSampler(
        TextureSampler.MinFilter.LINEAR,
        TextureSampler.MagFilter.LINEAR,
        TextureSampler.WrapMode.REPEAT
    )

    val postProcessSampler = TextureSampler(
        TextureSampler.MinFilter.LINEAR,
        TextureSampler.MagFilter.LINEAR,
        TextureSampler.WrapMode.CLAMP_TO_EDGE
    )

    init {
        pbrMaterial = buildMaterialFromBytes(assets.pbrMaterialBytes)
        skylightMaterial = buildMaterialFromBytes(assets.skylightMaterialBytes)
        bodycamPostMaterial = assets.bodycamPostMaterialBytes?.let { bytes ->
            runCatching { buildMaterialFromBytes(bytes) }
                .onFailure { Log.w(TAG, "Falling back to direct swapchain rendering (post-pass unavailable)", it) }
                .getOrNull()
        }

        concreteFloorTex = ProceduralTextureGenerator.upload(engine, assets.concreteFloorRaw).also { texturesToDestroy.add(it) }
        concreteBlockTex = ProceduralTextureGenerator.upload(engine, assets.concreteBlockRaw).also { texturesToDestroy.add(it) }
        corrugatedContainerTex = ProceduralTextureGenerator.upload(engine, assets.corrugatedContainerRaw).also { texturesToDestroy.add(it) }
        hangarSteelTex = ProceduralTextureGenerator.upload(engine, assets.hangarSteelRaw).also { texturesToDestroy.add(it) }
        woodTex = ProceduralTextureGenerator.upload(engine, assets.woodRaw).also { texturesToDestroy.add(it) }
        tireRubberTex = ProceduralTextureGenerator.upload(engine, assets.tireRubberRaw).also { texturesToDestroy.add(it) }
    }

    private fun buildMaterialFromBytes(bytes: ByteArray): Material {
        val direct = ByteBuffer.allocateDirect(bytes.size)
        direct.put(bytes)
        direct.flip()
        return Material.Builder().payload(direct, direct.remaining()).build(engine)
    }

    fun createPbrInstance(
        name: String,
        textureSet: PbrTextureSet,
        tintR: Float = 1f,
        tintG: Float = 1f,
        tintB: Float = 1f,
        uvScaleX: Float = 1f,
        uvScaleY: Float = 1f,
        roughnessFactor: Float = 1f,
        metallicFactor: Float = 1f
    ): MaterialInstance {
        val sampler = if (textureSet.hasMipmaps) linearMipRepeatSampler else linearNoMipRepeatSampler
        return pbrMaterial.createInstance(name).apply {
            setParameter("baseColorMap", textureSet.baseColor, sampler)
            setParameter("normalMap", textureSet.normal, sampler)
            setParameter("ormMap", textureSet.orm, sampler)
            setParameter("baseColorTint", tintR, tintG, tintB)
            setParameter("uvScale", uvScaleX, uvScaleY)
            setParameter("roughnessFactor", roughnessFactor)
            setParameter("metallicFactor", metallicFactor)
            instancesToDestroy.add(this)
        }
    }

    fun createSkylightInstance(r: Float, g: Float, b: Float): MaterialInstance {
        return skylightMaterial.createInstance("SkylightHDR").apply {
            setParameter("emissiveColor", r, g, b)
            instancesToDestroy.add(this)
        }
    }

    fun createPostProcessInstance(): MaterialInstance? {
        val postMat = bodycamPostMaterial ?: return null
        return postMat.createInstance("BodycamOptics").apply {
            setParameter("uTime", 0f)
            setParameter("uDistortion", 0.24f)
            setParameter("uChromaticAberration", 0.0042f)
            setParameter("uGrainStrength", 0.048f)
            setParameter("uVignetteStrength", 0.48f)
            instancesToDestroy.add(this)
        }
    }

    fun destroy() {
        for (mi in instancesToDestroy) {
            engine.destroyMaterialInstance(mi)
        }
        instancesToDestroy.clear()

        for (texSet in texturesToDestroy) {
            texSet.destroy(engine)
        }
        texturesToDestroy.clear()

        engine.destroyMaterial(pbrMaterial)
        engine.destroyMaterial(skylightMaterial)
        bodycamPostMaterial?.let { engine.destroyMaterial(it) }
    }

    companion object {
        private const val TAG = "PbrMaterialLibrary"
        private val materialBuilderLock = Any()
        @Volatile
        private var materialBuilderInitialized = false

        /**
         * Compiles all OpenGL ES mobile shader packages on a worker thread via filamat-android.
         * Uses TargetApi.OPENGL + Optimization.PREPROCESSOR for sub-second startup and broad
         * Android GPU/emulator compatibility (strips unsupported GLSL line directives).
         */
        fun compileMaterialsOnBackground(): Triple<ByteArray, ByteArray, ByteArray?> {
            synchronized(materialBuilderLock) {
                if (!materialBuilderInitialized) {
                    MaterialBuilder.init()
                    materialBuilderInitialized = true
                }
                val pbrBytes = compileLitPbrPayload()
                val skylightBytes = compileSkylightPayload()
                val postBytes = runCatching { compileBodycamPostPayload() }
                    .onFailure { Log.w(TAG, "Optical post-process shader compilation skipped", it) }
                    .getOrNull()
                return Triple(pbrBytes, skylightBytes, postBytes)
            }
        }

        private fun copyPackageBytes(buffer: ByteBuffer): ByteArray {
            val dup = buffer.duplicate()
            dup.rewind()
            val out = ByteArray(dup.remaining())
            dup.get(out)
            return out
        }

        private fun compileLitPbrPayload(): ByteArray {
            val pkg = MaterialBuilder()
                .platform(MaterialBuilder.Platform.MOBILE)
                .targetApi(MaterialBuilder.TargetApi.OPENGL)
                .name("BodycamPBR")
                .shading(MaterialBuilder.Shading.LIT)
                .require(MaterialBuilder.VertexAttribute.UV0)
                .samplerParameter(
                    MaterialBuilder.SamplerType.SAMPLER_2D,
                    MaterialBuilder.SamplerFormat.FLOAT,
                    MaterialBuilder.ParameterPrecision.DEFAULT,
                    "baseColorMap"
                )
                .samplerParameter(
                    MaterialBuilder.SamplerType.SAMPLER_2D,
                    MaterialBuilder.SamplerFormat.FLOAT,
                    MaterialBuilder.ParameterPrecision.DEFAULT,
                    "normalMap"
                )
                .samplerParameter(
                    MaterialBuilder.SamplerType.SAMPLER_2D,
                    MaterialBuilder.SamplerFormat.FLOAT,
                    MaterialBuilder.ParameterPrecision.DEFAULT,
                    "ormMap"
                )
                .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "baseColorTint")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT2, "uvScale")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "roughnessFactor")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "metallicFactor")
                .material(
                    """
                    void material(inout MaterialInputs material) {
                        vec2 uv = getUV0() * materialParams.uvScale;
                        material.normal = texture(materialParams_normalMap, uv).xyz * 2.0 - 1.0;
                        prepareMaterial(material);

                        vec4 albedo = texture(materialParams_baseColorMap, uv);
                        material.baseColor = vec4(albedo.rgb * materialParams.baseColorTint, 1.0);

                        vec3 orm = texture(materialParams_ormMap, uv).rgb;
                        material.ambientOcclusion = orm.r;
                        material.roughness = clamp(orm.g * materialParams.roughnessFactor, 0.08, 1.0);
                        material.metallic = clamp(orm.b * materialParams.metallicFactor, 0.0, 1.0);
                    }
                    """.trimIndent()
                )
                .optimization(MaterialBuilder.Optimization.PREPROCESSOR)
                .build()

            check(pkg.isValid) { "Failed to compile BodycamPBR material package" }
            return copyPackageBytes(pkg.buffer)
        }

        private fun compileSkylightPayload(): ByteArray {
            val pkg = MaterialBuilder()
                .platform(MaterialBuilder.Platform.MOBILE)
                .targetApi(MaterialBuilder.TargetApi.OPENGL)
                .name("HangarSkylightHDR")
                .shading(MaterialBuilder.Shading.UNLIT)
                .uniformParameter(MaterialBuilder.UniformType.FLOAT3, "emissiveColor")
                .material(
                    """
                    void material(inout MaterialInputs material) {
                        prepareMaterial(material);
                        material.baseColor = vec4(materialParams.emissiveColor, 1.0);
                    }
                    """.trimIndent()
                )
                .optimization(MaterialBuilder.Optimization.PREPROCESSOR)
                .build()

            check(pkg.isValid) { "Failed to compile HangarSkylightHDR material package" }
            return copyPackageBytes(pkg.buffer)
        }

        /**
         * Pure spec-compliant Filament ESSL optical post-processing shader:
         * - Brown-Conrady wide-angle Fisheye / barrel distortion with automatic edge-fill zoom
         * - Radial lateral RGB chromatic aberration
         * - Luminance-weighted dynamic CMOS sensor film grain (pure UV-seeded, no gl_FragCoord)
         * - Subtle scanlines & optical bezel vignette
         */
        private fun compileBodycamPostPayload(): ByteArray {
            val pkg = MaterialBuilder()
                .platform(MaterialBuilder.Platform.MOBILE)
                .targetApi(MaterialBuilder.TargetApi.OPENGL)
                .name("BodycamOpticalPost")
                .shading(MaterialBuilder.Shading.UNLIT)
                .require(MaterialBuilder.VertexAttribute.UV0)
                .culling(MaterialBuilder.CullingMode.NONE)
                .depthWrite(false)
                .depthCulling(false)
                .samplerParameter(
                    MaterialBuilder.SamplerType.SAMPLER_2D,
                    MaterialBuilder.SamplerFormat.FLOAT,
                    MaterialBuilder.ParameterPrecision.DEFAULT,
                    "colorBuffer"
                )
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "uTime")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "uDistortion")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "uChromaticAberration")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "uGrainStrength")
                .uniformParameter(MaterialBuilder.UniformType.FLOAT, "uVignetteStrength")
                .material(
                    """
                    void material(inout MaterialInputs material) {
                        prepareMaterial(material);
                        vec2 uv = getUV0();

                        vec2 centered = uv * 2.0 - 1.0;
                        float r2 = dot(centered, centered);
                        float r4 = r2 * r2;

                        float k1 = materialParams.uDistortion;
                        float k2 = k1 * 0.28;
                        float radialScale = 1.0 + k1 * r2 + k2 * r4;
                        float edgeComp = 1.0 / (1.0 + k1 * 0.42 + k2 * 0.18);
                        vec2 distCentered = centered * radialScale * edgeComp;
                        vec2 distUv = distCentered * 0.5 + 0.5;

                        vec2 caOffset = distCentered * (materialParams.uChromaticAberration * (0.35 + r2));
                        vec2 uvR = clamp(distUv + caOffset, vec2(0.001), vec2(0.999));
                        vec2 uvG = clamp(distUv, vec2(0.001), vec2(0.999));
                        vec2 uvB = clamp(distUv - caOffset, vec2(0.001), vec2(0.999));

                        float r = texture(materialParams_colorBuffer, uvR).r;
                        float g = texture(materialParams_colorBuffer, uvG).g;
                        float b = texture(materialParams_colorBuffer, uvB).b;
                        vec3 color = vec3(r, g, b);

                        // Pure UV-based CMOS high-ISO film grain (heavier in dark hangar shadows)
                        vec2 grainCoord = floor(uv * vec2(1280.0, 720.0));
                        vec3 p3 = fract(vec3(grainCoord.xyx) * 0.1031 + materialParams.uTime * 0.173);
                        p3 += dot(p3, p3.yzx + 33.33);
                        float noise = fract((p3.x + p3.y) * p3.z) - 0.5;
                        float luma = dot(color, vec3(0.299, 0.587, 0.114));
                        float shadowBoost = mix(1.45, 0.45, smoothstep(0.05, 0.65, luma));
                        color += vec3(noise * materialParams.uGrainStrength * shadowBoost);

                        // Subtle bodycam micro-scanline texture
                        float scan = 1.0 - 0.014 * sin(uv.y * 720.0 * 3.14159);
                        color *= scan;

                        // Elliptical optical lens vignette
                        vec2 vigCoord = centered * vec2(0.88, 1.02);
                        float vigDist = dot(vigCoord, vigCoord);
                        float vignette = 1.0 - smoothstep(0.45, 1.85, vigDist) * materialParams.uVignetteStrength;
                        color *= vignette;

                        // Smooth corner lens border falloff
                        vec2 borderFade = smoothstep(vec2(0.0), vec2(0.018), distUv) *
                                          smoothstep(vec2(0.0), vec2(0.018), vec2(1.0) - distUv);
                        color *= borderFade.x * borderFade.y;

                        material.baseColor = vec4(clamp(color, vec3(0.0), vec3(1.0)), 1.0);
                    }
                    """.trimIndent()
                )
                .optimization(MaterialBuilder.Optimization.PREPROCESSOR)
                .build()

            check(pkg.isValid) { "Failed to compile BodycamOpticalPost material package" }
            return copyPackageBytes(pkg.buffer)
        }
    }
}
