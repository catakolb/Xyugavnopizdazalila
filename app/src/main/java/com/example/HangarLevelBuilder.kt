package com.example

import android.opengl.Matrix
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Holds every Filament GPU resource created for the Abandoned Hangar scene
 * so it can be cleanly disposed on shutdown without native memory leaks.
 */
class BuiltHangarLevel(
    val entities: List<Int>,
    val meshes: List<ProceduralMesh>,
    val drawCallCount: Int,
    val totalInstancedObjects: Int
) {
    fun destroy(engine: Engine, scene: Scene) {
        val em = EntityManager.get()
        for (entity in entities) {
            scene.removeEntity(entity)
            engine.destroyEntity(entity)
            em.destroy(entity)
        }
        for (mesh in meshes) {
            mesh.destroy(engine)
        }
    }
}

/**
 * Procedurally builds the 60m x 40m x 12m "Large Abandoned Hangar" tactical CQB environment:
 * - Concrete floor slab, corrugated steel perimeter walls, wainscot, blast doors, roof & skylights
 * - Single-draw-call instanced structural steel I-beam columns (24x -> 1 draw call)
 * - Single-draw-call instanced overhead roof truss girders (14x -> 1 draw call)
 * - Corrugated metal shipping containers (olive drab, oxidized rust-red, maritime slate-blue)
 * - Single-draw-call instanced concrete Jersey tactical barriers (12x -> 1 draw call) + blocks
 * - Single-draw-call instanced wooden partitions & stacked Euro-pallets (28x -> 1 draw call)
 * - Single-draw-call instanced stacks of 3D torus automotive tires (44x -> 1 draw call)
 * - Registers matching AABB colliders into [PhysicsWorld] for every obstacle.
 */
object HangarLevelBuilder {

    const val HANGAR_LENGTH_X = 60.0f
    const val HANGAR_WIDTH_Z = 40.0f
    const val HANGAR_HEIGHT_Y = 12.0f

    fun build(
        engine: Engine,
        scene: Scene,
        materials: PbrMaterialLibrary,
        physics: PhysicsWorld
    ): BuiltHangarLevel {
        physics.clear()
        val entities = ArrayList<Int>(48)
        val meshes = ArrayList<ProceduralMesh>(32)
        var drawCalls = 0
        var instancedCount = 0

        fun trackMesh(mesh: ProceduralMesh): ProceduralMesh {
            meshes.add(mesh)
            return mesh
        }

        fun spawnStatic(
            mesh: ProceduralMesh,
            mat: MaterialInstance,
            x: Float,
            y: Float,
            z: Float,
            yawDeg: Float = 0f,
            castShadows: Boolean = true,
            receiveShadows: Boolean = true
        ): Int {
            val entity = EntityManager.get().create()
            RenderableManager.Builder(1)
                .boundingBox(mesh.boundingBox)
                .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, mesh.vertexBuffer, mesh.indexBuffer, 0, mesh.indexCount)
                .material(0, mat)
                .culling(true)
                .castShadows(castShadows)
                .receiveShadows(receiveShadows)
                .build(engine, entity)

            val tm = engine.transformManager
            val mat4 = buildTransformMatrix(x, y, z, yawDeg)
            tm.setTransform(tm.create(entity), mat4)
            scene.addEntity(entity)
            entities.add(entity)
            drawCalls++
            return entity
        }

        fun spawnInstancedBatch(
            template: MeshTemplate,
            mat: MaterialInstance,
            transforms: List<InstanceTransform>,
            castShadows: Boolean = true,
            receiveShadows: Boolean = true
        ): Int {
            val batchedMesh = trackMesh(MeshFactory.buildInstancedBatch(engine, template, transforms))
            val entity = EntityManager.get().create()
            RenderableManager.Builder(1)
                .boundingBox(batchedMesh.boundingBox)
                .geometry(
                    0,
                    RenderableManager.PrimitiveType.TRIANGLES,
                    batchedMesh.vertexBuffer,
                    batchedMesh.indexBuffer,
                    0,
                    batchedMesh.indexCount
                )
                .material(0, mat)
                .culling(true)
                .castShadows(castShadows)
                .receiveShadows(receiveShadows)
                .build(engine, entity)

            val tm = engine.transformManager
            val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            tm.setTransform(tm.create(entity), identity)
            scene.addEntity(entity)
            entities.add(entity)
            drawCalls++
            instancedCount += transforms.size
            return entity
        }

