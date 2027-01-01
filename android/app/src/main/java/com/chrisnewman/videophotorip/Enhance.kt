package com.chrisnewman.videophotorip

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/*
 * Turning a video frame into a photo: AI upscaling, then a finishing pass.
 * The same method as videophotorip/enhance.py in the Windows app. Nothing here
 * depends on Android, so it is unit tested on an ordinary computer.
 */

/** A picture of packed 0xAARRGGBB pixels. */
interface Raster {
    val width: Int
    val height: Int
    fun read(into: IntArray, x: Int, y: Int, w: Int, h: Int)
    fun write(from: IntArray, x: Int, y: Int, w: Int, h: Int)
}

private const val MODEL_SCALE = 4
private const val TILE = 256   // part of each tile that is kept
private const val MARGIN = 32  // extra context around it, so that tiles join invisibly
private const val SIZE = TILE + 2 * MARGIN

class Upscaler(model: ByteArray, threads: Int) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = OrtSession.SessionOptions().use {
        it.setIntraOpNumThreads(threads)
        env.createSession(model, it)
    }

    override fun close() = session.close()

    /**
     * Enlarge [source] by 2 or 4 into [target], which must already be that size.
     * With [onlyFaces], [target] holds an earlier result and only the parts with
     * faces are redone.
     */
    fun upscale(source: Raster, target: Raster, scale: Int, faces: FaceKeeper? = null, onlyFaces: Boolean = false,
                progress: (Float) -> Unit = {}, cancelled: () -> Boolean = { false }) {
        val (width, height) = source.width to source.height
        val cols = (width + TILE - 1) / TILE
        val rows = (height + TILE - 1) / TILE
        val area = SIZE * SIZE
        val tile = FloatArray(3 * area)
        val pixels = IntArray(area)
        val buffer = ByteBuffer.allocateDirect(tile.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val side = SIZE * MODEL_SCALE
        val big = FloatArray(3 * side * side)
        val tiles = (0 until rows * cols).filter {
            !onlyFaces || keep(faces, it % cols * TILE, it / cols * TILE) != null
        }
        for ((done, i) in tiles.withIndex()) {
            if (cancelled()) throw CancellationException()
            val x = i % cols * TILE
            val y = i / cols * TILE
            readPadded(source, x - MARGIN, y - MARGIN, pixels)
            for (p in 0 until area) {
                val c = pixels[p]
                tile[p] = (c shr 16 and 255) / 255f
                tile[area + p] = (c shr 8 and 255) / 255f
                tile[2 * area + p] = (c and 255) / 255f
            }
            buffer.clear()
            buffer.put(tile).flip()
            OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { input ->
                session.run(mapOf("input" to input)).use { (it[0] as OnnxTensor).floatBuffer.get(big) }
            }
            restoreTruth(big, tile, keep(faces, x, y), faces?.strength ?: 0f)
            writeTile(big, target, x, y, min(TILE, width - x), min(TILE, height - y), scale)
            progress((done + 1f) / tiles.size)
        }
    }

    private fun keep(faces: FaceKeeper?, x: Int, y: Int) = faces?.mask(x - MARGIN, y - MARGIN, SIZE, SIZE)

    /** Read a SIZE x SIZE square, repeating the edge pixels outside the picture. */
    private fun readPadded(source: Raster, left: Int, top: Int, out: IntArray) {
        val x0 = max(0, left)
        val y0 = max(0, top)
        val w = min(source.width, left + SIZE) - x0
        val h = min(source.height, top + SIZE) - y0
        val part = IntArray(w * h)
        source.read(part, x0, y0, w, h)
        for (y in 0 until SIZE) {
            val sy = (top + y - y0).coerceIn(0, h - 1)
            for (x in 0 until SIZE) out[y * SIZE + x] = part[sy * w + (left + x - x0).coerceIn(0, w - 1)]
        }
    }

    /**
     * Correct the model's small colour shifts against the real frame, and mix in
     * a little of the real texture so that skin doesn't look plastic: a lot of
     * it where [keep] (0 to 1, times [strength]) says so.
     */
    private fun restoreTruth(big: FloatArray, tile: FloatArray, keep: FloatArray?, strength: Float) {
        val real = keep?.let { enlarge(it, SIZE, SIZE, MODEL_SCALE, cubic = false) }
        inParallel(3) { c -> restoreChannel(big, tile, c, real, strength) }
    }

    private fun restoreChannel(big: FloatArray, tile: FloatArray, c: Int, keep: FloatArray?, strength: Float) {
        val area = SIZE * SIZE
        val side = SIZE * MODEL_SCALE
        val base = c * side * side
        val real = tile.copyOfRange(c * area, (c + 1) * area)
        val plain = enlarge(real, SIZE, SIZE, MODEL_SCALE, cubic = true)
        for (p in plain.indices) {
            val share = if (keep == null) 0.15f else 0.15f + 0.85f * strength * keep[p]
            big[base + p] += (plain[p] - big[base + p]) * share
        }
        for (y in 0 until SIZE) for (x in 0 until SIZE) {
            var sum = 0f
            for (dy in 0 until MODEL_SCALE) {
                val row = base + (y * MODEL_SCALE + dy) * side + x * MODEL_SCALE
                for (dx in 0 until MODEL_SCALE) sum += big[row + dx]
            }
            real[y * SIZE + x] -= sum / (MODEL_SCALE * MODEL_SCALE)
        }
        val drift = enlarge(gaussian(real, SIZE, SIZE, 4f), SIZE, SIZE, MODEL_SCALE, cubic = false)
        for (p in drift.indices) big[base + p] += drift[p]
    }

    private fun writeTile(big: FloatArray, target: Raster, x: Int, y: Int, w: Int, h: Int, scale: Int) {
        val side = SIZE * MODEL_SCALE
        val step = MODEL_SCALE / scale
        val out = IntArray(w * scale * h * scale)
        for (oy in 0 until h * scale) for (ox in 0 until w * scale) {
            var color = 255
            for (c in 0 until 3) {
                var sum = 0f
                for (dy in 0 until step) for (dx in 0 until step) {
                    sum += big[(c * side + MARGIN * MODEL_SCALE + oy * step + dy) * side +
                            MARGIN * MODEL_SCALE + ox * step + dx]
                }
                color = color shl 8 or toByte(sum / (step * step))
            }
            out[oy * w * scale + ox] = color
        }
        target.write(out, x * scale, y * scale, w * scale, h * scale)
    }
}

