package com.example

import com.google.android.filament.Engine
import com.google.android.filament.Texture
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * CPU-side raw RGBA8 pixel buffers synthesized off the main thread before fast GPU upload.
 */
class RawPbrTextureData(
    val size: Int,
    val albedoRgba: ByteArray,
    val normalRgba: ByteArray,
    val ormRgba: ByteArray
)

/**
 * Packed PBR texture set for a single material family:
 * - [baseColor]: sRGB albedo (RGBA8)
 * - [normal]: Tangent-space normal map computed via Sobel gradient of heightfield (Linear RGBA8)
 * - [orm]: Packed Ambient Occlusion (R), Roughness (G), Metallic (B) (Linear RGBA8)
 */
data class PbrTextureSet(
    val baseColor: Texture,
    val normal: Texture,
    val orm: Texture,
    val hasMipmaps: Boolean
) {
    fun destroy(engine: Engine) {
        engine.destroyTexture(baseColor)
        engine.destroyTexture(normal)
        engine.destroyTexture(orm)
    }
}

/**
 * Synthesizes photorealistic tileable PBR texture sets completely in Kotlin
 * (CPU generation on background threads, GPU upload on Filament engine thread)
 * so the prototype launches instantly with zero external image assets.
 */
object ProceduralTextureGenerator {

    private const val TEX_SIZE = 256

    fun upload(engine: Engine, raw: RawPbrTextureData): PbrTextureSet {
        val (baseColorTex, mipAlbedo) = create2dTexture(engine, raw.size, Texture.InternalFormat.SRGB8_A8, raw.albedoRgba)
        val (normalTex, mipNormal) = create2dTexture(engine, raw.size, Texture.InternalFormat.RGBA8, raw.normalRgba)
        val (ormTex, mipOrm) = create2dTexture(engine, raw.size, Texture.InternalFormat.RGBA8, raw.ormRgba)
        return PbrTextureSet(
            baseColor = baseColorTex,
            normal = normalTex,
            orm = ormTex,
            hasMipmaps = mipAlbedo && mipNormal && mipOrm
        )
    }

    fun generateConcreteFloorRaw(): RawPbrTextureData {
        val n = TEX_SIZE
        val albedo = ByteArray(n * n * 4)
        val orm = ByteArray(n * n * 4)
        val height = FloatArray(n * n)

        for (y in 0 until n) {
            val v = y.toFloat() / n
            for (x in 0 until n) {
                val u = x.toFloat() / n
                val idx = y * n + x

                val macro = fbmTileable(u, v, 4f, 11)
                val micro = fbmTileable(u, v, 24f, 37)
                val fine = hash2(x, y, 73)

                val seamX = minDistToGrid(u, 2f)
                val seamY = minDistToGrid(v, 2f)
                val seamMask = smoothstep(0.004f, 0.016f, minOf(seamX, seamY))

                val oilNoise = fbmTileable(u + 0.31f, v + 0.17f, 3f, 97)
                val dampPatch = smoothstep(0.60f, 0.74f, oilNoise)

                val crackField = abs(fbmTileable(u, v, 6f, 131) - 0.5f)
                val crackMask = smoothstep(0.008f, 0.025f, crackField)

                val h = (0.55f + (macro - 0.5f) * 0.25f + (micro - 0.5f) * 0.18f + (fine - 0.5f) * 0.08f) *
                    (0.45f + 0.55f * seamMask) * (0.65f + 0.35f * crackMask)
                height[idx] = h

                val baseVal = (0.31f + macro * 0.14f + micro * 0.07f + fine * 0.03f) *
                    (0.55f + 0.45f * seamMask) * (0.72f + 0.28f * crackMask) *
                    (1.0f - dampPatch * 0.30f)

                writeRgba(albedo, idx, (baseVal * 0.96f).coerceIn(0f, 1f), (baseVal * 0.98f).coerceIn(0f, 1f), (baseVal * 1.01f).coerceIn(0f, 1f))

                val ao = (0.78f + 0.22f * seamMask) * (0.82f + 0.18f * crackMask)
                val roughness = lerp(0.84f + (micro - 0.5f) * 0.14f, 0.22f, dampPatch).coerceIn(0.15f, 0.98f)
                writeRgba(orm, idx, ao, roughness, 0.02f)
            }
        }

        return RawPbrTextureData(n, albedo, heightToNormalRgba(height, n, 3.6f), orm)
    }