        // -----------------------------------------------------------------------------------------
        // 1. PBR Material Instances
        // -----------------------------------------------------------------------------------------
        val matConcreteFloor = materials.createPbrInstance(
            "ConcreteFloor", materials.concreteFloorTex,
            tintR = 0.88f, tintG = 0.90f, tintB = 0.92f,
            uvScaleX = 1.0f, uvScaleY = 1.0f,
            roughnessFactor = 0.96f, metallicFactor = 0.5f
        )
        val matConcreteBlock = materials.createPbrInstance(
            "ConcreteBlock", materials.concreteBlockTex,
            tintR = 0.85f, tintG = 0.85f, tintB = 0.82f,
            roughnessFactor = 1.0f, metallicFactor = 0.0f
        )
        val matHangarWall = materials.createPbrInstance(
            "HangarWall", materials.hangarSteelTex,
            tintR = 0.78f, tintG = 0.84f, tintB = 0.90f,
            roughnessFactor = 1.05f, metallicFactor = 0.85f
        )
        val matSteelBeam = materials.createPbrInstance(
            "SteelBeam", materials.hangarSteelTex,
            tintR = 0.56f, tintG = 0.60f, tintB = 0.65f,
            roughnessFactor = 0.88f, metallicFactor = 1.0f
        )
        val matContainerOlive = materials.createPbrInstance(
            "ContainerOlive", materials.corrugatedContainerTex,
            tintR = 0.36f, tintG = 0.44f, tintB = 0.31f,
            roughnessFactor = 1.0f, metallicFactor = 0.92f
        )
        val matContainerRustRed = materials.createPbrInstance(
            "ContainerRustRed", materials.corrugatedContainerTex,
            tintR = 0.64f, tintG = 0.25f, tintB = 0.20f,
            roughnessFactor = 1.02f, metallicFactor = 0.88f
        )
        val matContainerSlateBlue = materials.createPbrInstance(
            "ContainerSlateBlue", materials.corrugatedContainerTex,
            tintR = 0.23f, tintG = 0.36f, tintB = 0.48f,
            roughnessFactor = 0.95f, metallicFactor = 0.92f
        )
        val matWood = materials.createPbrInstance(
            "WoodPlanks", materials.woodTex,
            tintR = 0.92f, tintG = 0.86f, tintB = 0.78f,
            roughnessFactor = 1.0f, metallicFactor = 0.0f
        )
        val matTireRubber = materials.createPbrInstance(
            "TireRubber", materials.tireRubberTex,
            tintR = 0.95f, tintG = 0.95f, tintB = 0.98f,
            roughnessFactor = 1.0f, metallicFactor = 0.0f
        )
        // High-HDR overcast skylight glow to trigger subtle Filament Bloom halation
        val matSkylight = materials.createSkylightInstance(3.4f, 4.1f, 5.2f)

        // -----------------------------------------------------------------------------------------
        // 2. Hangar Shell: 60m (X) x 40m (Z) x 12m (Y)
        // -----------------------------------------------------------------------------------------
        val floorMesh = trackMesh(MeshFactory.createPlaneMesh(engine, HANGAR_LENGTH_X, HANGAR_WIDTH_Z, 15f, 10f))
        spawnStatic(floorMesh, matConcreteFloor, 0f, 0f, 0f, castShadows = false, receiveShadows = true)

        val roofMesh = trackMesh(MeshFactory.createPlaneMesh(engine, HANGAR_LENGTH_X, HANGAR_WIDTH_Z, 12f, 8f, flipDownward = true))
        spawnStatic(roofMesh, matSteelBeam, 0f, HANGAR_HEIGHT_Y, 0f, castShadows = false, receiveShadows = false)

