package com.bookscan.local.camera

import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlin.math.abs

enum class FlipState(val label: String) {
    ARMED("Turn page to auto-capture"),
    MOVING("Page flip detected..."),
    SETTLING("Hold steady..."),
    COOLDOWN("Saved! Turn next page")
}

class AutoFlipAnalyzer(
    private val isEnabled: () -> Boolean,
    private val onStateChanged: (FlipState, Float) -> Unit,
    private val onTriggerCapture: () -> Unit
) : ImageAnalysis.Analyzer {

    private var prevGrid: ByteArray? = null
    private var phase: FlipState = FlipState.ARMED
    private var steadySinceMs: Long = 0L
    private var cooldownUntilMs: Long = 0L
    private var lastAnalyzedMs: Long = 0L

    override fun analyze(image: ImageProxy) {
        try {
            if (!isEnabled()) {
                prevGrid = null
                phase = FlipState.ARMED
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalyzedMs < 140L) return
            lastAnalyzedMs = now

            val yPlane = image.planes[0]
            val buf = yPlane.buffer
            val rowStride = yPlane.rowStride
            val w = image.width
            val h = image.height

            val cols = 48
            val rows = 36
            val grid = ByteArray(cols * rows)
            val stepX = (w / cols).coerceAtLeast(1)
            val stepY = (h / rows).coerceAtLeast(1)

            var idx = 0
            for (r in 0 until rows) {
                val yOffset = (r * stepY) * rowStride
                for (c in 0 until cols) {
                    val pos = yOffset + c * stepX
                    grid[idx++] = if (pos < buf.limit()) buf.get(pos) else 0
                }
            }

            val prev = prevGrid
            if (prev != null && prev.size == grid.size) {
                var sumDiff = 0L
                for (i in grid.indices) {
                    val a = grid[i].toInt() and 0xFF
                    val b = prev[i].toInt() and 0xFF
                    sumDiff += abs(a - b)
                }
                val meanDiff = sumDiff.toFloat() / grid.size

                if (now < cooldownUntilMs) {
                    phase = FlipState.COOLDOWN
                    onStateChanged(phase, 0f)
                } else if (meanDiff > 11.5f) {
                    phase = FlipState.MOVING
                    steadySinceMs = 0L
                    onStateChanged(phase, 0f)
                } else if (phase == FlipState.MOVING && meanDiff < 4.2f) {
                    if (steadySinceMs == 0L) steadySinceMs = now
                    val elapsed = now - steadySinceMs
                    val progress = (elapsed / 750f).coerceIn(0f, 1f)
                    onStateChanged(FlipState.SETTLING, progress)
                    if (elapsed >= 750L) {
                        phase = FlipState.COOLDOWN
                        steadySinceMs = 0L
                        cooldownUntilMs = now + 1800L
                        onStateChanged(phase, 1f)
                        onTriggerCapture()
                    }
                } else if (phase == FlipState.COOLDOWN) {
                    phase = FlipState.ARMED
                    onStateChanged(phase, 0f)
                }
            }
            prevGrid = grid
        } finally {
            image.close()
        }
    }
}