    fun generateConcreteBlockRaw(): RawPbrTextureData {
        val n = TEX_SIZE
        val albedo = ByteArray(n * n * 4)
        val orm = ByteArray(n * n * 4)
        val height = FloatArray(n * n)

        for (y in 0 until n) {
            val v = y.toFloat() / n
            for (x in 0 until n) {
                val u = x.toFloat() / n
                val idx = y * n + x

                val macro = fbmTileable(u, v, 5f, 203)
                val pores = fbmTileable(u, v, 28f, 211)
                val pit = if (pores < 0.26f) 0.55f else 1.0f
                val formLine = smoothstep(0.01f, 0.03f, minDistToGrid(v, 3f))
                val stain = smoothstep(0.45f, 0.85f, fbmTileable(u * 2f, v * 0.5f, 4f, 229))

                height[idx] = (0.5f + (macro - 0.5f) * 0.30f + (pores - 0.5f) * 0.22f) * pit * (0.78f + 0.22f * formLine)

                val tone = (0.42f + macro * 0.15f - stain * 0.09f) * (0.82f + 0.18f * pit) * (0.86f + 0.14f * formLine)
                writeRgba(albedo, idx, tone * 0.97f, tone * 0.97f, tone * 0.94f)

                val ao = (0.72f + 0.28f * pit) * (0.84f + 0.16f * formLine)
                val rough = (0.86f + (1f - pit) * 0.12f).coerceIn(0.55f, 0.98f)
                writeRgba(orm, idx, ao, rough, 0.0f)
            }
        }
        return RawPbrTextureData(n, albedo, heightToNormalRgba(height, n, 4.2f), orm)
    }

    fun generateCorrugatedContainerRaw(): RawPbrTextureData {
        val n = TEX_SIZE
        val albedo = ByteArray(n * n * 4)
        val orm = ByteArray(n * n * 4)
        val height = FloatArray(n * n)

        for (y in 0 until n) {
            val v = y.toFloat() / n
            for (x in 0 until n) {
                val u = x.toFloat() / n
                val idx = y * n + x

                val wave = sin(u * 2.0 * PI * 10.0).toFloat()
                val rib = (wave * 1.45f).coerceIn(-1f, 1f) * 0.5f + 0.5f

                val rustNoise = fbmTileable(u, v, 6f, 307)
                val fineRust = fbmTileable(u, v, 20f, 313)
                val rustMask = smoothstep(0.55f, 0.72f, rustNoise * 0.75f + fineRust * 0.25f + (1f - v) * 0.14f)
                val scratch = smoothstep(0.76f, 0.88f, fbmTileable(u * 1.5f, v * 5f, 12f, 331))

                height[idx] = rib * 0.78f + (fineRust - 0.5f) * 0.14f + rustMask * 0.08f

                val paintLuma = 0.78f + rib * 0.16f - (1f - rib) * 0.08f + scratch * 0.12f
                val r = lerp(paintLuma, 0.42f + fineRust * 0.14f, rustMask).coerceIn(0f, 1f)
                val g = lerp(paintLuma, 0.20f + fineRust * 0.07f, rustMask).coerceIn(0f, 1f)
                val b = lerp(paintLuma, 0.12f + fineRust * 0.04f, rustMask).coerceIn(0f, 1f)
                writeRgba(albedo, idx, r, g, b)

                val ao = (0.70f + 0.30f * rib) * (1f - rustMask * 0.15f)
                val rough = lerp(0.42f - scratch * 0.14f, 0.88f, rustMask).coerceIn(0.20f, 0.96f)
                val metal = lerp(0.76f + scratch * 0.18f, 0.18f, rustMask).coerceIn(0.05f, 0.98f)
                writeRgba(orm, idx, ao, rough, metal)
            }
        }
        return RawPbrTextureData(n, albedo, heightToNormalRgba(height, n, 6.5f), orm)
    }

