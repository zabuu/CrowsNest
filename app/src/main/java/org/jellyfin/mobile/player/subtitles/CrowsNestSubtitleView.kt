package org.jellyfin.mobile.player.subtitles

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.TypefaceSpan
import android.view.View
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.text.Cue
import org.jellyfin.mobile.R
import timber.log.Timber
import kotlin.math.max
import kotlin.math.min

/**
 * Crow's Nest: draws text subtitles Apple-style. Picture-based subtitles (PGS etc.) stay with
 * media3's SubtitleView; this view sits inside it and only handles cues that have text.
 *
 * - Inter Medium (the open typeface closest to Apple's SF Pro), light silver instead of pure white,
 *   a thin round-joined dark outline plus a soft shadow, all anti-aliased.
 * - Placement follows the picture, not the screen: when the film has black bars tall enough for a
 *   line of text, subtitles sit in the bar; otherwise they sit right against the picture's edge,
 *   inside it. Cues positioned near the top go to the top edge the same way.
 */
class CrowsNestSubtitleView(context: Context) : View(context) {
    private val typeface: Typeface = runCatching { ResourcesCompat.getFont(context, R.font.inter_subtitle) }.getOrNull()
        ?: Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val flags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
    private val fillPaint = TextPaint(flags).apply {
        typeface = this@CrowsNestSubtitleView.typeface
        color = SILVER
        style = Paint.Style.FILL
    }
    private val strokePaint = TextPaint(flags).apply {
        typeface = this@CrowsNestSubtitleView.typeface
        color = OUTLINE
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private var cues: List<Cue> = emptyList()
    private var videoAspect = 0f // displayed picture width / height; 0 = unknown (assume it fills the view)
    private var placed: List<Placed> = emptyList()
    private var dirty = true

    /** Set when drawing failed; the caller then hands all cues back to media3's own view. */
    var failed = false
        private set

    private class Placed(val fill: StaticLayout, val stroke: StaticLayout, val x: Float, val y: Float)

    fun setCues(newCues: List<Cue>) {
        val text = newCues.filter { it.text != null && it.bitmap == null }
        if (text.isEmpty() && cues.isEmpty()) return
        cues = text
        dirty = true
        invalidate()
    }

    fun setVideoAspect(aspect: Float) {
        if (aspect == videoAspect) return
        videoAspect = aspect
        dirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        dirty = true
    }

    override fun onDraw(canvas: Canvas) {
        if (cues.isEmpty() || width == 0 || height == 0) return
        try {
            if (dirty) {
                placed = layoutCues()
                dirty = false
            }
            for (p in placed) {
                canvas.save()
                canvas.translate(p.x, p.y)
                p.stroke.draw(canvas)
                p.fill.draw(canvas)
                canvas.restore()
            }
        } catch (e: Exception) {
            Timber.e(e, "Crow's Nest subtitles: drawing failed, falling back to media3")
            failed = true
            cues = emptyList()
            placed = emptyList()
        }
    }

    private fun layoutCues(): List<Placed> {
        val viewW = width.toFloat()
        val viewH = height.toFloat()

        // Where the picture is (letterboxed films leave bars at the top and bottom)
        var frameW = viewW
        var frameH = viewH
        if (videoAspect > 0f) {
            if (videoAspect > viewW / viewH) frameH = viewW / videoAspect else frameW = viewH * videoAspect
        }
        val frameTop = (viewH - frameH) / 2f
        val frameBottom = frameTop + frameH
        val bar = frameTop // height of each black bar (0 when the picture fills the screen vertically)
        val frameLeft = (viewW - frameW) / 2f

        val textSize = viewH * TEXT_SIZE_FRACTION
        fillPaint.textSize = textSize
        strokePaint.textSize = textSize
        strokePaint.strokeWidth = textSize * OUTLINE_WIDTH_FRACTION
        fillPaint.setShadowLayer(textSize * SHADOW_RADIUS_FRACTION, 0f, textSize * SHADOW_DY_FRACTION, SHADOW)

        val maxWidth = (frameW * MAX_WIDTH_FRACTION).toInt().coerceAtLeast(1)
        val oneLine = fillPaint.fontMetrics.let { it.descent - it.ascent } * LINE_SPACING
        val edge = viewH * EDGE_MARGIN_FRACTION // gap to the screen edge when sitting in a bar
        val inside = viewH * INSIDE_MARGIN_FRACTION // gap to the picture edge when sitting on the picture
        val fitsInBar = bar >= oneLine + edge

        val top = ArrayList<Pair<StaticLayout, StaticLayout>>()
        val bottom = ArrayList<Pair<StaticLayout, StaticLayout>>()
        for (cue in cues) {
            val text = cleanText(cue.text ?: continue)
            if (text.isBlank()) continue
            val pair = build(text, fillPaint, maxWidth) to build(text, strokePaint, maxWidth)
            if (isTop(cue)) top.add(pair) else bottom.add(pair)
        }

        val result = ArrayList<Placed>()
        // Bottom: the block grows upwards from its baseline edge; in a bar, one line sits centred in it
        var y = if (fitsInBar) viewH - max(edge, (bar - oneLine) / 2f) else frameBottom - inside
        for ((fill, stroke) in bottom.asReversed()) {
            y -= fill.height
            result.add(Placed(fill, stroke, frameLeft + (frameW - fill.width) / 2f, y))
        }
        // Top: grows downwards
        y = if (fitsInBar) max(edge, (bar - oneLine) / 2f) else frameTop + inside
        for ((fill, stroke) in top) {
            result.add(Placed(fill, stroke, frameLeft + (frameW - fill.width) / 2f, y))
            y += fill.height
        }
        return result
    }

    private fun build(text: CharSequence, paint: TextPaint, maxWidth: Int): StaticLayout {
        // Lay out at the widest line's width so the block can be centred on the picture
        var widest = 0f
        for (line in text.split('\n')) widest = max(widest, paint.measureText(line))
        // (slack: bold/italic spans measure wider than the plain text)
        val width = min(maxWidth, (widest * 1.08f).toInt() + 2 + paint.strokeWidth.toInt() * 2).coerceAtLeast(1)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, LINE_SPACING)
            .setIncludePad(false)
            .build()
    }

