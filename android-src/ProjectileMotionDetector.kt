package com.example.brawldodge

import android.media.Image
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Conservative experimental detector:
 * - builds small moving, saturated components;
 * - follows them across consecutive frames;
 * - only reports a track whose projected path crosses the player danger zone.
 *
 * It is still a visual heuristic, not a trained Brawl Stars projectile model.
 */
class ProjectileMotionDetector {
    data class Threat(val moveX: Float, val moveY: Float)

    private data class Blob(
        val x: Float, val y: Float,
        val r: Float, val g: Float, val b: Float,
        val timestampNs: Long
    )

    private data class Track(
        val id: Int,
        val history: MutableList<Blob>,
        var missed: Int = 0,
        var triggered: Boolean = false
    ) {
        val last: Blob get() = history.last()
    }

    private var previousPixels: IntArray? = null
    private val tracks = ArrayList<Track>()
    private var nextTrackId = 1
    private var lastThreatAt = 0L
    @Volatile var diagnosticStatus: String = "анализ: ожидание"
        private set

    fun reset() {
        previousPixels = null
        tracks.clear()
        nextTrackId = 1
        lastThreatAt = 0L
        diagnosticStatus = "анализ: ожидание"
    }

    fun analyze(image: Image, frameNumber: Long = 0L): Threat? {
        val plane = image.planes.firstOrNull() ?: run {
            diagnosticStatus = "кадр: нет данных"
            return null
        }
        val buffer = plane.buffer.duplicate()
        val srcW = image.width
        val srcH = image.height
        if (srcW <= 0 || srcH <= 0 || plane.pixelStride < 3) {
            diagnosticStatus = "кадр: формат не поддержан"
            return null
        }

        // Fixed small frame keeps CPU load predictable on mid-range phones.
        val w = 180
        val h = (w.toFloat() * srcH / srcW).toInt().coerceAtLeast(1)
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
        if (old == null) {
            diagnosticStatus = "анализ: сбор первого кадра"
            return null
        }

        val mask = BooleanArray(w * h)
        // Ignore most status-bar / joystick / screen-edge animation noise.
        val left = (w * 0.07f).toInt()
        val right = (w * 0.93f).toInt()
        val top = (h * 0.12f).toInt()
        val bottom = (h * 0.88f).toInt()

        for (y in top until bottom) {
            for (x in left until right) {
                val i = y * w + x
                val now = pixels[i]
                val before = old[i]
                val r = (now shr 16) and 255
                val g = (now shr 8) and 255
                val b = now and 255
                val delta =
                    abs(r - ((before shr 16) and 255)) +
                    abs(g - ((before shr 8) and 255)) +
                    abs(b - (before and 255))
                val brightest = max(r, max(g, b))
                val darkest = min(r, min(g, b))
                val saturation = brightest - darkest

                // Small colorful moving objects only; broad flashes are rejected later.
                mask[i] = delta >= 78 && brightest >= 125 && saturation >= 48
            }
        }

        val blobs = components(mask, pixels, w, h, image.timestamp)
        updateTracks(blobs)
        diagnosticStatus = diagnosticLine(frameNumber, blobs.size)

        // The recorded training match places the controlled brawler slightly left of center.
        val playerX = w * 0.45f
        val playerY = h * 0.54f
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastThreatAt < 450L) {
            diagnosticStatus = "кадр:$frameNumber • пауза после угрозы • цель:фикс.(45%,54%)"
            return null
        }