        // North (-Z) and South (+Z) long walls (60m x 12m)
        val longWallMesh = trackMesh(MeshFactory.createBoxMesh(engine, HANGAR_LENGTH_X, HANGAR_HEIGHT_Y, 0.5f, uvPerMeter = 0.22f))
        spawnStatic(longWallMesh, matHangarWall, 0f, HANGAR_HEIGHT_Y * 0.5f, -HANGAR_WIDTH_Z * 0.5f - 0.25f, castShadows = false)
        spawnStatic(longWallMesh, matHangarWall, 0f, HANGAR_HEIGHT_Y * 0.5f, HANGAR_WIDTH_Z * 0.5f + 0.25f, castShadows = false)

        // West (-X) and East (+X) end walls (40m x 12m)
        val shortWallMesh = trackMesh(MeshFactory.createBoxMesh(engine, 0.5f, HANGAR_HEIGHT_Y, HANGAR_WIDTH_Z, uvPerMeter = 0.22f))
        spawnStatic(shortWallMesh, matHangarWall, -HANGAR_LENGTH_X * 0.5f - 0.25f, HANGAR_HEIGHT_Y * 0.5f, 0f, castShadows = false)
        spawnStatic(shortWallMesh, matHangarWall, HANGAR_LENGTH_X * 0.5f + 0.25f, HANGAR_HEIGHT_Y * 0.5f, 0f, castShadows = false)

        // Lower concrete wainscot curb along the long walls
        val wainscotMesh = trackMesh(MeshFactory.createBoxMesh(engine, HANGAR_LENGTH_X, 1.8f, 0.35f, uvPerMeter = 0.45f))
        spawnStatic(wainscotMesh, matConcreteBlock, 0f, 0.9f, -HANGAR_WIDTH_Z * 0.5f + 0.15f, castShadows = false)
        spawnStatic(wainscotMesh, matConcreteBlock, 0f, 0.9f, HANGAR_WIDTH_Z * 0.5f - 0.15f, castShadows = false)

        // Massive closed steel hangar blast doors on East (+X) and West (-X) ends
        val blastDoorMesh = trackMesh(MeshFactory.createBoxMesh(engine, 0.45f, 8.2f, 16.0f, uvPerMeter = 0.35f))
        spawnStatic(blastDoorMesh, matSteelBeam, HANGAR_LENGTH_X * 0.5f - 0.15f, 4.1f, 0f, castShadows = false)
        spawnStatic(blastDoorMesh, matSteelBeam, -HANGAR_LENGTH_X * 0.5f + 0.15f, 4.1f, 0f, castShadows = false)

        // Emissive Clerestory Skylight Windows high along the South (+Z) upper wall (1 draw call)
        val skylightTemplate = MeshFactory.createBoxTemplate(6.2f, 1.55f, 0.12f, uvPerMeter = 0.5f)
        val skylightInstances = (0 until 7).map { i ->
            InstanceTransform(-24.0f + i * 8.0f, 10.35f, HANGAR_WIDTH_Z * 0.5f - 0.08f, 0f)
        }
        spawnInstancedBatch(
            template = skylightTemplate,
            mat = matSkylight,
            transforms = skylightInstances,
            castShadows = false,
            receiveShadows = false
        )

