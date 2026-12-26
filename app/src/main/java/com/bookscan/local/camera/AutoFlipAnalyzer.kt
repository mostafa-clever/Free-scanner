package com.bookscan.local.camera

import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.bookscan.local.nativeengine.NativeScanner
import kotlin.math.abs

enum class FlipState(val label: String) {
    ARMED("Turn page to auto-capture"),
    MOVING("Page flip detected..."),
    SETTLING("Hold steady..."),
    COOLDOWN("Saved! Turn next page")
}

/**
 * Runs BOTH live boundary detection (for real-time viewfinder overlay)
 * AND lightweight auto-flip/stability detection directly on the Y-plane (<2ms).
 */
class AutoFlipAnalyzer(
    private val isAutoFlipEnabled: () -> Boolean,
    private val onLiveQuad: (FloatArray) -> Unit,
    private val onStateChanged: (FlipState, Float) -> Unit,
    private val onTriggerCapture: () -> Unit
) : ImageAnalysis.Analyzer {

    private var prevGrid: ByteArray? = null
    private var smoothQuad: FloatArray? = null
    private var phase: FlipState = FlipState.ARMED
    private var steadySinceMs: Long = 0L
    private var cooldownUntilMs: Long = 0L
    private var lastAnalyzedMs: Long = 0L

    override fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAnalyzedMs < 110L) return
            lastAnalyzedMs = now

            val yPlane = image.planes[0]
            val buf = yPlane.buffer
            val rowStride = yPlane.rowStride
            val srcW = image.width
            val srcH = image.height
            val rot = image.imageInfo.rotationDegrees

            // Sample upright portrait grid (96 x 128 or 128 x 96) so quad matches PreviewView orientation!
            val uprightW = if (rot == 90 || rot == 270) 84 else 112
            val uprightH = if (rot == 90 || rot == 270) 112 else 84
            val grid = ByteArray(uprightW * uprightH)

            for (uy in 0 until uprightH) {
                for (ux in 0 until uprightW) {
                    val sx: Int
                    val sy: Int
                    when (rot) {
                        90 -> {
                            sx = (uy * srcW) / uprightH
                            sy = ((uprightW - 1 - ux) * srcH) / uprightW
                        }
                        270 -> {
                            sx = ((uprightH - 1 - uy) * srcW) / uprightH
                            sy = (ux * srcH) / uprightW
                        }
                        180 -> {
                            sx = ((uprightW - 1 - ux) * srcW) / uprightW
                            sy = ((uprightH - 1 - uy) * srcH) / uprightH
                        }
                        else -> {
                            sx = (ux * srcW) / uprightW
                            sy = (uy * srcH) / uprightH
                        }
                    }
                    val pos = sy.coerceIn(0, srcH - 1) * rowStride + sx.coerceIn(0, srcW - 1)
                    grid[uy * uprightW + ux] = if (pos < buf.limit()) buf.get(pos) else 0
                }
            }

            // 1. Live boundary quad detection + temporal smoothing (prevents jitter)
            val detected = NativeScanner.detectLiveQuadYPlane(grid, uprightW, uprightH)
            val prevQ = smoothQuad
            val smoothed = if (prevQ == null || prevQ.size != 10) {
                detected
            } else {
                FloatArray(10) { i -> prevQ[i] * 0.65f + detected[i] * 0.35f }
            }
            smoothQuad = smoothed
            onLiveQuad(smoothed)

            // 2. Auto-Flip motion & stability detector
            if (!isAutoFlipEnabled()) {
                prevGrid = grid
                phase = FlipState.ARMED
                return
            }

            val prev = prevGrid
            if (prev != null && prev.size == grid.size) {
                var sumDiff = 0L
                var count = 0
                for (i in grid.indices step 3) {
                    val a = grid[i].toInt() and 0xFF
                    val b = prev[i].toInt() and 0xFF
                    sumDiff += abs(a - b)
                    count++
                }
                val meanDiff = sumDiff.toFloat() / count.coerceAtLeast(1)

                if (now < cooldownUntilMs) {
                    phase = FlipState.COOLDOWN
                    onStateChanged(phase, 0f)
                } else if (meanDiff > 11.0f) {
                    phase = FlipState.MOVING
                    steadySinceMs = 0L
                    onStateChanged(phase, 0f)
                } else if (phase == FlipState.MOVING && meanDiff < 4.5f) {
                    if (steadySinceMs == 0L) steadySinceMs = now
                    val elapsed = now - steadySinceMs
                    val progress = (elapsed / 700f).coerceIn(0f, 1f)
                    onStateChanged(FlipState.SETTLING, progress)
                    if (elapsed >= 700L) {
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
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }
}
