package com.example

import com.google.android.filament.Box
import com.google.android.filament.Engine
import com.google.android.filament.IndexBuffer
import com.google.android.filament.VertexBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Container holding Filament GPU mesh buffers and local bounding box for frustum culling.
 */
data class ProceduralMesh(
    val vertexBuffer: VertexBuffer,
    val indexBuffer: IndexBuffer,
    val indexCount: Int,
    val boundingBox: Box
) {
    fun destroy(engine: Engine) {
        engine.destroyVertexBuffer(vertexBuffer)
        engine.destroyIndexBuffer(indexBuffer)
    }
}

/**
 * World-space instance transform for static GPU-batched instancing.
 */
data class InstanceTransform(
    val x: Float,
    val y: Float,
    val z: Float,
    val yawDeg: Float = 0f
)

/**
 * Reusable CPU mesh template that can be either uploaded directly as a single renderable
 * or stamped across N [InstanceTransform]s into one combined GPU draw call with exact
 * quaternion-rotated TBN tangent frames for physically accurate normal mapping.
 */
class MeshTemplate(
    val positions: FloatArray,
    val tangents: FloatArray,
    val uvs: FloatArray,
    val indices: IntArray,
    val minX: Float, val minY: Float, val minZ: Float,
    val maxX: Float, val maxY: Float, val maxZ: Float
) {
    val vertexCount: Int get() = positions.size / 3

    fun uploadSingle(engine: Engine): ProceduralMesh =
        MeshFactory.uploadRawBuffers(
            engine = engine,
            positions = positions,
            tangents = tangents,
            uvs = uvs,
            indices = indices,
            minX = minX, minY = minY, minZ = minZ,
            maxX = maxX, maxY = maxY, maxZ = maxZ
        )
}

/**
 * Generates procedural 3D meshes with exact orthonormal TBN tangent-frame quaternions
 * required by Filament PBR normal mapping, plus world-scaled UV0 coordinates and
 * single-draw-call instanced geometry batching for mobile 60 FPS optimization.
 */
object MeshFactory {

    private class MeshBuilder {
        private val positions = ArrayList<Float>(512)
        private val tangents = ArrayList<Float>(512)
        private val uvs = ArrayList<Float>(256)
        private val indices = ArrayList<Int>(512)

        private var minX = Float.POSITIVE_INFINITY
        private var minY = Float.POSITIVE_INFINITY
        private var minZ = Float.POSITIVE_INFINITY
        private var maxX = Float.NEGATIVE_INFINITY
        private var maxY = Float.NEGATIVE_INFINITY
        private var maxZ = Float.NEGATIVE_INFINITY

        fun addVertex(
            px: Float, py: Float, pz: Float,
            tx: Float, ty: Float, tz: Float,
            bx: Float, by: Float, bz: Float,
            nx: Float, ny: Float, nz: Float,
            u: Float, v: Float
        ): Int {
            val idx = positions.size / 3
            positions.add(px); positions.add(py); positions.add(pz)

            if (px < minX) minX = px
            if (py < minY) minY = py
            if (pz < minZ) minZ = pz
            if (px > maxX) maxX = px
            if (py > maxY) maxY = py
            if (pz > maxZ) maxZ = pz

            val q = packTbnQuaternion(tx, ty, tz, bx, by, bz, nx, ny, nz)
            tangents.add(q[0]); tangents.add(q[1]); tangents.add(q[2]); tangents.add(q[3])
            uvs.add(u); uvs.add(v)
            return idx
        }

        fun addQuad(
            p0: FloatArray, p1: FloatArray, p2: FloatArray, p3: FloatArray,
            tx: Float, ty: Float, tz: Float,
            bx: Float, by: Float, bz: Float,
            nx: Float, ny: Float, nz: Float,
            uScale: Float, vScale: Float
        ) {
            val i0 = addVertex(p0[0], p0[1], p0[2], tx, ty, tz, bx, by, bz, nx, ny, nz, 0f, 0f)
            val i1 = addVertex(p1[0], p1[1], p1[2], tx, ty, tz, bx, by, bz, nx, ny, nz, uScale, 0f)
            val i2 = addVertex(p2[0], p2[1], p2[2], tx, ty, tz, bx, by, bz, nx, ny, nz, uScale, vScale)
            val i3 = addVertex(p3[0], p3[1], p3[2], tx, ty, tz, bx, by, bz, nx, ny, nz, 0f, vScale)
            indices.add(i0); indices.add(i1); indices.add(i2)
            indices.add(i0); indices.add(i2); indices.add(i3)
        }