        for (track in tracks) {
            if (track.triggered || track.history.size < 3) continue

            val first = track.history.first()
            val middle = track.history[track.history.lastIndex - 1]
            val last = track.last
            val elapsedSeconds = (last.timestampNs - first.timestampNs) / 1_000_000_000f
            if (elapsedSeconds < 0.025f) continue

            val vx = (last.x - first.x) / elapsedSeconds
            val vy = (last.y - first.y) / elapsedSeconds
            val speed2 = vx * vx + vy * vy
            if (speed2 < 100f || speed2 > 160_000f) continue

            // Reject tracks that are flickering or changing direction between frames.
            val dt1 = (middle.timestampNs - first.timestampNs) / 1_000_000_000f
            val dt2 = (last.timestampNs - middle.timestampNs) / 1_000_000_000f
            if (dt1 <= 0f || dt2 <= 0f) continue
            val vx1 = (middle.x - first.x) / dt1
            val vy1 = (middle.y - first.y) / dt1
            val vx2 = (last.x - middle.x) / dt2
            val vy2 = (last.y - middle.y) / dt2
            val segmentProduct = sqrt((vx1 * vx1 + vy1 * vy1) * (vx2 * vx2 + vy2 * vy2))
            if (segmentProduct < 1f) continue
            val directionAgreement = (vx1 * vx2 + vy1 * vy2) / segmentProduct
            if (directionAgreement < 0.35f) continue

            val rx = playerX - last.x
            val ry = playerY - last.y
            val approach = rx * vx + ry * vy
            if (approach <= 0f) continue

            // t is now seconds, independent of the phone's frame rate.
            val t = approach / speed2
            if (t !in 0.08f..1.50f) continue

            val closestX = last.x + vx * t
            val closestY = last.y + vy * t
            val missDistance = distance(closestX, closestY, playerX, playerY)
            val currentDistance = distance(last.x, last.y, playerX, playerY)

            if (missDistance > 10.5f || currentDistance !in 7f..92f) continue

            // Move perpendicular to the incoming trajectory, toward the side with
            // more screen space. This is deterministic, not a random left/right flip.
            val speed = sqrt(speed2)
            var dodgeX = -vy / speed
            var dodgeY = vx / speed
            val plusSpace = edgeClearance(playerX, playerY, dodgeX, dodgeY, w, h)
            val minusSpace = edgeClearance(playerX, playerY, -dodgeX, -dodgeY, w, h)
            if (minusSpace > plusSpace) {
                dodgeX = -dodgeX
                dodgeY = -dodgeY
            }

            track.triggered = true
            lastThreatAt = nowMs
            diagnosticStatus = "УГРОЗА id:${track.id} x:${last.x.toInt()} y:${last.y.toInt()} • ETA:${(t * 1000).toInt()}мс miss:${missDistance.toInt()}"
            return Threat(dodgeX, dodgeY)
        }
        diagnosticStatus = diagnosticLine(frameNumber, blobs.size)
        return null
    }


    private fun diagnosticLine(frameNumber: Long, blobCount: Int): String {
        val moving = tracks.filter { it.history.size >= 2 }
            .maxByOrNull { distance(it.last.x, it.last.y, it.history.first().x, it.history.first().y) }
        if (moving == null) {
            return "кадр:$frameNumber • цель:фикс.(45%,54%) • кандидатов:0"
        }
        val first = moving.history.first()
        val last = moving.last
        val dt = (last.timestampNs - first.timestampNs) / 1_000_000_000f
        val speed = if (dt > 0f) distance(last.x, last.y, first.x, first.y) / dt else 0f
        return "кадр:$frameNumber • цель:фикс.(45%,54%) • трек#${moving.id} x:${last.x.toInt()} y:${last.y.toInt()} v:${speed.toInt()}"
    }

    private fun updateTracks(blobs: List<Blob>) {
        val matched = HashSet<Int>()
        for (blob in blobs) {
            var bestTrack: Track? = null
            var bestDistance = Float.MAX_VALUE
            for (track in tracks) {
                if (track.id in matched || track.missed > 0) continue
                val old = track.last
                val d = distance(blob.x, blob.y, old.x, old.y)
                val colorDelta =
                    abs(blob.r - old.r) + abs(blob.g - old.g) + abs(blob.b - old.b)
                if (d <= 22f && colorDelta <= 230f && d < bestDistance) {
                    bestDistance = d
                    bestTrack = track
                }
            }

            if (bestTrack != null) {
                bestTrack.history.add(blob)
                if (bestTrack.history.size > 4) bestTrack.history.removeAt(0)
                bestTrack.missed = 0
                matched.add(bestTrack.id)
            } else {
                val track = Track(nextTrackId++, mutableListOf(blob))
                tracks.add(track)
                matched.add(track.id)
            }
        }

        for (track in tracks) {
            if (track.id !in matched) track.missed++
        }
        tracks.removeAll { it.missed > 1 || (it.triggered && it.missed > 0) }
    }

    private fun components(mask: BooleanArray, pixels: IntArray, w: Int, h: Int, timestampNs: Long): List<Blob> {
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
            var sumR = 0
            var sumG = 0
            var sumB = 0
            var count = 0
            var minX = w
            var minY = h
            var maxX = 0
            var maxY = 0

            while (head < tail) {
                val i = queue[head++]
                val x = i % w
                val y = i / w
                val color = pixels[i]
                sumR += (color shr 16) and 255
                sumG += (color shr 8) and 255
                sumB += color and 255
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

            val width = maxX - minX + 1
            val height = maxY - minY + 1
            if (count !in 3..120 || width !in 2..18 || height !in 2..18) continue

            val meanR = sumR.toFloat() / count
            val meanG = sumG.toFloat() / count
            val meanB = sumB.toFloat() / count
            val aspect = width.toFloat() / height.toFloat()
            val isRoundMarker = aspect in 0.72f..1.38f &&
                ((meanG > meanR * 1.12f && meanG > meanB * 1.05f) ||
                 (meanB > meanR * 1.12f && meanB > meanG * 1.02f))
            if (isRoundMarker) continue

            result.add(
                Blob(
                    sumX.toFloat() / count,
                    sumY.toFloat() / count,
                    meanR,
                    meanG,
                    meanB,
                    timestampNs
                )
            )
        }
        return result
    }

    private fun edgeClearance(x: Float, y: Float, dx: Float, dy: Float, w: Int, h: Int): Float {
        val candidates = ArrayList<Float>(2)
        if (dx > 0.001f) candidates.add((w - 5f - x) / dx)
        if (dx < -0.001f) candidates.add((5f - x) / dx)
        if (dy > 0.001f) candidates.add((h - 5f - y) / dy)
        if (dy < -0.001f) candidates.add((5f - y) / dy)
        return candidates.filter { it > 0f }.minOrNull() ?: 0f
    }

    private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return sqrt(dx * dx + dy * dy)
    }
}
