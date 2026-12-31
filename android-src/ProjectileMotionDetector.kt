package com.example.brawldodge

import android.media.Image
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Experimental first-pass detector. It tracks small, bright, saturated moving
 * regions and checks whether their estimated short path crosses the screen
 * center (the approximate camera-following player area in Brawl Stars).
 */
class ProjectileMotionDetector {
    enum class DodgeAxis { HORIZONTAL, VERTICAL }
    private data class Blob(val x: Float, val y: Float)

    private var previousPixels: IntArray? = null
    private var previousBlobs: List<Blob> = emptyList()

    fun reset() {
        previousPixels = null
        previousBlobs = emptyList()
    }

    fun analyze(image: Image): DodgeAxis? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0) return null

        val w = 160
        val h = (w.toFloat() * srcH / srcW).toInt().coerceIn(90, 180)
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val sy = (y.toLong() * srcH / h).toInt().coerceAtMost(srcH - 1)
            for (x in 0 until w) {
                val sx = (x.toLong() * srcW / w).toInt().coerceAtMost(srcW - 1)
                val offset = sy * plane.rowStride + sx * plane.pixelStride
                if (offset + 2 >= buffer.limit()) continue
                val r = buffer.get(offset).toInt() and 255
                val g = buffer.get(offset + 1).toInt() and 255
                val b = buffer.get(offset + 2).toInt() and 255
                pixels[y * w + x] = (r shl 16) or (g shl 8) or b
            }
        }

        val old = previousPixels
        previousPixels = pixels
        if (old == null) return null

        val moving = BooleanArray(w * h)
        for (y in 8 until h - 12) {
            for (x in 5 until w - 5) {
                val i = y * w + x
                val now = pixels[i]
                val before = old[i]
                val r = (now shr 16) and 255
                val g = (now shr 8) and 255
                val b = now and 255
                val delta = abs(r - ((before shr 16) and 255)) +
                    abs(g - ((before shr 8) and 255)) +
                    abs(b - (before and 255))
                val bright = max(r, max(g, b))
                val saturated = bright - min(r, min(g, b))
                moving[i] = delta >= 85 && bright >= 115 && saturated >= 35
            }
        }

        val blobs = components(moving, w, h)
        val oldBlobs = previousBlobs
        previousBlobs = blobs
        if (oldBlobs.isEmpty() || blobs.isEmpty()) return null

        val playerX = w * 0.5f
        val playerY = h * 0.53f
        for (blob in blobs) {
            var match: Blob? = null
            var best = Float.MAX_VALUE
            for (prior in oldBlobs) {
                val d = distance(blob.x, blob.y, prior.x, prior.y)
                if (d < best) {
                    best = d
                    match = prior
                }
            }
            val prior = match ?: continue
            if (best > 16f) continue

            val vx = blob.x - prior.x
            val vy = blob.y - prior.y
            val speed2 = vx * vx + vy * vy
            if (speed2 < 1.4f) continue

            val rx = playerX - blob.x
            val ry = playerY - blob.y
            val t = ((rx * vx + ry * vy) / speed2).coerceIn(0f, 3f)
            if (t < 0.2f) continue
            val nearestX = blob.x + vx * t
            val nearestY = blob.y + vy * t
            val miss = distance(nearestX, nearestY, playerX, playerY)
            val current = distance(blob.x, blob.y, playerX, playerY)

            // Small central danger radius limits some background false positives.
            if (miss < 13f && current < 38f) {
                return if (abs(vx) >= abs(vy)) DodgeAxis.VERTICAL else DodgeAxis.HORIZONTAL
            }
        }
        return null
    }

    private fun components(mask: BooleanArray, w: Int, h: Int): List<Blob> {
        val seen = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        val result = ArrayList<Blob>()
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            seen[start] = true
            var sumX = 0
            var sumY = 0
            var count = 0
            var minX = w
            var minY = h
            var maxX = 0
            var maxY = 0
            while (head < tail) {
                val i = queue[head++]
                val x = i % w
                val y = i / w
                sumX += x
                sumY += y
                count++
                minX = min(minX, x)
                minY = min(minY, y)
                maxX = max(maxX, x)
                maxY = max(maxY, y)
                for (dy in -1..1) for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val ni = ny * w + nx
                    if (mask[ni] && !seen[ni]) {
                        seen[ni] = true
                        queue[tail++] = ni
                    }
                }
            }
            if (count in 2..36 && maxX - minX < 8 && maxY - minY < 8) {
                result.add(Blob(sumX.toFloat() / count, sumY.toFloat() / count))
            }
        }
        return result
    }

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return sqrt(dx * dx + dy * dy)
    }
}