    /** Keeps italics/bold/underline from the subtitle file; drops its colours, sizes and fonts. */
    private fun cleanText(text: CharSequence): CharSequence {
        if (text !is Spanned) return text
        val s = SpannableString(text)
        for (type in arrayOf(ForegroundColorSpan::class.java, BackgroundColorSpan::class.java, AbsoluteSizeSpan::class.java,
            RelativeSizeSpan::class.java, TypefaceSpan::class.java)) {
            for (span in s.getSpans(0, s.length, type)) s.removeSpan(span)
        }
        return s
    }

    private fun isTop(cue: Cue): Boolean {
        if (cue.line == Cue.DIMEN_UNSET) return false
        return when (cue.lineType) {
            Cue.LINE_TYPE_FRACTION -> cue.line < 0.5f
            Cue.LINE_TYPE_NUMBER -> cue.line >= 0f // non-negative line numbers count from the top
            else -> false
        }
    }

    private companion object {
        const val SILVER = 0xFFE4E6EA.toInt()
        const val OUTLINE = 0xF0121212.toInt()
        const val SHADOW = 0x8C000000.toInt()
        const val TEXT_SIZE_FRACTION = 0.052f // of the screen height, like media3's default
        const val OUTLINE_WIDTH_FRACTION = 0.07f // stroke width; half of it shows outside the letters
        const val SHADOW_RADIUS_FRACTION = 0.1f
        const val SHADOW_DY_FRACTION = 0.025f
        const val LINE_SPACING = 1.04f
        const val MAX_WIDTH_FRACTION = 0.86f
        const val EDGE_MARGIN_FRACTION = 0.02f
        const val INSIDE_MARGIN_FRACTION = 0.016f
    }
}