/**
 * A restrained photo edit: white balance, light, clarity, colour, sharpening.
 * Every correction is measured from the picture and capped, so that a frame
 * that is meant to be dark or warm stays that way. [strength] 1 is natural.
 * [faces], in the original frame's coordinates, get only the overall light and
 * colour: added local contrast makes blurred features look like blotches.
 */
fun finish(source: Raster, target: Raster, strength: Float, scale: Int, faces: FaceKeeper? = null) {
    val (width, height) = source.width to source.height
    val small = shrink(source, 1024)
    val curves = measureCurves(small, strength)
    val toned = FloatArray(small.w * small.h) { p ->
        var luma = 0f
        for (c in 0 until 3) {
            val v = small.rgb[c][p] * 255
            val i = min(v.toInt(), 254)
            luma += LUMA[c] * (curves[c][i] + (curves[c][i + 1] - curves[c][i]) * (v - i))
        }
        luma
    }
    // Edge-preserving base layer: boosting what differs from it adds depth
    // without halos around strong edges.
    val base = guidedBlur(toned, small.w, small.h, max(4, max(small.w, small.h) / 40))

    val radius = 0.5f * scale
    val pad = (4 * radius).toInt() + 2
    val strip = 64
    val kept = faces?.scaled(scale)
    inParallel((height + strip - 1) / strip) { s ->
        val top = s * strip
        val bottom = min(top + strip, height)
        val y0 = max(0, top - pad)
        val y1 = min(height, bottom + pad)
        val rows = y1 - y0
        val pixels = IntArray(width * rows)
        synchronized(source) { source.read(pixels, 0, y0, width, rows) }
        val luma = FloatArray(pixels.size) { p ->
            val c = pixels[p]
            LUMA[0] * curves[0][c shr 16 and 255] + LUMA[1] * curves[1][c shr 8 and 255] +
                    LUMA[2] * curves[2][c and 255]
        }
        val soft = gaussian(luma, width, rows, radius)
        val mask = kept?.mask(0, top, width, bottom - top)
        val random = Random(s.toLong())
        val out = IntArray(width * (bottom - top))
        for (y in top until bottom) {
            val by = ((y + 0.5f) * small.h / height - 0.5f).coerceIn(0f, small.h - 1f)
            val iy = by.toInt()
            val fy = by - iy
            val line0 = iy * small.w
            val line1 = min(iy + 1, small.h - 1) * small.w
            for (x in 0 until width) {
                val bx = ((x + 0.5f) * small.w / width - 0.5f).coerceIn(0f, small.w - 1f)
                val ix = bx.toInt()
                val fx = bx - ix
                val jx = min(ix + 1, small.w - 1)
                val local = (base[line0 + ix] * (1 - fx) + base[line0 + jx] * fx) * (1 - fy) +
                        (base[line1 + ix] * (1 - fx) + base[line1 + jx] * fx) * fy
                val p = (y - y0) * width + x
                val l = luma[p]
                var change = 0.22f * strength * (l - local).coerceIn(-0.15f, 0.15f) * 4 * l * (1 - l)
                change += (0.35f * strength * (l - soft[p])).coerceIn(-0.06f, 0.06f)
                val free = if (mask == null) 1f else 1 - kept.strength * mask[(y - top) * width + x]
                change *= free
                // Very fine grain keeps smooth areas from looking synthetic or banding.
                // The sum of two uniform values is close enough to a bell curve.
                change += (random.nextFloat() + random.nextFloat() - 1f) * 0.0073f

                val c = pixels[p]
                val r = curves[0][c shr 16 and 255]
                val g = curves[1][c shr 8 and 255]
                val b = curves[2][c and 255]
                // Vibrance: muted colours gain more than ones that are already strong.
                val spread = max(r, max(g, b)) - min(r, min(g, b))
                val vibrance = 1 + 0.14f * strength * free * (1 - min(spread * 1.5f, 1f))
                out[(y - top) * width + x] = (255 shl 24) or
                        (toByte(l + (r - l) * vibrance + change) shl 16) or
                        (toByte(l + (g - l) * vibrance + change) shl 8) or
                        toByte(l + (b - l) * vibrance + change)
            }
        }
        synchronized(target) { target.write(out, 0, top, width, bottom - top) }
    }
}