        fun addTriangle(i0: Int, i1: Int, i2: Int) {
            indices.add(i0); indices.add(i1); indices.add(i2)
        }

        fun addSubBox(
            cx: Float, cy: Float, cz: Float,
            w: Float, h: Float, d: Float,
            uvPerMeter: Float = 0.5f,
            inward: Boolean = false
        ) {
            val hx = w * 0.5f
            val hy = h * 0.5f
            val hz = d * 0.5f
            val x0 = cx - hx; val x1 = cx + hx
            val y0 = cy - hy; val y1 = cy + hy
            val z0 = cz - hz; val z1 = cz + hz

            val uw = w * uvPerMeter
            val uh = h * uvPerMeter
            val ud = d * uvPerMeter

            if (!inward) {
                addQuad(
                    floatArrayOf(x0, y0, z1), floatArrayOf(x1, y0, z1),
                    floatArrayOf(x1, y1, z1), floatArrayOf(x0, y1, z1),
                    1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, uw, uh
                )
                addQuad(
                    floatArrayOf(x1, y0, z0), floatArrayOf(x0, y0, z0),
                    floatArrayOf(x0, y1, z0), floatArrayOf(x1, y1, z0),
                    -1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -1f, uw, uh
                )
                addQuad(
                    floatArrayOf(x1, y0, z1), floatArrayOf(x1, y0, z0),
                    floatArrayOf(x1, y1, z0), floatArrayOf(x1, y1, z1),
                    0f, 0f, -1f, 0f, 1f, 0f, 1f, 0f, 0f, ud, uh
                )
                addQuad(
                    floatArrayOf(x0, y0, z0), floatArrayOf(x0, y0, z1),
                    floatArrayOf(x0, y1, z1), floatArrayOf(x0, y1, z0),
                    0f, 0f, 1f, 0f, 1f, 0f, -1f, 0f, 0f, ud, uh
                )
                addQuad(
                    floatArrayOf(x0, y1, z1), floatArrayOf(x1, y1, z1),
                    floatArrayOf(x1, y1, z0), floatArrayOf(x0, y1, z0),
                    1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f, uw, ud
                )
                addQuad(
                    floatArrayOf(x0, y0, z0), floatArrayOf(x1, y0, z0),
                    floatArrayOf(x1, y0, z1), floatArrayOf(x0, y0, z1),
                    1f, 0f, 0f, 0f, 0f, 1f, 0f, -1f, 0f, uw, ud
                )
            } else {
                addQuad(
                    floatArrayOf(x1, y0, z1), floatArrayOf(x0, y0, z1),
                    floatArrayOf(x0, y1, z1), floatArrayOf(x1, y1, z1),
                    -1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, -1f, uw, uh
                )
                addQuad(
                    floatArrayOf(x0, y0, z0), floatArrayOf(x1, y0, z0),
                    floatArrayOf(x1, y1, z0), floatArrayOf(x0, y1, z0),
                    1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, uw, uh
                )
                addQuad(
                    floatArrayOf(x1, y0, z0), floatArrayOf(x1, y0, z1),
                    floatArrayOf(x1, y1, z1), floatArrayOf(x1, y1, z0),
                    0f, 0f, 1f, 0f, 1f, 0f, -1f, 0f, 0f, ud, uh
                )
                addQuad(
                    floatArrayOf(x0, y0, z1), floatArrayOf(x0, y0, z0),
                    floatArrayOf(x0, y1, z0), floatArrayOf(x0, y1, z1),
                    0f, 0f, -1f, 0f, 1f, 0f, 1f, 0f, 0f, ud, uh
                )
                addQuad(
                    floatArrayOf(x0, y1, z0), floatArrayOf(x1, y1, z0),
                    floatArrayOf(x1, y1, z1), floatArrayOf(x0, y1, z1),
                    1f, 0f, 0f, 0f, 0f, 1f, 0f, -1f, 0f, uw, ud
                )
                addQuad(
                    floatArrayOf(x0, y0, z1), floatArrayOf(x1, y0, z1),
                    floatArrayOf(x1, y0, z0), floatArrayOf(x0, y0, z0),
                    1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f, uw, ud
                )
            }
        }

