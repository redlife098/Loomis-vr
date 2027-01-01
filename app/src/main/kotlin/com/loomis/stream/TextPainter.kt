package com.loomis.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import kotlin.math.ceil

class Tex(val id: Int, val width: Int, val height: Int)

enum class Glyph {
    APPS, ENVIRONMENT, SETTINGS, EXIT, CLOSE, BACK, ROTATE, MINUS, PLUS, NEAR, FAR, CORNER,
    CINEMA, ARRANGE, RECENTER, IMMERSE, SCREEN, KEYBOARD, SHIFT, DELETE, MIC, EMOJI,
    TUNE, MOUSE, TRACKPAD, SNIPPET, GRID, CUBE,
}

/** Renders text and icons into textures; the same text is never rendered twice. */
class TextPainter(context: Context) {
    private val font = context.resources.getFont(R.font.inter)
    /**
     * San Francisco Pro Display for the floating keyboard (the user's font files, bundled in assets/fonts):
     * Regular, Medium and Bold (the archive has no upright Semibold). Static files, so no fontVariationSettings.
     */
    private val sfFonts: Array<Typeface> by lazy {
        arrayOf("sf_pro_regular.otf", "sf_pro_medium.otf", "sf_pro_bold.otf")
            .map { Typeface.createFromAsset(context.assets, "fonts/$it") }.toTypedArray()
    }