/** How crisp a picture is. Only comparable between frames of the same size. */
fun sharpness(pixels: IntArray, width: Int, height: Int): Double {
    val gray = FloatArray(pixels.size) { p ->
        val c = pixels[p]
        0.299f * (c shr 16 and 255) + 0.587f * (c shr 8 and 255) + 0.114f * (c and 255)
    }
    // A little smoothing first, so noise doesn't count as detail.
    val soft = gaussian(gray, width, height, 1f)
    var sum = 0.0
    var squares = 0.0
    for (y in 1 until height - 1) for (x in 1 until width - 1) {
        val p = y * width + x
        val edge = (soft[p - 1] + soft[p + 1] + soft[p - width] + soft[p + width] - 4 * soft[p]).toDouble()
        sum += edge
        squares += edge * edge
    }
    val n = max(1, (width - 2) * (height - 2))
    return squares / n - (sum / n) * (sum / n)
}

private val LUMA = floatArrayOf(0.299f, 0.587f, 0.114f)

private fun toByte(v: Float) = (v.coerceIn(0f, 1f) * 255 + 0.5f).toInt()

internal class Small(val w: Int, val h: Int, val rgb: Array<FloatArray>)

/** An averaged copy whose longer side is at most [limit], as values from 0 to 1. */
internal fun shrink(source: Raster, limit: Int): Small {
    val ratio = min(1f, limit.toFloat() / max(source.width, source.height))
    val w = max(1, Math.round(source.width * ratio))
    val h = max(1, Math.round(source.height * ratio))
    val rgb = Array(3) { FloatArray(w * h) }
    inParallel(h) { y ->
        val y0 = (y.toLong() * source.height / h).toInt()
        val y1 = max(y0 + 1, ((y + 1L) * source.height / h).toInt())
        val line = IntArray(source.width * (y1 - y0))
        synchronized(source) { source.read(line, 0, y0, source.width, y1 - y0) }
        for (x in 0 until w) {
            val x0 = (x.toLong() * source.width / w).toInt()
            val x1 = max(x0 + 1, ((x + 1L) * source.width / w).toInt())
            var r = 0
            var g = 0
            var b = 0
            for (sy in 0 until y1 - y0) for (sx in x0 until x1) {
                val c = line[sy * source.width + sx]
                r += c shr 16 and 255
                g += c shr 8 and 255
                b += c and 255
            }
            val n = 255f * (y1 - y0) * (x1 - x0)
            rgb[0][y * w + x] = r / n
            rgb[1][y * w + x] = g / n
            rgb[2][y * w + x] = b / n
        }
    }
    return Small(w, h, rgb)
}