        fun toTemplate(): MeshTemplate = MeshTemplate(
            positions = positions.toFloatArray(),
            tangents = tangents.toFloatArray(),
            uvs = uvs.toFloatArray(),
            indices = indices.toIntArray(),
            minX = minX, minY = minY, minZ = minZ,
            maxX = maxX, maxY = maxY, maxZ = maxZ
        )
    }

    /**
     * Stamps [template] across all [instances] into a single GPU VertexBuffer + IndexBuffer
     * draw call, rotating both vertex positions and TBN tangent quaternions around Y so
     * normal-mapped PBR shading remains physically exact at every orientation.
     */
    fun buildInstancedBatch(
        engine: Engine,
        template: MeshTemplate,
        instances: List<InstanceTransform>
    ): ProceduralMesh {
        val vCount = template.vertexCount
        val iCount = template.indices.size
        val instCount = instances.size

        val outPos = FloatArray(vCount * 3 * instCount)
        val outTan = FloatArray(vCount * 4 * instCount)
        val outUv = FloatArray(vCount * 2 * instCount)
        val outIdx = IntArray(iCount * instCount)

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY

        for (inst in 0 until instCount) {
            val tr = instances[inst]
            val rad = tr.yawDeg * (PI / 180.0)
            val cosY = cos(rad).toFloat()
            val sinY = sin(rad).toFloat()
            // Quaternion for rotation around +Y by rad: (0, sin(rad/2), 0, cos(rad/2))
            val halfRad = rad * 0.5
            val rqy = sin(halfRad).toFloat()
            val rqw = cos(halfRad).toFloat()

            val baseVertex = inst * vCount
            val posBase = baseVertex * 3
            val tanBase = baseVertex * 4
            val uvBase = baseVertex * 2

            for (v in 0 until vCount) {
                val pSrc = v * 3
                val lx = template.positions[pSrc]
                val ly = template.positions[pSrc + 1]
                val lz = template.positions[pSrc + 2]

                val wx = lx * cosY + lz * sinY + tr.x
                val wy = ly + tr.y
                val wz = -lx * sinY + lz * cosY + tr.z

                val pDst = posBase + pSrc
                outPos[pDst] = wx
                outPos[pDst + 1] = wy
                outPos[pDst + 2] = wz

                if (wx < minX) minX = wx
                if (wy < minY) minY = wy
                if (wz < minZ) minZ = wz
                if (wx > maxX) maxX = wx
                if (wy > maxY) maxY = wy
                if (wz > maxZ) maxZ = wz

                // Hamilton product: qRotY * qLocalTbn
                val tSrc = v * 4
                val qx = template.tangents[tSrc]
                val qy = template.tangents[tSrc + 1]
                val qz = template.tangents[tSrc + 2]
                val qw = template.tangents[tSrc + 3]

                var rx = rqw * qx + rqy * qz
                var ry = rqw * qy + rqy * qw
                var rz = rqw * qz - rqy * qx
                var rw = rqw * qw - rqy * qy
                if (rw < 0f) {
                    rx = -rx; ry = -ry; rz = -rz; rw = -rw
                }

                val tDst = tanBase + tSrc
                outTan[tDst] = rx
                outTan[tDst + 1] = ry
                outTan[tDst + 2] = rz
                outTan[tDst + 3] = rw
            }

            System.arraycopy(template.uvs, 0, outUv, uvBase, template.uvs.size)

            val idxBase = inst * iCount
            for (k in 0 until iCount) {
                outIdx[idxBase + k] = template.indices[k] + baseVertex
            }
        }

        return uploadRawBuffers(
            engine = engine,
            positions = outPos,
            tangents = outTan,
            uvs = outUv,
            indices = outIdx,
            minX = minX, minY = minY, minZ = minZ,
            maxX = maxX, maxY = maxY, maxZ = maxZ
        )
    }