    fun generateHangarSteelRaw(): RawPbrTextureData {
        val n = TEX_SIZE
        val albedo = ByteArray(n * n * 4)
        val orm = ByteArray(n * n * 4)
        val height = FloatArray(n * n)

        for (y in 0 until n) {
            val v = y.toFloat() / n
            for (x in 0 until n) {
                val u = x.toFloat() / n
                val idx = y * n + x

                val panelSeamX = smoothstep(0.006f, 0.018f, minDistToGrid(u, 4f))
                val panelSeamY = smoothstep(0.006f, 0.018f, minDistToGrid(v, 2f))
                val seam = minOf(panelSeamX, panelSeamY)

                val brushed = fbmTileable(u * 0.6f, v * 4.0f, 10f, 409)
                val grime = fbmTileable(u, v, 5f, 421)
                val rib = (sin(u * 2.0 * PI * 16.0).toFloat() * 0.5f + 0.5f) * 0.25f

                height[idx] = (0.45f + rib + (brushed - 0.5f) * 0.12f) * (0.45f + 0.55f * seam)

                val base = (0.20f + brushed * 0.08f - grime * 0.06f) * (0.6f + 0.4f * seam)
                writeRgba(albedo, idx, base * 0.92f, base * 0.97f, base * 1.05f)

                val ao = 0.65f + 0.35f * seam
                val rough = (0.46f + grime * 0.34f).coerceIn(0.28f, 0.92f)
                val metal = (0.82f - grime * 0.35f).coerceIn(0.25f, 0.95f)
                writeRgba(orm, idx, ao, rough, metal)
            }
        }
        return RawPbrTextureData(n, albedo, heightToNormalRgba(height, n, 4.0f), orm)
    }

    fun generateWeatheredWoodRaw(): RawPbrTextureData {
        val n = TEX_SIZE
        val albedo = ByteArray(n * n * 4)
        val orm = ByteArray(n * n * 4)
        val height = FloatArray(n * n)

        for (y in 0 until n) {
            val v = y.toFloat() / n
            val plankIndex = floor(v * 6f).toInt()
            for (x in 0 until n) {
                val u = x.toFloat() / n
                val idx = y * n + x

                val plankSeed = plankIndex * 31 + 503
                val grainWarp = fbmTileable(u, v, 3f, plankSeed) * 0.14f
                val grain = sin((v * 42f + grainWarp * 28f) * 2f * PI.toFloat()) * 0.5f + 0.5f
                val fiber = fbmTileable(u * 0.5f, v * 4.5f, 16f, plankSeed + 7)
                val plankGap = smoothstep(0.012f, 0.032f, minDistToGrid(v, 6f))
                val plankTone = 0.85f + hash2(plankIndex, 3, 521) * 0.25f

                height[idx] = (0.48f + grain * 0.18f + (fiber - 0.5f) * 0.20f) * (0.35f + 0.65f * plankGap)

                val luma = (0.36f + grain * 0.12f + fiber * 0.09f) * plankTone * (0.45f + 0.55f * plankGap)
                writeRgba(albedo, idx, luma * 1.18f, luma * 0.90f, luma * 0.58f)

                val ao = 0.60f + 0.40f * plankGap
                val rough = (0.78f + (1f - grain) * 0.14f).coerceIn(0.65f, 0.96f)
                writeRgba(orm, idx, ao, rough, 0.0f)
            }
        }
        return RawPbrTextureData(n, albedo, heightToNormalRgba(height, n, 3.8f), orm)
    }

    fun generateTireRubberRaw(): RawPbrTextureData {
        val n = TEX_SIZE
        val albedo = ByteArray(n * n * 4)
        val orm = ByteArray(n * n * 4)
        val height = FloatArray(n * n)

        for (y in 0 until n) {
            val v = y.toFloat() / n
            for (x in 0 until n) {
                val u = x.toFloat() / n
                val idx = y * n + x

                val centeredV = abs(v - 0.5f) * 2.0f
                val chevron = sin((u * 14f + centeredV * 1.6f) * 2f * PI.toFloat())
                val treadBlock = smoothstep(-0.25f, 0.20f, chevron)
                val centerGroove = smoothstep(0.04f, 0.09f, abs(v - 0.5f))
                val microRubber = hash2(x, y, 619)
                val dust = fbmTileable(u, v, 8f, 641)

                val treadHeight = treadBlock * centerGroove
                height[idx] = 0.25f + treadHeight * 0.65f + microRubber * 0.08f

                val dustFactor = (1f - treadHeight) * dust * 0.10f
                val base = 0.065f + treadHeight * 0.03f + dustFactor
                writeRgba(albedo, idx, base * 1.02f, base * 1.0f, base * 0.98f)

                val ao = 0.50f + 0.50f * treadHeight
                val rough = (0.88f + (1f - treadHeight) * 0.08f).coerceIn(0.80f, 0.98f)
                writeRgba(orm, idx, ao, rough, 0.0f)
            }
        }
        return RawPbrTextureData(n, albedo, heightToNormalRgba(height, n, 7.0f), orm)
    }