/** One 256-entry lookup curve per channel: white balance plus light. */
private fun measureCurves(small: Small, strength: Float): Array<FloatArray> {
    val amount = min(strength, 1.5f).toDouble()
    val (r, g, b) = small.rgb
    val n = r.size
    val sums = DoubleArray(3)
    var neutral = 0
    for (p in 0 until n) {
        val low = min(r[p], min(g[p], b[p]))
        val high = max(r[p], max(g[p], b[p]))
        if (high - low < 0.2f && low > 0.15f && high < 0.95f) {
            neutral++
            for (c in 0 until 3) sums[c] += small.rgb[c][p].toDouble()
        }
    }
    val gains = DoubleArray(3) { 1.0 }
    if (neutral > 0.05 * n) {
        val mean = sums.average()
        for (c in 0 until 3) gains[c] = (mean / sums[c]).pow(0.5 * amount).coerceIn(0.94, 1.06)
    }
    val luma = FloatArray(n) { p ->
        var l = 0.0
        for (c in 0 until 3) l += LUMA[c] * min(small.rgb[c][p] * gains[c], 1.0)
        l.toFloat()
    }
    luma.sort()
    fun percentile(q: Double) = luma[Math.round(q * (n - 1)).toInt()].toDouble()
    val white = percentile(0.998)
    val black = min(percentile(0.002), 0.04) * min(amount, 1.0)
    var stretch = 1 + ((1 / max(white - black, 0.1)).coerceIn(1.0, 1.15) - 1) * min(amount, 1.0)
    if (white < 0.3) stretch = 1.0  // a night scene or a fade: leave it dark
    val median = ((percentile(0.5) - black) * stretch).coerceIn(0.02, 0.98)
    val gamma = (ln(0.45) / ln(median)).coerceIn(1 - 0.15 * amount, 1 + 0.08 * amount)
    return Array(3) { c ->
        FloatArray(256) { i ->
            val y = ((i / 255.0 * gains[c] - black) * stretch).coerceIn(0.0, 1.0).pow(gamma)
            // Gentle S-curve.
            (y + 0.03 * amount * sin(2 * Math.PI * (y - 0.5)) / 2).coerceIn(0.0, 1.0).toFloat()
        }
    }
}

private fun guidedBlur(x: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
    val mean = boxBlur(x, w, h, radius)
    val a = boxBlur(FloatArray(x.size) { x[it] * x[it] }, w, h, radius)
    for (p in a.indices) {
        val variance = a[p] - mean[p] * mean[p]
        a[p] = variance / (variance + 0.01f)
    }
    val b = boxBlur(FloatArray(x.size) { mean[it] * (1 - a[it]) }, w, h, radius)
    val a2 = boxBlur(a, w, h, radius)
    return FloatArray(x.size) { a2[it] * x[it] + b[it] }
}