    /** SF Pro Display face index for [weight]: Regular below 500, Medium 500..699, Bold from 700. */
    private fun sfFace(weight: Int): Int = when { weight >= 700 -> 2; weight >= 500 -> 1; else -> 0 }
    private val cache = object : LinkedHashMap<String, Tex>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Tex>): Boolean {
            if (size <= 400) return false
            Gl.delete(eldest.value.id)
            return true
        }
    }
    private val glyphs = HashMap<Glyph, Tex>()

    /** Renders [value] with the UI font (Inter), or with SF Pro Display when [sf] is true (the keyboard). */
    fun text(value: String, weight: Int = 500, maxEm: Float = 40f, sf: Boolean = false): Tex = cache.getOrPut("${if (sf) "sf" + sfFace(weight) else "ui" + weight}|$maxEm|$value") {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            if (sf) {
                typeface = sfFonts[sfFace(weight)]
                // Lighter shadow than the UI labels: SF Pro stays crisp on the 3D keycaps.
                setShadowLayer(4.5f, 0f, 1.2f, 0x99000000.toInt())
            } else {
                typeface = font
                fontVariationSettings = "'wght' $weight"
                setShadowLayer(7f, 0f, 1f, 0xE6000000.toInt())
            }
            textSize = PX
            color = Color.WHITE
        }
        val line = TextUtils.ellipsize(value, paint, maxEm * PX, TextUtils.TruncateAt.END).toString()
        val m = paint.fontMetrics
        val bitmap = Bitmap.createBitmap(
            ceil(paint.measureText(line)).toInt().coerceAtLeast(1) + 16, ceil(m.descent - m.ascent).toInt(), Bitmap.Config.ARGB_8888,
        )
        Canvas(bitmap).drawText(line, 8f, -m.ascent, paint)
        upload(bitmap)
    }

    fun glyph(glyph: Glyph): Tex = glyphs.getOrPut(glyph) {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(line).apply { style = Paint.Style.FILL }
        when (glyph) {
            Glyph.APPS -> for (i in 0..8) c.drawCircle(24f + i % 3 * 24, 24f + i / 3 * 24, 8.5f, fill)
            Glyph.ENVIRONMENT -> {
                c.drawPath(Path().apply { moveTo(10f, 76f); lineTo(38f, 32f); lineTo(54f, 56f); lineTo(64f, 44f); lineTo(86f, 76f); close() }, fill)
                c.drawCircle(70f, 26f, 9f, fill)
            }
            Glyph.SETTINGS -> for ((y, x) in listOf(26f to 62f, 48f to 34f, 70f to 56f)) {
                c.drawLine(16f, y, 80f, y, line)
                c.drawCircle(x, y, 11f, fill)
            }
            Glyph.EXIT -> {
                c.drawPath(Path().apply { moveTo(50f, 18f); lineTo(22f, 18f); lineTo(22f, 78f); lineTo(50f, 78f) }, line)
                c.drawLine(42f, 48f, 80f, 48f, line)
                c.drawPath(Path().apply { moveTo(66f, 33f); lineTo(81f, 48f); lineTo(66f, 63f) }, line)
            }
            Glyph.CLOSE -> { c.drawLine(30f, 30f, 66f, 66f, line); c.drawLine(66f, 30f, 30f, 66f, line) }
            Glyph.BACK -> c.drawPath(Path().apply { moveTo(56f, 26f); lineTo(34f, 48f); lineTo(56f, 70f) }, line)
            Glyph.ROTATE -> {
                c.drawArc(24f, 24f, 72f, 72f, -50f, 290f, false, line)
                c.drawPath(Path().apply { moveTo(64f, 14f); lineTo(64f, 31f); lineTo(81f, 31f) }, line)
            }
            Glyph.FAR, Glyph.NEAR -> {
                // Frame shrinking in perspective: far = arrow up, near = arrow down.
                val up = glyph == Glyph.FAR
                c.drawLine(48f, 26f, 48f, 70f, line)
                val tip = if (up) 26f else 70f
                val back = if (up) 42f else 54f
                c.drawPath(Path().apply { moveTo(32f, back); lineTo(48f, tip); lineTo(64f, back) }, line)
                c.drawLine(if (up) 34f else 24f, if (up) 14f else 82f, if (up) 62f else 72f, if (up) 14f else 82f, line)
            }
            Glyph.CORNER -> c.drawArc(android.graphics.RectF(-34f, -34f, 74f, 74f), 0f, 90f, false, line.apply { strokeWidth = 11f })
            Glyph.MINUS -> c.drawLine(28f, 48f, 68f, 48f, line)
            Glyph.CINEMA -> {
                c.drawRoundRect(10f, 22f, 86f, 66f, 8f, 8f, line)
                c.drawPath(Path().apply { moveTo(41f, 33f); lineTo(41f, 55f); lineTo(59f, 44f); close() }, fill)
                c.drawLine(32f, 79f, 64f, 79f, line)
            }
            Glyph.ARRANGE -> {
                c.drawRoundRect(8f, 34f, 28f, 66f, 5f, 5f, line)
                c.drawRoundRect(36f, 26f, 60f, 62f, 5f, 5f, line)
                c.drawRoundRect(68f, 34f, 88f, 66f, 5f, 5f, line)
                c.drawArc(android.graphics.RectF(14f, 52f, 82f, 84f), 20f, 140f, false, line)
            }
            Glyph.RECENTER -> {
                c.drawCircle(48f, 48f, 22f, line)
                c.drawCircle(48f, 48f, 6f, fill)
                for ((x1, y1, x2, y2) in listOf(listOf(48f, 8f, 48f, 22f), listOf(48f, 74f, 48f, 88f), listOf(8f, 48f, 22f, 48f), listOf(74f, 48f, 88f, 48f)))
                    c.drawLine(x1, y1, x2, y2, line)
            }
            Glyph.IMMERSE -> {
                c.drawCircle(48f, 48f, 32f, line)
                c.drawArc(android.graphics.RectF(22f, 22f, 74f, 74f), 90f, 180f, true, fill)
            }
            Glyph.PLUS -> { c.drawLine(28f, 48f, 68f, 48f, line); c.drawLine(48f, 28f, 48f, 68f, line) }
            Glyph.SCREEN -> {
                c.drawRoundRect(10f, 18f, 86f, 60f, 8f, 8f, line)
                c.drawLine(48f, 60f, 48f, 79f, line)
                c.drawLine(30f, 80f, 66f, 80f, line)
            }
            Glyph.KEYBOARD -> {
                c.drawRoundRect(8f, 24f, 88f, 74f, 10f, 10f, line)
                for (row in 0..1) for (col in 0..4) c.drawPoint(24f + col * 12f, 38f + row * 12f, fill.apply { strokeWidth = 8f })
                c.drawLine(28f, 64f, 68f, 64f, line)
            }
            Glyph.SHIFT -> c.drawPath(Path().apply {
                moveTo(48f, 18f); lineTo(80f, 52f); lineTo(62f, 52f); lineTo(62f, 76f); lineTo(34f, 76f); lineTo(34f, 52f); lineTo(16f, 52f); close()
            }, line)
            Glyph.DELETE -> {
                // Backspace: a left-pointing tag with an X inside, nearly square like the reference icon.
                c.drawPath(Path().apply { moveTo(30f, 16f); lineTo(82f, 16f); lineTo(82f, 80f); lineTo(30f, 80f); lineTo(10f, 48f); close() }, line)
                c.drawLine(46f, 35f, 66f, 61f, line)
                c.drawLine(66f, 35f, 46f, 61f, line)
            }
            Glyph.MIC -> {
                c.drawRoundRect(38f, 10f, 58f, 52f, 10f, 10f, fill)
                c.drawArc(android.graphics.RectF(26f, 24f, 70f, 62f), 0f, 180f, false, line)
                c.drawLine(48f, 62f, 48f, 80f, line)
                c.drawLine(36f, 82f, 60f, 82f, line)
            }
            Glyph.EMOJI -> {
                // Filled smiley like the reference icon: a white disc with the eyes and the open smile cut out.
                c.drawCircle(48f, 48f, 33f, fill)
                val cut = Paint(line).apply { style = Paint.Style.FILL; xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
                c.drawCircle(36f, 39f, 5f, cut)
                c.drawCircle(60f, 39f, 5f, cut)
                c.drawArc(android.graphics.RectF(29f, 42f, 67f, 68f), 0f, 180f, true, cut)
            }
            Glyph.TUNE -> {
                for ((y, x) in listOf(28f to 36f, 48f to 62f, 68f to 42f)) {
                    c.drawLine(16f, y, 80f, y, line)
                    c.drawCircle(x, y, 9f, fill)
                }
            }
            Glyph.MOUSE -> {
                c.drawRoundRect(26f, 14f, 70f, 82f, 22f, 22f, line)
                c.drawLine(48f, 28f, 48f, 44f, line)
                c.drawLine(26f, 42f, 70f, 42f, line)
            }
            Glyph.TRACKPAD -> {
                c.drawRoundRect(12f, 20f, 84f, 76f, 10f, 10f, line)
                c.drawLine(12f, 60f, 84f, 60f, line)
                c.drawLine(48f, 60f, 48f, 76f, line)
            }
            Glyph.SNIPPET -> {
                c.drawRoundRect(18f, 16f, 78f, 80f, 10f, 10f, line)
                c.drawLine(32f, 36f, 64f, 36f, line)
                c.drawLine(32f, 50f, 64f, 50f, line)
                c.drawLine(32f, 64f, 52f, 64f, line)
            }
            Glyph.GRID -> {
                c.drawRoundRect(16f, 16f, 80f, 80f, 8f, 8f, line)
                c.drawLine(48f, 16f, 48f, 80f, line)
                c.drawLine(16f, 48f, 80f, 48f, line)
            }
            Glyph.CUBE -> {
                c.drawPath(Path().apply { moveTo(48f, 14f); lineTo(80f, 32f); lineTo(80f, 64f); lineTo(48f, 82f); lineTo(16f, 64f); lineTo(16f, 32f); close() }, line)
                c.drawLine(48f, 48f, 48f, 82f, line)
                c.drawLine(48f, 48f, 80f, 32f, line)
                c.drawLine(48f, 48f, 16f, 32f, line)
            }
        }
        upload(bitmap)
    }

    private fun upload(bitmap: Bitmap) = Tex(Gl.texture(bitmap), bitmap.width, bitmap.height).also { bitmap.recycle() }

    companion object {
        const val PX = 56f
    }
}
