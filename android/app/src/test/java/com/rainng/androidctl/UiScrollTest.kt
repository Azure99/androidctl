package com.rainng.androidctl

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiScrollTest {
    @Test fun explicitPageDirectionsRequireTheSameAdvertisedPageAction() {
        for (direction in listOf("page-up", "page-down", "page-left", "page-right")) {
            val action = UiAction.parse("scroll-$direction")
            val axis = direction.removePrefix("page-")
            val target = target("android.widget.ScrollView", "scroll-$axis", "scroll-forward", "scroll-backward")
            assertTrue(action.isScroll)
            assertFalse(action.ready(target))
            assertEquals(null, UiScroll.route(target, action))
            val advice = UiAdvice.directionAdvice(action, target)
            assertTrue(advice.contains("androidctl scroll e1 $axis"))
            target.put("actions", testActions(direction))
            assertEquals(action.platformId, UiScroll.route(target, action))
            assertTrue(action.ready(target))
            assertTrue(UiAdvice.directionAdvice(action, target).contains("androidctl scroll e1 $direction"))
            validateScrollUntil(scrollArgs().put("direction", direction))
        }
    }

    @Test fun requestedAdvertisementPrecedesPageAndPagePrecedesGeneric() {
        for ((requested, pageId) in listOf(
            UiAction.SCROLL_UP to android.R.id.accessibilityActionPageUp,
            UiAction.SCROLL_DOWN to android.R.id.accessibilityActionPageDown,
            UiAction.SCROLL_LEFT to android.R.id.accessibilityActionPageLeft,
            UiAction.SCROLL_RIGHT to android.R.id.accessibilityActionPageRight,
        )) {
            val page = UiSemantics.actionName(pageId)
            val target = target("android.widget.ScrollView", requested.wire, page, "scroll-forward")
            assertEquals(requested.platformId, UiScroll.route(target, requested))
            target.put("actions", testActions(page, "scroll-forward"))
            assertEquals(pageId, UiScroll.route(target, requested))
            assertEquals(page, UiSemantics.actionName(requireNotNull(UiScroll.route(target, requested))))
            assertTrue(requested.ready(target))
            assertTrue(UiAdvice.directionAdvice(requested, target).contains(page))
            target.put("enabled", false)
            assertFalse(requested.ready(target))
            target.put("enabled", true).put("visible", false)
            assertFalse(requested.ready(target))
        }
    }

    @Test fun theThreeKnownProviderClassesMapTheirAxesToAdvertisedGenericActions() {
        for (type in listOf("android.widget.ScrollView", "android.widget.GridView", "androidx.viewpager.widget.ViewPager")) {
            val target = target(type, "scroll-forward", "scroll-backward")
            val requests =
                if (type == "androidx.viewpager.widget.ViewPager") {
                    listOf(UiAction.SCROLL_LEFT to UiAction.SCROLL_BACKWARD, UiAction.SCROLL_RIGHT to UiAction.SCROLL_FORWARD)
                } else {
                    listOf(UiAction.SCROLL_UP to UiAction.SCROLL_BACKWARD, UiAction.SCROLL_DOWN to UiAction.SCROLL_FORWARD)
                }
            for ((requested, selected) in requests) {
                assertTrue(requested.ready(target))
                assertEquals(selected.platformId, UiScroll.route(target, requested))
                target.put("actions", JSONArray())
                assertFalse(requested.ready(target))
                target.put("actions", testActions("scroll-forward", "scroll-backward"))
            }
            val wrongAxis = if (type == "androidx.viewpager.widget.ViewPager") UiAction.SCROLL_DOWN else UiAction.SCROLL_RIGHT
            assertFalse(wrongAxis.ready(target))
        }
    }

    @Test fun otherDirectionalAdvertisementsPreventGenericAndUnknownProvidersDoNotInferAxes() {
        for (boundary in listOf("scroll-up", "scroll-left", "page-up", "page-right")) {
            assertFalse(UiAction.SCROLL_DOWN.ready(target("android.widget.ScrollView", boundary, "scroll-forward")))
        }
        for (type in listOf(
            "android.widget.ListView",
            "androidx.recyclerview.widget.RecyclerView",
            "android.support.v4.view.ViewPager",
            "custom.Scroller",
        )) {
            val target = target(type, "scroll-forward", "scroll-backward")
            assertFalse(UiAction.SCROLL_DOWN.ready(target))
            assertFalse(UiAction.SCROLL_RIGHT.ready(target))
        }
    }

    @Test fun forwardAndBackwardKeepTheirProviderMeaningWithoutPageSubstitution() {
        val target = target("android.widget.ScrollView", "scroll-up", "page-down")
        for (requested in listOf(UiAction.SCROLL_FORWARD, UiAction.SCROLL_BACKWARD)) {
            assertFalse(requested.ready(target))
            target.getJSONArray("actions").put(testActions(requested.wire).getJSONObject(0))
            assertEquals(requested.platformId, UiScroll.route(target, requested))
        }
    }

    @Test fun singleColumnCollectionsMapUpAndDownOnlyToTheirAdvertisedGenericActions() {
        for (type in listOf("android.widget.ListView", "androidx.recyclerview.widget.RecyclerView", "custom.Scroller")) {
            val target =
                target(type, "scroll-forward", "scroll-backward")
                    .put("collectionInfo", json("rows" to 18, "columns" to 1))
            assertEquals(UiAction.SCROLL_FORWARD.platformId, UiScroll.route(target, UiAction.SCROLL_DOWN))
            assertEquals(UiAction.SCROLL_BACKWARD.platformId, UiScroll.route(target, UiAction.SCROLL_UP))
            assertTrue(UiAction.SCROLL_DOWN.ready(target))
            assertTrue(UiAction.SCROLL_UP.ready(target))
            assertFalse(UiAction.SCROLL_LEFT.ready(target))
            assertFalse(UiAction.SCROLL_RIGHT.ready(target))
            target.put("actions", testActions("scroll-forward"))
            assertFalse(UiAction.SCROLL_UP.ready(target))
            target.put("actions", testActions("scroll-backward"))
            assertFalse(UiAction.SCROLL_DOWN.ready(target))
        }
    }

    @Test fun aCollectionWithoutOneKnownColumnDoesNotEstablishTheVerticalAxis() {
        for (collection in listOf(JSONObject.NULL, JSONObject(), json("rows" to 1, "columns" to 5), json("columns" to -1))) {
            val target = target("android.widget.ListView", "scroll-forward", "scroll-backward").put("collectionInfo", collection)
            assertFalse(UiAction.SCROLL_DOWN.ready(target))
            assertFalse(UiAction.SCROLL_UP.ready(target))
        }
    }

    @Test fun singleColumnCollectionsStillPreferExactAndPageActionsAndRejectOtherDirectionalAdvertisements() {
        val target =
            target("android.widget.ListView", "scroll-down", "page-down", "scroll-forward")
                .put("collectionInfo", json("rows" to 18, "columns" to 1))
        assertEquals(UiAction.SCROLL_DOWN.platformId, UiScroll.route(target, UiAction.SCROLL_DOWN))
        target.put("actions", testActions("page-down", "scroll-forward"))
        assertEquals(android.R.id.accessibilityActionPageDown, UiScroll.route(target, UiAction.SCROLL_DOWN))
        for (boundary in listOf("scroll-up", "scroll-left", "page-up", "page-right")) {
            target.put("actions", testActions(boundary, "scroll-forward"))
            assertFalse(UiAction.SCROLL_DOWN.ready(target))
        }
    }

    @Test fun knownHorizontalPagerDoesNotAcquireAVerticalRouteFromItsColumnCount() {
        val target =
            target("androidx.viewpager.widget.ViewPager", "scroll-forward", "scroll-backward")
                .put("collectionInfo", json("rows" to 1, "columns" to 1))
        assertFalse(UiAction.SCROLL_DOWN.ready(target))
        assertEquals(UiAction.SCROLL_FORWARD.platformId, UiScroll.route(target, UiAction.SCROLL_RIGHT))
    }

    private fun target(
        type: String,
        vararg actions: String,
    ): JSONObject = node("e1").put("className", type).put("scrollable", true).put("actions", testActions(*actions))

    @Test fun tallGenericContainersMapOnlyAdvertisedForwardAndBackward() {
        val target = target("custom.Scroller", "scroll-forward", "scroll-backward").put("bounds", JSONArray(listOf(0, 0, 100, 300)))
        assertEquals(UiAction.SCROLL_FORWARD.platformId, UiScroll.route(target, UiAction.SCROLL_DOWN))
        assertEquals(UiAction.SCROLL_BACKWARD.platformId, UiScroll.route(target, UiAction.SCROLL_UP))
        target.put("actions", testActions("scroll-forward"))
        assertEquals(null, UiScroll.route(target, UiAction.SCROLL_UP))
        target.put("actions", testActions("scroll-up", "scroll-forward"))
        assertEquals(null, UiScroll.route(target, UiAction.SCROLL_DOWN))
        target.put("actions", testActions("scroll-forward")).put("bounds", JSONArray(listOf(0, 0, 300, 100)))
        assertEquals(null, UiScroll.route(target, UiAction.SCROLL_DOWN))
    }

    @Test fun oneKnownRowWithMultipleColumnsOnlyVetoesTheGeometryRoute() {
        val target =
            target("custom.Scroller", "scroll-forward", "scroll-backward")
                .put("bounds", JSONArray(listOf(0, 0, 100, 300)))
                .put("collectionInfo", json("rows" to 1, "columns" to 5))
        for (action in listOf(UiAction.SCROLL_UP, UiAction.SCROLL_DOWN, UiAction.SCROLL_LEFT, UiAction.SCROLL_RIGHT)) {
            assertEquals(null, UiScroll.route(target, action))
        }
        for (collection in listOf(
            JSONObject.NULL,
            JSONObject(),
            json("rows" to 0, "columns" to 5),
            json("rows" to -1, "columns" to 5),
            json("rows" to 1, "columns" to 0),
            json("rows" to 1, "columns" to -1),
        )) {
            target.put("collectionInfo", collection)
            assertEquals(UiAction.SCROLL_FORWARD.platformId, UiScroll.route(target, UiAction.SCROLL_DOWN))
        }
        target.put("collectionInfo", json("rows" to 1, "columns" to 5)).put("actions", testActions("scroll-down", "scroll-forward"))
        assertEquals(UiAction.SCROLL_DOWN.platformId, UiScroll.route(target, UiAction.SCROLL_DOWN))
        target.put("actions", testActions("page-down", "scroll-forward"))
        assertEquals(android.R.id.accessibilityActionPageDown, UiScroll.route(target, UiAction.SCROLL_DOWN))
        target.put("actions", testActions("scroll-forward")).put("className", "android.widget.GridView")
        assertEquals(UiAction.SCROLL_FORWARD.platformId, UiScroll.route(target, UiAction.SCROLL_DOWN))
        target.put("className", "androidx.viewpager.widget.ViewPager")
        assertEquals(UiAction.SCROLL_FORWARD.platformId, UiScroll.route(target, UiAction.SCROLL_RIGHT))
    }
}
