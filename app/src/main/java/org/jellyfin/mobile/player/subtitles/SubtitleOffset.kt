package org.jellyfin.mobile.player.subtitles

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import kotlin.math.max

/**
 * Crow's Nest: subtitle timing offset for the current playback session.
 *
 * Positive values show subtitles later, negative values earlier. There is no limit.
 * It resets to 0 whenever a new player is set up, so playback starts with no offset.
 *
 * - Earlier: the text renderer renders ahead of playback ([SubtitleOffsetRenderer]); upcoming cues
 *   are already buffered, so this works for embedded and external subtitles alike.
 * - Later: cues are held and shown once playback reaches their time plus the offset
 *   ([DelayedTextOutput]). Rendering behind playback doesn't work for embedded subtitles,
 *   because cues before the last seek point are gone.
 */
object SubtitleOffset {
    @Volatile
    var offsetMs: Long = 0L

    /** Current playback position in ms; set by the player owner, read on the app thread. */
    @Volatile
    var positionMs: (() -> Long)? = null

    /** How far ahead of playback the text renderer runs (only for "earlier"). */
    internal val renderAheadUs: Long get() = max(0L, -offsetMs) * 1000
}

@UnstableApi
class SubtitleOffsetRenderer(renderer: Renderer) : ForwardingRenderer(renderer) {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        super.render(positionUs + SubtitleOffset.renderAheadUs, elapsedRealtimeUs)
    }

    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        super.resetPosition(positionUs + SubtitleOffset.renderAheadUs, sampleStreamIsResetToKeyFrame)
    }
}

/**
 * Passes cues straight through, except with a positive offset: then each cue group is queued and
 * delivered when the playback position reaches (cue time + offset). Pausing just pauses the queue.
 */
@UnstableApi
class DelayedTextOutput(private val target: TextOutput, looper: Looper) : TextOutput {
    private val handler = Handler(looper)
    private val queue = ArrayDeque<Pair<Long, CueGroup>>() // due position (ms) to cues
    private val tick = object : Runnable {
        override fun run() {
            flush()
            if (queue.isNotEmpty()) handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCues(cueGroup: CueGroup) {
        val offset = SubtitleOffset.offsetMs
        if (offset <= 0 || cueGroup.presentationTimeUs == C.TIME_UNSET) {
            if (queue.isNotEmpty()) {
                queue.clear()
                handler.removeCallbacks(tick)
            }
            target.onCues(cueGroup)
            return
        }
        val due = cueGroup.presentationTimeUs / 1000 + offset
        // A cue earlier than what's queued means playback jumped back (seek): drop the stale queue
        if (queue.isNotEmpty() && due < queue.last().first) queue.clear()
        queue.addLast(due to cueGroup)
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    private fun flush() {
        val now = SubtitleOffset.positionMs?.invoke() ?: return
        while (queue.isNotEmpty() && queue.first().first <= now) {
            target.onCues(queue.removeFirst().second)
        }
    }

    private companion object {
        const val TICK_MS = 40L
    }
}
