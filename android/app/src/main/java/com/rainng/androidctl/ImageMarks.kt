package com.rainng.androidctl

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.withTranslation
import org.json.JSONObject

internal data class ImageMark(
    val ref: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

internal class ImageMarks private constructor(
    val boxes: List<ImageMark>,
    val omitted: Int,
    private val source: JSONObject?,
    private val partial: Boolean?,
) {
    fun metadata(): JSONObject =
        json(
            "count" to boxes.size,
            "omitted" to omitted,
            "source" to source,
            "partial" to partial,
            "reason" to
                when {
                    source == null -> "No associated node observation"
                    boxes.isEmpty() -> "No visible public targets with usable refs and bounds"
                    else -> null
                },
        )

    fun draw(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        try {
            val border =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.YELLOW
                    style = Paint.Style.STROKE
                    strokeWidth = BORDER_WIDTH
                }
            val text = Paint().apply { color = Color.WHITE }
            val background = Paint().apply { color = Color.BLACK }
            for (box in boxes) {
                canvas.drawRect(box.left, box.top, box.right, box.bottom, border)
            }
            for (label in labels(bitmap.width, bitmap.height)) {
                canvas.drawRect(label.left, label.top, label.right, label.bottom, background)
                canvas.withTranslation(label.left + PADDING, label.top + PADDING) {
                    val pixelSize = glyphPixelSize(label.ref, bitmap.width)
                    scale(pixelSize, pixelSize)
                    RefGlyphs.draw(this, label.ref, text)
                }
            }
        } finally {
            canvas.setBitmap(null)
        }
    }

    fun labels(
        width: Int,
        height: Int,
    ): List<ImageMark> {
        val labels = mutableListOf<ImageMark>()
        for (box in boxes.sortedBy { (it.right - it.left) * (it.bottom - it.top) }) {
            val pixelSize = glyphPixelSize(box.ref, width)
            val labelWidth = (RefGlyphs.columns(box.ref) * pixelSize + PADDING * 2).coerceAtMost(width.toFloat())
            val labelHeight = (RefGlyphs.ROWS * pixelSize + PADDING * 2).coerceAtMost(height.toFloat())
            val corners =
                listOf(
                    box.left to box.top,
                    box.right - labelWidth to box.top,
                    box.left to box.bottom - labelHeight,
                    box.right - labelWidth to box.bottom - labelHeight,
                ).map { (x, y) ->
                    val left = x.coerceIn(0f, width - labelWidth)
                    val top = y.coerceIn(0f, height - labelHeight)
                    ImageMark(box.ref, left, top, left + labelWidth, top + labelHeight)
                }
            val label =
                corners.firstOrNull { candidate ->
                    labels.none {
                        candidate.left < it.right &&
                            it.left < candidate.right &&
                            candidate.top < it.bottom &&
                            it.top < candidate.bottom
                    }
                } ?: corners.first()
            labels.add(label)
        }
        // Smaller targets reserve corners first and remain readable when every corner overlaps.
        return labels.asReversed()
    }

    private fun glyphPixelSize(
        ref: String,
        width: Int,
    ): Float {
        val available = (width - PADDING * 2).coerceAtLeast(1f)
        return minOf(GLYPH_PIXEL_SIZE, available / RefGlyphs.columns(ref))
    }

    companion object {
        private const val MAX_TARGETS = 40
        private const val BOTTOM = 3
        private const val GLYPH_PIXEL_SIZE = 2f
        private const val PADDING = 3f
        private const val BORDER_WIDTH = 2f

        fun validateRequest(
            command: String,
            args: JSONObject,
        ) {
            if (args.has("marks") && command != "snapshot" && command != "screenshot") {
                throw Rejected("arguments", "Marks require snapshot or screenshot")
            }
            if (args.has("marks") && args.opt("marks") !is Boolean) {
                throw Rejected("arguments", "Marks must be a boolean")
            }
            if (args.optBoolean("marks") && command != "screenshot" && !args.optBoolean("screenshot")) {
                throw Rejected("arguments", "Marks require a screenshot request")
            }
        }

        fun from(
            observation: JSONObject?,
            sourceWidth: Int,
            sourceHeight: Int,
            width: Int,
            height: Int,
        ): ImageMarks {
            val tree = observation?.takeIf { it.has("nodes") }
            val boxes = mutableListOf<ImageMark>()
            var omitted = 0
            val targets =
                tree
                    ?.getJSONArray("nodes")
                    ?.objects()
                    .orEmpty()
                    .asSequence()
                    .filter { UiSemantics.publicTarget(it) && it.optBoolean("refAvailable") && it.optBoolean("visible") }
                    .mapNotNull { box(it, sourceWidth, sourceHeight, width, height) }
            for (mark in targets) {
                if (boxes.size == MAX_TARGETS) omitted++ else boxes.add(mark)
            }
            return ImageMarks(boxes, omitted, tree?.let(::observationSource), tree?.optBoolean("partial", true))
        }

        private fun box(
            node: JSONObject,
            sourceWidth: Int,
            sourceHeight: Int,
            width: Int,
            height: Int,
        ): ImageMark? {
            if (node.unavailable("bounds")) return null
            val bounds = node.optJSONArray("bounds") ?: return null
            val left = (bounds.getInt(0).toFloat() * width / sourceWidth).coerceIn(0f, width.toFloat())
            val top = (bounds.getInt(1).toFloat() * height / sourceHeight).coerceIn(0f, height.toFloat())
            val right = (bounds.getInt(2).toFloat() * width / sourceWidth).coerceIn(0f, width.toFloat())
            val bottom = (bounds.getInt(BOTTOM).toFloat() * height / sourceHeight).coerceIn(0f, height.toFloat())
            return if (right > left && bottom > top) ImageMark(node.getString("ref"), left, top, right, bottom) else null
        }
    }
}