    internal fun uploadRawBuffers(
        engine: Engine,
        positions: FloatArray,
        tangents: FloatArray,
        uvs: FloatArray,
        indices: IntArray,
        minX: Float, minY: Float, minZ: Float,
        maxX: Float, maxY: Float, maxZ: Float
    ): ProceduralMesh {
        val vertexCount = positions.size / 3
        val posBuffer = ByteBuffer.allocateDirect(positions.size * 4).order(ByteOrder.nativeOrder())
        posBuffer.asFloatBuffer().put(positions)

        val tanBuffer = ByteBuffer.allocateDirect(tangents.size * 4).order(ByteOrder.nativeOrder())
        tanBuffer.asFloatBuffer().put(tangents)

        val uvBuffer = ByteBuffer.allocateDirect(uvs.size * 4).order(ByteOrder.nativeOrder())
        uvBuffer.asFloatBuffer().put(uvs)

        val vb = VertexBuffer.Builder()
            .vertexCount(vertexCount)
            .bufferCount(3)
            .attribute(VertexBuffer.VertexAttribute.POSITION, 0, VertexBuffer.AttributeType.FLOAT3, 0, 12)
            .attribute(VertexBuffer.VertexAttribute.TANGENTS, 1, VertexBuffer.AttributeType.FLOAT4, 0, 16)
            .attribute(VertexBuffer.VertexAttribute.UV0, 2, VertexBuffer.AttributeType.FLOAT2, 0, 8)
            .build(engine)

        vb.setBufferAt(engine, 0, posBuffer)
        vb.setBufferAt(engine, 1, tanBuffer)
        vb.setBufferAt(engine, 2, uvBuffer)

        val use32BitIndices = vertexCount > 65000
        val ib = IndexBuffer.Builder()
            .indexCount(indices.size)
            .bufferType(
                if (use32BitIndices) IndexBuffer.Builder.IndexType.UINT
                else IndexBuffer.Builder.IndexType.USHORT
            )
            .build(engine)

        if (use32BitIndices) {
            val idxBuffer = ByteBuffer.allocateDirect(indices.size * 4).order(ByteOrder.nativeOrder())
            idxBuffer.asIntBuffer().put(indices)
            ib.setBuffer(engine, idxBuffer)
        } else {
            val idxBuffer = ByteBuffer.allocateDirect(indices.size * 2).order(ByteOrder.nativeOrder())
            val sb = idxBuffer.asShortBuffer()
            for (i in indices) sb.put(i.toShort())
            ib.setBuffer(engine, idxBuffer)
        }

        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val cz = (minZ + maxZ) * 0.5f
        val hx = (maxX - minX) * 0.5f
        val hy = (maxY - minY) * 0.5f
        val hz = (maxZ - minZ) * 0.5f

        return ProceduralMesh(
            vertexBuffer = vb,
            indexBuffer = ib,
            indexCount = indices.size,
            boundingBox = Box(cx, cy, cz, hx, hy, hz)
        )
    }

