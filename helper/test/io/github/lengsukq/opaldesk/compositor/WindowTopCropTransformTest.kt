package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertNotNull

/**
 * `TextureView#setTransform` dedupe for the rotated presentation (issue #8 follow-up).
 *
 * The matrix is only written when its key changes, so every input that enters the matrix must be in
 * the key. `viewW` and the letterbox bit were missing: a border drag that only changed the width, or
 * toggling the per-app resolution lock, left the previous rotation matrix on screen while the pointer
 * map had already moved — a visible stretch plus a cursor that no longer sits under the drawn pixel.
 */
class WindowTopCropTransformTest {

    private val tolerance = 0.01f

    private fun rotated(letterbox: Boolean = false) = RotationTransform(1, 1080, 1920, 0, letterbox)

    private fun push(plan: TopCropTransformPlan): TopCropTransformPlan.Push {
        assertTrue("expected a matrix push, got $plan", plan is TopCropTransformPlan.Push)
        return plan as TopCropTransformPlan.Push
    }

    private fun key(plan: TopCropTransformPlan) = push(plan).key

    private fun matrix(plan: TopCropTransformPlan) = push(plan).matrixValues

    @Test
    fun widthOnlyChangeMustRepushTheRotatedMatrix() {
        val narrow = planTopCropTransform(rotated(), cropTopDisplayPx = 0, contentH = 1920, viewW = 900, viewH = 700)
        val wide = planTopCropTransform(rotated(), cropTopDisplayPx = 0, contentH = 1920, viewW = 1200, viewH = 700)
        assertNotEquals("the width enters the matrix and must enter the key", key(narrow), key(wide))
        assertFalse("the matrix itself differs", matrix(narrow).contentEquals(matrix(wide)))
    }

    @Test
    fun resolutionLockToggleMustRepushTheRotatedMatrix() {
        val stretch = planTopCropTransform(rotated(letterbox = false), 0, 1920, 1000, 800)
        val fit = planTopCropTransform(rotated(letterbox = true), 0, 1920, 1000, 800)
        assertNotEquals("letterboxing changes the matrix and must change the key", key(stretch), key(fit))
        assertFalse(matrix(stretch).contentEquals(matrix(fit)))
    }

    @Test
    fun identicalInputsAreNotRepushed() {
        val first = planTopCropTransform(rotated(letterbox = true), 0, 1920, 1000, 800)
        val second = planTopCropTransform(rotated(letterbox = true), 0, 1920, 1000, 800)
        assertEquals(key(first), key(second))
    }

    @Test
    fun unrotatedTopCropDeliberatelyIgnoresTheWidth() {
        // The historic crop matrix is vertical-only: a width change cannot alter it, so the key must not
        // cause a write per drag frame.
        val narrow = planTopCropTransform(null, cropTopDisplayPx = 96, contentH = 1920, viewW = 900, viewH = 1600)
        val wide = planTopCropTransform(null, cropTopDisplayPx = 96, contentH = 1920, viewW = 1200, viewH = 1600)
        assertEquals(key(narrow), key(wide))
        assertArrayEquals(matrix(narrow), matrix(wide), 0f)
        // Everything that does enter it still changes the key.
        val otherCrop = planTopCropTransform(null, cropTopDisplayPx = 120, contentH = 1920, viewW = 900, viewH = 1600)
        assertNotEquals(key(narrow), key(otherCrop))
        val otherHeight = planTopCropTransform(null, 96, 1920, 900, 1200)
        assertNotEquals(key(narrow), key(otherHeight))
    }

    @Test
    fun pushedMatrixIsTheRotationMatrixForTheSameBox() {
        val rotation = rotated(letterbox = true)
        val plan = planTopCropTransform(rotation, 0, 1920, 1000, 800)
        assertArrayEquals(rotation.textureMatrixValues(1000, 800), matrix(plan), 0f)
    }

    @Test
    fun aWidthChangeMovesTheDrawnMatrixAndThePointerTogether() {
        // Draw and pointer are derived from the same box: if the key drops the width the picture keeps a
        // stale matrix, so assert that a width-only change does move both.
        val rotation = rotated(letterbox = true)
        val narrowPointer = WindowViewPointerMap(900, 700, 1080, 1920, 0, rotation)
        val widePointer = WindowViewPointerMap(1200, 700, 1080, 1920, 0, rotation)
        assertNotEquals(narrowPointer.x(450f, 350f), widePointer.x(450f, 350f), tolerance)
        assertFalse(
            matrix(planTopCropTransform(rotation, 0, 1920, 900, 700))
                .contentEquals(matrix(planTopCropTransform(rotation, 0, 1920, 1200, 700))),
        )
    }

    @Test
    fun noCropAndNoRotationResetsTheView() {
        assertEquals(
            TopCropTransformPlan.Clear,
            planTopCropTransform(null, cropTopDisplayPx = 0, contentH = 1920, viewW = 1080, viewH = 1920),
        )
        // An oversized crop is dropped instead of inverting the mapping.
        assertEquals(
            TopCropTransformPlan.Clear,
            planTopCropTransform(null, cropTopDisplayPx = 2000, contentH = 1920, viewW = 1080, viewH = 1920),
        )
    }

    @Test
    fun rotatedPlanKeepsTheCurrentMatrixWhenTheBoxHasNoSize() {
        assertEquals(
            TopCropTransformPlan.Keep,
            planTopCropTransform(rotated(), cropTopDisplayPx = 0, contentH = 1920, viewW = 0, viewH = 700),
        )
    }

    @Test
    fun legacyCropMatrixIsUnchanged() {
        val contentH = 1920
        val crop = 192
        val viewH = 1920
        val cropRatio = crop.toFloat() / contentH.toFloat()
        val scaleY = 1f / (1f - cropRatio)
        val m = matrix(planTopCropTransform(null, crop, contentH, 1080, viewH))
        assertEquals(1f, m[0], tolerance)
        assertEquals(0f, m[1], tolerance)
        assertEquals(0f, m[2], tolerance)
        assertEquals(scaleY, m[4], tolerance)
        assertEquals(-cropRatio * viewH * scaleY, m[5], tolerance)
        assertNotNull(m)
    }
}
