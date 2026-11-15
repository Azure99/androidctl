package com.rainng.androidctl

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageRegionTest {
    private val display = json("displayId" to 0, "width" to 1921, "height" to 1079, "rotation" to 0)
    private val image =
        json(
            "id" to "i1",
            "width" to 1280,
            "height" to 719,
            "sourceWidth" to 1921,
            "sourceHeight" to 1079,
            "connection" to 7,
            "target" to json("displayId" to 0),
            "mappingKnown" to false,
            "at" to 1,
            "finishedMs" to 2,
        )

    private fun coordinates(vararg bounds: Int): ImageRegion =
        ImageRegion.fromCoordinates(json("region" to JSONArray(bounds.toList())), image)

    @Test fun rectanglesScaleBothAxesOutwardsAndAllowTheCompleteBoundary() {
        assertEquals(listOf(1, 3, 1920, 1078), coordinates(1, 2, 1279, 718).native)
        assertEquals(listOf(0, 0, 1921, 1079), coordinates(0, 0, 1280, 719).native)
        val png = copy(image).put("width", 1921).put("height", 1079)
        assertEquals(
            listOf(1, 2, 3, 4),
            ImageRegion.fromCoordinates(json("region" to JSONArray(listOf(1, 2, 3, 4))), png).native,
        )
    }

    @Test fun malformedEmptyNegativeAndOutOfBoundsRegionsAreRejected() {
        for (bounds in listOf(listOf(1, 2, 1, 3), listOf(-1, 0, 2, 3), listOf(0, 0, 1281, 719), listOf(0, 0, 1))) {
            val error =
                assertThrows(Rejected::class.java) {
                    ImageRegion.fromCoordinates(json("region" to JSONArray(bounds)), image)
                }
            val outside = bounds == listOf(0, 0, 1281, 719)
            assertEquals(if (outside) "region" else "arguments", error.code)
            assertEquals(if (outside) null else "region", error.argument)
        }
    }

    @Test fun fullAndRegionRequestsHaveDistinctOptions() {
        ImageRegion.validateRequest("screenshot", json())
        ImageRegion.validateRequest("screenshot", json("ref" to "e1", "image" to "i1"))
        ImageRegion.validateRequest("screenshot", json("region" to JSONArray(listOf(0, 0, 1, 1))))
        for (args in listOf(
            json("image" to "i1"),
            json("ref" to "e1", "region" to JSONArray(listOf(0, 0, 1, 1))),
            json("ref" to ""),
            json("ref" to "e1", "imageFormat" to "png"),
            json("ref" to "e1", "marks" to true),
            json("ref" to "e1", "screenshot" to true),
        )) {
            assertEquals("arguments", assertThrows(Rejected::class.java) { ImageRegion.validateRequest("screenshot", args) }.code)
        }
        assertFalse(ImageRegion.requested("screenshot", json()))
        assertTrue(ImageRegion.requested("screenshot", json("ref" to "e1")))
        assertFalse(RpcMethods.publishesObservation("screenshot", json("ref" to "e1")))
    }

    @Test fun freshBoundsAreNativeAndDoNotRequireInputFactsOrAnObservationSignature() {
        val facts = copy(display).put("userId", null).put("interactive", null)
        val layout = ImageRegion.capturedLayout(facts, facts, image.getJSONObject("target"), 1921, 1079)
        ImageRegion.requireLayout(layout, facts)
        val fresh = node("fresh", "Detail").put("bounds", JSONArray(listOf(1, 2, 1921, 1079)))
        val region = ImageRegion.fromRef("e1", fresh, facts)
        assertEquals(listOf(1, 2, 1921, 1079), region.native)
        assertEquals("e1", region.requested.getString("ref"))
        assertFalse(image.getBoolean("mappingKnown"))
    }

    @Test fun refScreenshotsReportHiddenEmptyAndOutsideTargetsAsNotReady() {
        val hidden = node("target", "Detail").put("visible", false).put("actions", testActions("show-on-screen"))
        val unavailable = assertThrows(Rejected::class.java) { ImageRegion.fromRef("e1", hidden, display) }
        assertEquals("notReady", unavailable.code)
        assertNull(unavailable.argument)
        assertTrue(unavailable.message.contains("androidctl reveal e1"))
        for (bounds in listOf(
            listOf(1, 2, 1, 3),
            listOf(1, 2, 3, 2),
            listOf(-1, 0, 2, 3),
            listOf(0, -1, 2, 3),
            listOf(1, 2, 1922, 1079),
            listOf(1, 2, 1921, 1080),
        )) {
            val fresh = node("target", "Detail").put("bounds", JSONArray(bounds))
            val error = assertThrows(Rejected::class.java) { ImageRegion.fromRef("e1", fresh, display) }
            assertEquals("notReady", error.code)
            assertNull(error.argument)
            assertTrue(error.message.contains("take a full screenshot"))
        }
    }

    @Test fun captureChangesMissingLayoutAndNativeDimensionsRejectMapping() {
        val after = copy(display).put("rotation", 2)
        val missing = copy(display).apply { remove("rotation") }
        for (layout in listOf(
            ImageRegion.capturedLayout(display, after, image.getJSONObject("target"), 1921, 1079),
            ImageRegion.capturedLayout(missing, display, image.getJSONObject("target"), 1921, 1079),
            ImageRegion.capturedLayout(display, display, image.getJSONObject("target"), 1920, 1079),
        )) {
            assertNull(layout.facts)
            assertNotNull(layout.problem)
            assertEquals("sourceUnknown", assertThrows(Rejected::class.java) { ImageRegion.requireLayout(layout, display) }.code)
        }
        val stable = ImageRegion.capturedLayout(display, display, image.getJSONObject("target"), 1921, 1079)
        for (current in listOf(after, missing, copy(display).put("displayId", 1), copy(display).put("width", 1920))) {
            val error = assertThrows(Rejected::class.java) { ImageRegion.requireLayout(stable, current) }
            assertEquals("stale", error.code)
            assertEquals("image", error.subject)
        }
    }

    @Test fun cropMetadataUsesANewSamplingTimeAndOnlyReferencesTheCoordinateImage() {
        image.put("mappingKnown", true).put("shape", json("width" to 1921)).put("marks", json("count" to 1))
        val crop = coordinates(0, 0, 10, 10).metadata(image, "r2", 200000, 200001)
        assertEquals("i1", crop.getString("coordinateImageId"))
        assertEquals(200000L, crop.getLong("at"))
        assertEquals(200001L, crop.getLong("finishedMs"))
        assertFalse(crop.getBoolean("mappingKnown"))
        assertFalse(crop.has("shape"))
        assertFalse(crop.has("marks"))
        assertFalse(crop.has("sourceImageId"))
        assertFalse(crop.has("producedMs"))
        assertEquals(1L, image.getLong("at"))
        assertTrue(image.getBoolean("mappingKnown"))
        assertTrue(image.has("shape"))
    }
}