    private fun create2dTexture(
        engine: Engine,
        size: Int,
        format: Texture.InternalFormat,
        rgba: ByteArray
    ): Pair<Texture, Boolean> {
        val canMipmap = Texture.isTextureFormatMipmappable(engine, format)
        val mipLevels = if (canMipmap) 1 + (31 - Integer.numberOfLeadingZeros(size)) else 1
        val texture = Texture.Builder()
            .width(size)
            .height(size)
            .levels(mipLevels)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(format)
            .build(engine)

        val direct = ByteBuffer.allocateDirect(rgba.size)
        direct.put(rgba)
        direct.flip()

        val pbd = Texture.PixelBufferDescriptor(
            direct,
            Texture.Format.RGBA,
            Texture.Type.UBYTE
        )
        texture.setImage(engine, 0, pbd)
        if (canMipmap) {
            texture.generateMipmaps(engine)
        }
        return texture to canMipmap
    }

    private fun heightToNormalRgba(height: FloatArray, size: Int, strength: Float): ByteArray {
        val out = ByteArray(size * size * 4)
        val mask = size - 1
        for (y in 0 until size) {
            val ym = (y - 1) and mask
            val yp = (y + 1) and mask
            for (x in 0 until size) {
                val xm = (x - 1) and mask
                val xp = (x + 1) and mask

                val tl = height[ym * size + xm]
                val t = height[ym * size + x]
                val tr = height[ym * size + xp]
                val l = height[y * size + xm]
                val r = height[y * size + xp]
                val bl = height[yp * size + xm]
                val b = height[yp * size + x]
                val br = height[yp * size + xp]

                val dx = (tr + 2f * r + br) - (tl + 2f * l + bl)
                val dy = (bl + 2f * b + br) - (tl + 2f * t + tr)

                var nx = -dx * strength
                var ny = -dy * strength
                var nz = 1.0f
                val invLen = 1.0f / sqrt(nx * nx + ny * ny + nz * nz)
                nx *= invLen; ny *= invLen; nz *= invLen

                writeRgba(out, y * size + x, nx * 0.5f + 0.5f, ny * 0.5f + 0.5f, nz * 0.5f + 0.5f)
            }
        }
        return out
    }

    private fun writeRgba(dst: ByteArray, pixelIndex: Int, r: Float, g: Float, b: Float) {
        val o = pixelIndex * 4
        dst[o] = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        dst[o + 1] = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        dst[o + 2] = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        dst[o + 3] = 255.toByte()
    }

    private fun fbmTileable(u: Float, v: Float, period: Float, seed: Int): Float {
        var amp = 0.55f
        var freq = period
        var sum = 0f
        var norm = 0f
        for (oct in 0 until 3) {
            sum += valueNoiseTileable(u * freq, v * freq, freq.toInt().coerceAtLeast(1), seed + oct * 19) * amp
            norm += amp
            freq *= 2f
            amp *= 0.5f
        }
        return sum / norm
    }

    private fun valueNoiseTileable(x: Float, y: Float, period: Int, seed: Int): Float {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val fx = x - xi
        val fy = y - yi
        val sx = fx * fx * (3f - 2f * fx)
        val sy = fy * fy * (3f - 2f * fy)

        val x0 = ((xi % period) + period) % period
        val x1 = (x0 + 1) % period
        val y0 = ((yi % period) + period) % period
        val y1 = (y0 + 1) % period

        val v00 = hash2(x0, y0, seed)
        val v10 = hash2(x1, y0, seed)
        val v01 = hash2(x0, y1, seed)
        val v11 = hash2(x1, y1, seed)

        val a = lerp(v00, v10, sx)
        val b = lerp(v01, v11, sx)
        return lerp(a, b, sy)
    }

    private fun hash2(x: Int, y: Int, seed: Int): Float {
        var h = x * 374761393 + y * 668265263 + seed * 1442695041
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0x7FFFFFFF).toFloat() / 0x7FFFFFFF.toFloat()
    }

    private fun minDistToGrid(t: Float, cells: Float): Float {
        val f = (t * cells) - floor(t * cells)
        return minOf(f, 1f - f)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