        // -----------------------------------------------------------------------------------------
        // 3. Instanced Structural Steel Columns (24x -> 1 Draw Call) & Roof Trusses (14x -> 1 DC)
        // -----------------------------------------------------------------------------------------
        val steelColumnTemplate = MeshFactory.createIBeamTemplate(HANGAR_HEIGHT_Y, 0.55f, 0.55f, vertical = true)
        val columnInstances = ArrayList<InstanceTransform>(24)
        for (i in 0 until 8) {
            val cx = -28.0f + i * 8.0f
            columnInstances.add(InstanceTransform(cx, 0f, -19.4f, 0f))
            columnInstances.add(InstanceTransform(cx, 0f, 19.4f, 0f))
            physics.addBox(cx, 6f, -19.4f, 0.7f, 12f, 0.7f, "WallColumnN")
            physics.addBox(cx, 6f, 19.4f, 0.7f, 12f, 0.7f, "WallColumnS")
        }
        val interiorColXs = floatArrayOf(-18f, -6f, 6f, 18f)
        val interiorColZs = floatArrayOf(-11.5f, 11.5f)
        for (cx in interiorColXs) {
            for (cz in interiorColZs) {
                columnInstances.add(InstanceTransform(cx, 0f, cz, 0f))
                physics.addBox(cx, 6f, cz, 0.72f, 12f, 0.72f, "InteriorColumn")
            }
        }
        spawnInstancedBatch(
            template = steelColumnTemplate,
            mat = matSteelBeam,
            transforms = columnInstances,
            castShadows = true,
            receiveShadows = true
        )

        // 14 Overhead Roof Truss I-Beams spanning the 40m width (1 draw call)
        val roofBeamTemplate = MeshFactory.createIBeamTemplate(HANGAR_WIDTH_Z - 0.6f, 0.42f, 0.75f, vertical = false)
        val roofBeamInstances = ArrayList<InstanceTransform>(14)
        for (i in 0 until 8) {
            roofBeamInstances.add(InstanceTransform(-28.0f + i * 8.0f, HANGAR_HEIGHT_Y - 0.45f, 0f, 0f))
        }
        for (i in 0 until 6) {
            roofBeamInstances.add(InstanceTransform(-20.0f + i * 8.0f, HANGAR_HEIGHT_Y - 1.35f, 0f, 0f))
        }
        spawnInstancedBatch(
            template = roofBeamTemplate,
            mat = matSteelBeam,
            transforms = roofBeamInstances,
            castShadows = true,
            receiveShadows = false
        )

        // -----------------------------------------------------------------------------------------
        // 4. Corrugated Shipping Containers (Olive Drab, Oxidized Rust Red, Maritime Slate Blue)
        // -----------------------------------------------------------------------------------------
        val containerMesh = trackMesh(MeshFactory.createShippingContainerMesh(engine, 6.0f, 2.6f, 2.45f))

        data class ContainerSpec(
            val x: Float, val y: Float, val z: Float,
            val yawDeg: Float, val mat: MaterialInstance
        )

        val containers = listOf(
            ContainerSpec(-12.5f, 0f, -5.2f, 0f, matContainerOlive),
            ContainerSpec(-12.2f, 2.6f, -5.0f, 6f, matContainerRustRed),
            ContainerSpec(0.5f, 0f, 3.8f, 90f, matContainerSlateBlue),
            ContainerSpec(9.5f, 0f, -6.4f, 0f, matContainerRustRed),
            ContainerSpec(18.5f, 0f, 6.2f, 90f, matContainerOlive),
            ContainerSpec(18.5f, 2.6f, 6.2f, 90f, matContainerSlateBlue),
            ContainerSpec(-21.0f, 0f, 6.8f, 0f, matContainerSlateBlue),
            ContainerSpec(20.5f, 0f, -13.5f, 0f, matContainerOlive)
        )

        for (c in containers) {
            spawnStatic(containerMesh, c.mat, c.x, c.y, c.z, c.yawDeg, castShadows = true, receiveShadows = true)
            val rad = c.yawDeg * (PI / 180.0)
            val cosA = abs(cos(rad)).toFloat()
            val sinA = abs(sin(rad)).toFloat()
            val effW = 6.0f * cosA + 2.45f * sinA
            val effD = 6.0f * sinA + 2.45f * cosA
            physics.addBox(c.x, c.y + 1.3f, c.z, effW, 2.6f, effD, "ShippingContainer")
        }