private fun mirror(i: Int, n: Int): Int {
    if (n == 1) return 0
    val m = Math.floorMod(i, 2 * n - 2)
    return if (m < n) m else 2 * n - 2 - m
}

private fun boxBlur(x: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
    val size = 2 * radius + 1
    fun pass(src: FloatArray, dst: FloatArray, lines: Int, n: Int, lineStep: Int, step: Int) {
        for (line in 0 until lines) {
            val at = line * lineStep
            var sum = 0.0
            for (i in -radius..radius) sum += src[at + mirror(i, n) * step].toDouble()
            for (i in 0 until n) {
                dst[at + i * step] = (sum / size).toFloat()
                sum += src[at + mirror(i + radius + 1, n) * step] - src[at + mirror(i - radius, n) * step].toDouble()
            }
        }
    }
    val across = FloatArray(x.size)
    val out = FloatArray(x.size)
    pass(x, across, h, w, w, 1)
    pass(across, out, w, h, 1, w)
    return out
}

internal fun gaussian(x: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
    val r = ceil(4 * sigma).toInt()
    val kernel = FloatArray(2 * r + 1) { exp(-(it - r) * (it - r) / (2 * sigma * sigma)) }
    val total = kernel.sum()
    for (i in kernel.indices) kernel[i] /= total
    val across = FloatArray(x.size)
    for (y in 0 until h) {
        val row = y * w
        for (i in 0 until w) {
            var sum = 0f
            if (i >= r && i < w - r) for (k in kernel.indices) sum += kernel[k] * x[row + i - r + k]
            else for (k in kernel.indices) sum += kernel[k] * x[row + mirror(i - r + k, w)]
            across[row + i] = sum
        }
    }
    val out = FloatArray(x.size)
    for (y in 0 until h) for (k in kernel.indices) {
        val from = mirror(y - r + k, h) * w
        val weight = kernel[k]
        for (i in 0 until w) out[y * w + i] += weight * across[from + i]
    }
    return out
}

/** Enlarge one channel, smoothly ([cubic]) or linearly. */
private fun enlarge(x: FloatArray, w: Int, h: Int, scale: Int, cubic: Boolean): FloatArray {
    val taps = if (cubic) 4 else 2
    fun weight(d: Float): Float {
        val t = abs(d)
        if (!cubic) return max(0f, 1 - t)
        val a = -0.75f
        return when {
            t <= 1 -> ((a + 2) * t - (a + 3)) * t * t + 1
            t < 2 -> ((a * t - 5 * a) * t + 8 * a) * t - 4 * a
            else -> 0f
        }
    }
    // Every group of `scale` output pixels uses the same weights.
    val offset = FloatArray(scale) { (it + 0.5f) / scale - 0.5f }
    val first = IntArray(scale) { floor(offset[it]).toInt() - (taps / 2 - 1) }
    val weights = Array(scale) { s -> FloatArray(taps) { weight(offset[s] - (first[s] + it)) } }
    val bw = w * scale
    val across = FloatArray(bw * h)
    for (y in 0 until h) for (i in 0 until w) for (s in 0 until scale) {
        var sum = 0f
        for (t in 0 until taps) sum += weights[s][t] * x[y * w + (i + first[s] + t).coerceIn(0, w - 1)]
        across[y * bw + i * scale + s] = sum
    }
    val out = FloatArray(bw * h * scale)
    for (i in 0 until h) for (s in 0 until scale) {
        val to = (i * scale + s) * bw
        for (t in 0 until taps) {
            val from = (i + first[s] + t).coerceIn(0, h - 1) * bw
            val k = weights[s][t]
            for (p in 0 until bw) out[to + p] += k * across[from + p]
        }
    }
    return out
}

// Four at a time, because each worker needs its own memory.
private val workers = Executors.newFixedThreadPool(4) { Thread(it).apply { isDaemon = true } }

private fun inParallel(count: Int, task: (Int) -> Unit) {
    try {
        workers.invokeAll((0 until count).map { Callable { task(it) } }).forEach { it.get() }
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}