// UiRefs supplies only the prefix e and decimal digits. These labels need no process font bootstrap.
private object RefGlyphs {
    const val ROWS = 7
    private const val WIDTH = 5
    private const val SPACING = 1

    private val glyphs =
        mapOf(
            'e' to arrayOf(".....", ".###.", "#...#", "#####", "#....", "#...#", ".###."),
            '0' to arrayOf(".###.", "#...#", "#..##", "#.#.#", "##..#", "#...#", ".###."),
            '1' to arrayOf("..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."),
            '2' to arrayOf(".###.", "#...#", "....#", "...#.", "..#..", ".#...", "#####"),
            '3' to arrayOf("####.", "....#", "....#", ".###.", "....#", "....#", "####."),
            '4' to arrayOf("...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."),
            '5' to arrayOf("#####", "#....", "#....", "####.", "....#", "....#", "####."),
            '6' to arrayOf(".###.", "#....", "#....", "####.", "#...#", "#...#", ".###."),
            '7' to arrayOf("#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."),
            '8' to arrayOf(".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."),
            '9' to arrayOf(".###.", "#...#", "#...#", ".####", "....#", "....#", ".###."),
        )

    fun columns(ref: String): Int = ref.length * (WIDTH + SPACING) - SPACING

    fun draw(
        canvas: Canvas,
        ref: String,
        paint: Paint,
    ) {
        for ((index, character) in ref.withIndex()) {
            drawGlyph(canvas, glyphs.getValue(character), index * (WIDTH + SPACING), paint)
        }
    }

    private fun drawGlyph(
        canvas: Canvas,
        rows: Array<String>,
        left: Int,
        paint: Paint,
    ) {
        for ((row, pixels) in rows.withIndex()) {
            for ((column, pixel) in pixels.withIndex()) {
                if (pixel != '#') continue
                val x = (left + column).toFloat()
                val y = row.toFloat()
                canvas.drawRect(x, y, x + 1, y + 1, paint)
            }
        }
    }
}
