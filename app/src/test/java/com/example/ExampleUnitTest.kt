package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun capsuleResolvesCollisionAgainstContainerAabb() {
        val world = PhysicsWorld()
        world.addBox(0f, 1.3f, 0f, 6.0f, 2.6f, 2.4f, "Container")
        val out = FloatArray(2)

        // Attempt to walk inside the container along X
        world.resolveCapsuleXZ(
            targetX = 2.8f,
            targetZ = 0.0f,
            radius = 0.42f,
            capsuleBottomY = 0f,
            capsuleHeight = 1.75f,
            outPos = out
        )
        assertTrue("Player should be pushed outside container +X face", out[0] >= 3.41f)
    }

    @Test
    fun playerControllerCrouchesSmoothlyAndClampsBounds() {
        val world = PhysicsWorld()
        val controller = PlayerController(world)

        val standingPose = controller.update(0.016f)
        assertFalse(standingPose.isCrouched)

        assertTrue(controller.toggleCrouch())
        var crouchedPose = standingPose
        repeat(40) {
            crouchedPose = controller.update(0.016f)
        }
        assertTrue(crouchedPose.isCrouched)
        assertTrue("Crouch eye height should lower smoothly", crouchedPose.eyeY < standingPose.eyeY - 0.45f)
        assertEquals(0, world.colliderCount())
    }
}