        // -----------------------------------------------------------------------------------------
        // 5. Concrete Jersey Barriers (12x -> 1 Draw Call) + Concrete Plinth Blocks (4x -> 1 DC)
        // -----------------------------------------------------------------------------------------
        val barrierTemplate = MeshFactory.createJerseyBarrierTemplate(2.6f, 1.05f, 0.68f)
        val barrierInstances = listOf(
            InstanceTransform(-15.5f, 0f, 2.5f, 0f),
            InstanceTransform(-12.2f, 0f, 2.5f, 0f),
            InstanceTransform(-5.5f, 0f, -3.5f, 90f),
            InstanceTransform(-5.5f, 0f, -6.5f, 90f),
            InstanceTransform(-2.5f, 0f, 9.8f, 0f),
            InstanceTransform(4.8f, 0f, -2.0f, 0f),
            InstanceTransform(5.5f, 0f, 8.8f, 90f),
            InstanceTransform(12.2f, 0f, 2.0f, 90f),
            InstanceTransform(12.2f, 0f, -1.0f, 90f),
            InstanceTransform(15.0f, 0f, -11.5f, 0f),
            InstanceTransform(-19.0f, 0f, -10.5f, 90f),
            InstanceTransform(-7.5f, 0f, 13.8f, 0f)
        )
        for (b in barrierInstances) {
            val isRot90 = abs(b.yawDeg - 90f) < 1f
            val bw = if (isRot90) 0.72f else 2.62f
            val bd = if (isRot90) 2.62f else 0.72f
            physics.addBox(b.x, 0.525f, b.z, bw, 1.05f, bd, "ConcreteBarrier")
        }
        spawnInstancedBatch(
            template = barrierTemplate,
            mat = matConcreteBlock,
            transforms = barrierInstances,
            castShadows = true,
            receiveShadows = true
        )

        val concreteBlockTemplate = MeshFactory.createBoxTemplate(1.6f, 1.45f, 1.6f, uvPerMeter = 0.6f)
        val blockInstances = listOf(
            InstanceTransform(-8.5f, 0.725f, 6.5f, 0f),
            InstanceTransform(2.5f, 0.725f, -10.0f, 0f),
            InstanceTransform(14.5f, 0.725f, 11.5f, 0f),
            InstanceTransform(-23.5f, 0.725f, -4.2f, 0f)
        )
        for (blk in blockInstances) {
            physics.addBox(blk.x, 0.725f, blk.z, 1.64f, 1.45f, 1.64f, "ConcreteBlock")
        }
        spawnInstancedBatch(
            template = concreteBlockTemplate,
            mat = matConcreteBlock,
            transforms = blockInstances,
            castShadows = true,
            receiveShadows = true
        )

        // -----------------------------------------------------------------------------------------
        // 6. Wooden Tactical Partitions (8x -> 1 Draw Call) & Stacked Euro-Pallets (28x -> 1 DC)
        // -----------------------------------------------------------------------------------------
        val partitionTemplate = MeshFactory.createBoxTemplate(2.8f, 2.15f, 0.16f, uvPerMeter = 0.55f)
        val partitionInstances = listOf(
            InstanceTransform(-15.5f, 1.075f, -11.5f, 0f),
            InstanceTransform(-14.0f, 1.075f, -13.0f, 90f),
            InstanceTransform(-3.2f, 1.075f, -11.8f, 0f),
            InstanceTransform(3.2f, 1.075f, -7.2f, 90f),
            InstanceTransform(7.8f, 1.075f, 4.5f, 0f),
            InstanceTransform(15.2f, 1.075f, -3.8f, 0f),
            InstanceTransform(22.5f, 1.075f, -2.0f, 90f),
            InstanceTransform(-10.5f, 1.075f, 12.2f, 90f)
        )
        for (p in partitionInstances) {
            val isRot90 = abs(p.yawDeg - 90f) < 1f
            val pw = if (isRot90) 0.24f else 2.82f
            val pd = if (isRot90) 2.82f else 0.24f
            physics.addBox(p.x, 1.075f, p.z, pw, 2.15f, pd, "WoodenPartition")
        }
        spawnInstancedBatch(
            template = partitionTemplate,
            mat = matWood,
            transforms = partitionInstances,
            castShadows = true,
            receiveShadows = true
        )

        val palletTemplate = MeshFactory.createPalletTemplate(1.25f, 0.16f, 1.05f)
        data class PalletStack(val x: Float, val z: Float, val count: Int, val baseYaw: Float)