    private fun packTbnQuaternion(
        tx: Float, ty: Float, tz: Float,
        bx: Float, by: Float, bz: Float,
        nx: Float, ny: Float, nz: Float
    ): FloatArray {
        val trace = tx + by + nz
        var qx: Float
        var qy: Float
        var qz: Float
        var qw: Float
        if (trace > 0f) {
            val s = 0.5f / sqrt(trace + 1.0f)
            qw = 0.25f / s
            qx = (bz - ny) * s
            qy = (nx - tz) * s
            qz = (ty - bx) * s
        } else if (tx > by && tx > nz) {
            val s = 2.0f * sqrt(1.0f + tx - by - nz)
            qw = (bz - ny) / s
            qx = 0.25f * s
            qy = (bx + ty) / s
            qz = (nx + tz) / s
        } else if (by > nz) {
            val s = 2.0f * sqrt(1.0f + by - tx - nz)
            qw = (nx - tz) / s
            qx = (bx + ty) / s
            qy = 0.25f * s
            qz = (ny + bz) / s
        } else {
            val s = 2.0f * sqrt(1.0f + nz - tx - by)
            qw = (ty - bx) / s
            qx = (nx + tz) / s
            qy = (ny + bz) / s
            qz = 0.25f * s
        }

        val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw).coerceAtLeast(1e-6f)
        qx /= len; qy /= len; qz /= len; qw /= len
        if (qw < 0f) {
            qx = -qx; qy = -qy; qz = -qz; qw = -qw
        }
        if (abs(qw) < 1e-4f) {
            qw = 1e-4f
            val renorm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
            qx /= renorm; qy /= renorm; qz /= renorm; qw /= renorm
        }
        return floatArrayOf(qx, qy, qz, qw)
    }

    fun createBoxTemplate(
        width: Float,
        height: Float,
        depth: Float,
        uvPerMeter: Float = 0.45f,
        inward: Boolean = false
    ): MeshTemplate {
        val builder = MeshBuilder()
        builder.addSubBox(0f, 0f, 0f, width, height, depth, uvPerMeter, inward)
        return builder.toTemplate()
    }

    fun createBoxMesh(
        engine: Engine,
        width: Float,
        height: Float,
        depth: Float,
        uvPerMeter: Float = 0.45f,
        inward: Boolean = false
    ): ProceduralMesh = createBoxTemplate(width, height, depth, uvPerMeter, inward).uploadSingle(engine)

    fun createPlaneMesh(
        engine: Engine,
        width: Float,
        depth: Float,
        uvTileX: Float,
        uvTileZ: Float,
        flipDownward: Boolean = false
    ): ProceduralMesh {
        val builder = MeshBuilder()
        val hx = width * 0.5f
        val hz = depth * 0.5f
        if (!flipDownward) {
            builder.addQuad(
                floatArrayOf(-hx, 0f, hz), floatArrayOf(hx, 0f, hz),
                floatArrayOf(hx, 0f, -hz), floatArrayOf(-hx, 0f, -hz),
                1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f, uvTileX, uvTileZ
            )
        } else {
            builder.addQuad(
                floatArrayOf(-hx, 0f, -hz), floatArrayOf(hx, 0f, -hz),
                floatArrayOf(hx, 0f, hz), floatArrayOf(-hx, 0f, hz),
                1f, 0f, 0f, 0f, 0f, 1f, 0f, -1f, 0f, uvTileX, uvTileZ
            )
        }
        return builder.toTemplate().uploadSingle(engine)
    }

    fun createShippingContainerMesh(
        engine: Engine,
        length: Float = 6.0f,
        height: Float = 2.6f,
        width: Float = 2.45f
    ): ProceduralMesh {
        val builder = MeshBuilder()
        builder.addSubBox(0f, height * 0.5f, 0f, length - 0.12f, height - 0.12f, width - 0.08f, 0.42f)
        val postW = 0.18f
        val hx = length * 0.5f - postW * 0.5f
        val hz = width * 0.5f - postW * 0.5f
        builder.addSubBox(-hx, height * 0.5f, -hz, postW, height, postW, 0.5f)
        builder.addSubBox(hx, height * 0.5f, -hz, postW, height, postW, 0.5f)
        builder.addSubBox(-hx, height * 0.5f, hz, postW, height, postW, 0.5f)
        builder.addSubBox(hx, height * 0.5f, hz, postW, height, postW, 0.5f)
        builder.addSubBox(0f, height - 0.09f, -hz, length, 0.18f, 0.16f, 0.5f)
        builder.addSubBox(0f, height - 0.09f, hz, length, 0.18f, 0.16f, 0.5f)
        builder.addSubBox(0f, 0.09f, -hz, length, 0.18f, 0.16f, 0.5f)
        builder.addSubBox(0f, 0.09f, hz, length, 0.18f, 0.16f, 0.5f)
        return builder.toTemplate().uploadSingle(engine)
    }

    fun createIBeamTemplate(
        length: Float,
        sectionWidth: Float,
        sectionDepth: Float,
        vertical: Boolean
    ): MeshTemplate {
        val builder = MeshBuilder()
        val flangeThickness = (sectionDepth * 0.16f).coerceAtLeast(0.05f)
        val webThickness = (sectionWidth * 0.18f).coerceAtLeast(0.05f)
        if (vertical) {
            val cy = length * 0.5f
            val offset = (sectionDepth - flangeThickness) * 0.5f
            builder.addSubBox(0f, cy, -offset, sectionWidth, length, flangeThickness, 0.4f)
            builder.addSubBox(0f, cy, offset, sectionWidth, length, flangeThickness, 0.4f)
            builder.addSubBox(0f, cy, 0f, webThickness, length, sectionDepth - flangeThickness * 2f, 0.4f)
        } else {
            val offset = (sectionDepth - flangeThickness) * 0.5f
            builder.addSubBox(0f, offset, 0f, sectionWidth, flangeThickness, length, 0.35f)
            builder.addSubBox(0f, -offset, 0f, sectionWidth, flangeThickness, length, 0.35f)
            builder.addSubBox(0f, 0f, 0f, webThickness, sectionDepth - flangeThickness * 2f, length, 0.35f)
        }
        return builder.toTemplate()
    }

    fun createPalletTemplate(
        width: Float = 1.25f,
        height: Float = 0.16f,
        depth: Float = 1.05f
    ): MeshTemplate {
        val builder = MeshBuilder()
        val plankH = 0.03f
        val stringerH = height - plankH * 2f
        val topY = height - plankH * 0.5f
        val midY = plankH + stringerH * 0.5f
        val botY = plankH * 0.5f

        val plankDepth = depth / 7.2f
        for (i in 0 until 5) {
            val z = -depth * 0.5f + plankDepth * 0.5f + i * ((depth - plankDepth) / 4f)
            builder.addSubBox(0f, topY, z, width, plankH, plankDepth, 0.9f)
        }
        val stringerW = 0.11f
        val xs = floatArrayOf(-width * 0.5f + stringerW * 0.5f, 0f, width * 0.5f - stringerW * 0.5f)
        for (sx in xs) {
            builder.addSubBox(sx, midY, 0f, stringerW, stringerH, depth, 0.9f)
            builder.addSubBox(sx, botY, 0f, stringerW + 0.03f, plankH, depth, 0.9f)
        }
        return builder.toTemplate()
    }

    fun createJerseyBarrierTemplate(
        length: Float = 2.6f,
        height: Float = 1.05f,
        baseWidth: Float = 0.68f
    ): MeshTemplate {
        val builder = MeshBuilder()
        builder.addSubBox(0f, 0.22f, 0f, length, 0.44f, baseWidth, 0.55f)
        builder.addSubBox(0f, 0.72f, 0f, length, 0.62f, baseWidth * 0.46f, 0.55f)
        return builder.toTemplate()
    }

    fun createTireTorusTemplate(
        majorRadius: Float = 0.34f,
        minorRadius: Float = 0.145f,
        radialSegments: Int = 20,
        tubularSegments: Int = 12
    ): MeshTemplate {
        val builder = MeshBuilder()
        val ringStride = tubularSegments + 1

        for (i in 0..radialSegments) {
            val uFrac = i.toFloat() / radialSegments
            val phi = (uFrac * 2.0 * PI).toFloat()
            val cosPhi = cos(phi)
            val sinPhi = sin(phi)

            for (j in 0..tubularSegments) {
                val vFrac = j.toFloat() / tubularSegments
                val theta = (vFrac * 2.0 * PI).toFloat()
                val cosTheta = cos(theta)
                val sinTheta = sin(theta)

                val tubeR = minorRadius * (0.94f + 0.06f * abs(cosTheta))
                val ringR = majorRadius + tubeR * cosTheta
                val px = ringR * cosPhi
                val py = minorRadius + (tubeR * 0.88f) * sinTheta
                val pz = ringR * sinPhi

                var nx = cosTheta * cosPhi
                var ny = sinTheta / 0.88f
                var nz = cosTheta * sinPhi
                val nLen = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
                nx /= nLen; ny /= nLen; nz /= nLen

                val tx = -sinPhi
                val ty = 0f
                val tz = cosPhi

                val bx = ny * tz - nz * ty
                val by = nz * tx - nx * tz
                val bz = nx * ty - ny * tx

                builder.addVertex(
                    px, py, pz,
                    tx, ty, tz,
                    bx, by, bz,
                    nx, ny, nz,
                    uFrac * 4.0f,
                    vFrac * 1.5f
                )
            }
        }

        for (i in 0 until radialSegments) {
            for (j in 0 until tubularSegments) {
                val a = i * ringStride + j
                val b = (i + 1) * ringStride + j
                val c = (i + 1) * ringStride + (j + 1)
                val d = i * ringStride + (j + 1)
                builder.addTriangle(a, c, b)
                builder.addTriangle(a, d, c)
            }
        }

        return builder.toTemplate()
    }

    fun createFullscreenTriangleMesh(engine: Engine): ProceduralMesh {
        val builder = MeshBuilder()
        val i0 = builder.addVertex(-1f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f)
        val i1 = builder.addVertex(3f, -1f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 2f, 0f)
        val i2 = builder.addVertex(-1f, 3f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 2f)
        builder.addTriangle(i0, i1, i2)
        return builder.toTemplate().uploadSingle(engine)
    }
}
