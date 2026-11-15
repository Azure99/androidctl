package com.rainng.androidctl

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ImageCoordinatesTest {
    @Test fun previewsUseTheActualRoundedDimensionsAndDoNotEnlarge() {
        assertEquals(720 to 1280, ImageFormat.JPEG.dimensions(1080, 1920))
        assertEquals(1280 to 719, ImageFormat.JPEG.dimensions(1921, 1079))
        assertEquals(719 to 1280, ImageFormat.JPEG.dimensions(1079, 1921))
        assertEquals(321 to 479, ImageFormat.JPEG.dimensions(321, 479))
        assertEquals(1921 to 1079, ImageFormat.PNG.dimensions(1921, 1079))
        assertEquals(ImageFormat.JPEG, ImageFormat.from(json()))
        assertEquals(ImageFormat.PNG, ImageFormat.from(json("imageFormat" to "png")))
        assertEquals("arguments", assertThrows(Rejected::class.java) { ImageFormat.from(json("imageFormat" to "gif")) }.code)
    }

    @Test fun formatConfigurationRequiresAnExplicitReadingImage() {
        ImageFormat.validateRequest("screenshot", json("imageFormat" to "png"))
        ImageFormat.validateRequest("snapshot", json("screenshot" to true, "imageFormat" to "jpeg"))
        ImageFormat.validateRequest("home", json("screenshot" to true))
        for (screenshot in listOf(false, true)) {
            assertEquals(
                "arguments",
                assertThrows(Rejected::class.java) {
                    ImageFormat.validateRequest("home", json("screenshot" to screenshot, "imageFormat" to "png"))
                }.code,
            )
        }
        assertEquals(
            "arguments",
            assertThrows(Rejected::class.java) { ImageFormat.validateRequest("snapshot", json("imageFormat" to "png")) }.code,
        )
    }

    @Test fun bothAxesUseDeliveredPixelsIncludingRoundedEdgesAndPlanInterpolation() {
        val image = json("width" to 1280, "height" to 719, "sourceWidth" to 1921, "sourceHeight" to 1079)
        val plan =
            PointerPlan
                .request(
                    "swipe",
                    json(
                        "from" to JSONArray(listOf(1, 2)),
                        "to" to JSONArray(listOf(1279, 718)),
                        "durationMs" to 100,
                    ),
                ).mapped(image)
        val track = plan.tracks.single()
        val from = track.point(0)
        val to = track.point(100)
        assertEquals(1921f / 1280, from.x, 0.0001f)
        assertEquals(2 * 1079f / 719, from.y, 0.0001f)
        assertEquals(1279 * 1921f / 1280, to.x, 0.0001f)
        assertEquals(718 * 1079f / 719, to.y, 0.0001f)
        val middle = track.point(50)
        assertEquals((from.x + to.x) / 2, middle.x, 0.0001f)
        assertEquals((from.y + to.y) / 2, middle.y, 0.0001f)
        for (point in listOf(listOf(-1, 0), listOf(1280, 0), listOf(0, 719))) {
            assertEquals(
                "point",
                assertThrows(Rejected::class.java) {
                    PointerPlan.request("tap", json("point" to JSONArray(point))).mapped(image)
                }.code,
            )
        }
        assertEquals(
            "arguments",
            assertThrows(Rejected::class.java) { PointerPlan.request("tap", json("point" to JSONArray(listOf(0)))) }.code,
        )
        val png = json("width" to 1921, "height" to 1079, "sourceWidth" to 1921, "sourceHeight" to 1079)
        val pngPlan = PointerPlan.tap(TouchPoint(1920f, 1078f)).mapped(png)
        assertEquals(TouchPoint(1920f, 1078f), pngPlan.tracks.single().point(0))
    }
}