        val palletStacks = listOf(
            PalletStack(-18.2f, 1.5f, 5, 8f),
            PalletStack(-8.2f, -1.8f, 4, -5f),
            PalletStack(-1.8f, 6.8f, 3, 14f),
            PalletStack(4.6f, 1.2f, 5, 0f),
            PalletStack(10.8f, -10.8f, 4, 22f),
            PalletStack(16.8f, 1.5f, 4, -12f),
            PalletStack(-15.0f, 14.5f, 3, 4f)
        )
        val palletInstances = ArrayList<InstanceTransform>(32)
        for (stack in palletStacks) {
            for (lvl in 0 until stack.count) {
                val jitterX = ((lvl * 7) % 3 - 1) * 0.03f
                val jitterZ = ((lvl * 11) % 3 - 1) * 0.03f
                val yaw = stack.baseYaw + ((lvl * 13) % 7 - 3) * 2.2f
                palletInstances.add(InstanceTransform(stack.x + jitterX, lvl * 0.162f, stack.z + jitterZ, yaw))
            }
            val totalH = stack.count * 0.165f
            physics.addBox(stack.x, totalH * 0.5f, stack.z, 1.32f, totalH, 1.12f, "PalletStack")
        }
        spawnInstancedBatch(
            template = palletTemplate,
            mat = matWood,
            transforms = palletInstances,
            castShadows = true,
            receiveShadows = true
        )

        // -----------------------------------------------------------------------------------------
        // 7. Stacks of Old Automotive Tires (3D Torus Mesh — 44 Tires -> 1 Single Draw Call!)
        // -----------------------------------------------------------------------------------------
        val tireTemplate = MeshFactory.createTireTorusTemplate(majorRadius = 0.34f, minorRadius = 0.145f)
        data class TirePile(val x: Float, val z: Float, val stackHeight: Int)

        val tirePiles = listOf(
            TirePile(-16.4f, -3.5f, 4),
            TirePile(-15.4f, -3.0f, 3),
            TirePile(-9.2f, 4.2f, 4),
            TirePile(-3.2f, 0.8f, 5),
            TirePile(-2.2f, 1.3f, 3),
            TirePile(2.6f, 6.2f, 4),
            TirePile(6.8f, -5.8f, 4),
            TirePile(7.8f, -5.3f, 3),
            TirePile(13.8f, 5.2f, 5),
            TirePile(19.2f, -6.8f, 5),
            TirePile(-22.2f, 1.2f, 4)
        )
        val tireInstances = ArrayList<InstanceTransform>(48)
        val tireStepY = 0.255f
        for ((pileIdx, pile) in tirePiles.withIndex()) {
            for (t in 0 until pile.stackHeight) {
                val offX = sin((pileIdx * 3.1 + t * 1.7)).toFloat() * 0.045f
                val offZ = cos((pileIdx * 2.3 + t * 2.1)).toFloat() * 0.045f
                val yaw = (pileIdx * 37f + t * 53f) % 360f
                tireInstances.add(InstanceTransform(pile.x + offX, t * tireStepY, pile.z + offZ, yaw))
            }
            val pileH = pile.stackHeight * tireStepY + 0.05f
            physics.addBox(pile.x, pileH * 0.5f, pile.z, 1.02f, pileH, 1.02f, "TireStack")
        }
        spawnInstancedBatch(
            template = tireTemplate,
            mat = matTireRubber,
            transforms = tireInstances,
            castShadows = true,
            receiveShadows = true
        )

        return BuiltHangarLevel(
            entities = entities,
            meshes = meshes,
            drawCallCount = drawCalls,
            totalInstancedObjects = instancedCount
        )
    }

    private fun buildTransformMatrix(x: Float, y: Float, z: Float, yawDeg: Float): FloatArray {
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, x, y, z)
        if (yawDeg != 0f) {
            Matrix.rotateM(m, 0, yawDeg, 0f, 1f, 0f)
        }
        return m
    }
}
