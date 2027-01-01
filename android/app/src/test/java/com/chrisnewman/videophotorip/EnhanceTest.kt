package com.chrisnewman.videophotorip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.sin

class Memory(override val width: Int, override val height: Int) : Raster {
    val pixels = IntArray(width * height)
    override fun read(into: IntArray, x: Int, y: Int, w: Int, h: Int) {
        for (r in 0 until h) pixels.copyInto(into, r * w, (y + r) * width + x, (y + r) * width + x + w)
    }
    override fun write(from: IntArray, x: Int, y: Int, w: Int, h: Int) {
        for (r in 0 until h) from.copyInto(pixels, (y + r) * width + x, r * w, r * w + w)
    }
    fun channel(p: Int, c: Int) = pixels[p] shr (16 - 8 * c) and 255
}

private fun model() = File("../../videophotorip/models/realesr-general-x4v3.onnx").readBytes()

private fun flat(w: Int, h: Int, v: Int) = Memory(w, h).apply { pixels.fill((255 shl 24) or v * 0x10101) }

class EnhanceTest {
    private val photo = Memory(300, 150).apply {
        for (y in 0 until 150) for (x in 0 until 300) {
            val b = (127 + 76 * sin(x / 9.0) * sin(y / 7.0)).toInt()
            pixels[y * 300 + x] = (255 shl 24) or (x * 255 / 300 shl 16) or (y * 255 / 150 shl 8) or b
        }
    }

    @Test
    fun upscalingKeepsThePicture() = Upscaler(model(), 4).use { upscaler ->
        for (scale in listOf(2, 4)) {
            val big = Memory(300 * scale, 150 * scale)
            upscaler.upscale(photo, big, scale)
            var error = 0.0
            for (y in 0 until 150) for (x in 0 until 300) for (c in 0 until 3) {
                var sum = 0
                for (dy in 0 until scale) for (dx in 0 until scale)
                    sum += big.channel((y * scale + dy) * big.width + x * scale + dx, c)
                error += abs(sum / (scale * scale) - photo.channel(y * 300 + x, c))
            }
            assertTrue("mean error at $scale", error / (300 * 150 * 3) < 3)
        }
    }

    @Test
    fun upscalingCanBeCancelled() {
        Upscaler(model(), 1).use {
            assertThrows(CancellationException::class.java) {
                it.upscale(photo, Memory(600, 300), 2, cancelled = { true })
            }
        }
    }

    @Test
    fun finishingLeavesPlainPicturesAlone() {
        for (value in listOf(0, 4, 120, 255)) {
            val out = Memory(200, 300)
            finish(flat(200, 300, value), out, 1.8f, 4)
            val mean = out.pixels.indices.sumOf { out.channel(it, 1) } / out.pixels.size.toDouble()
            assertEquals(value.toDouble(), mean, 12.0)
            assertTrue(out.pixels.all { it ushr 24 == 255 })
        }
        finish(flat(1, 1, 0), Memory(1, 1), 1f, 1)
    }

    @Test
    fun sharperPicturesScoreHigher() {
        val sharp = FloatArray(100 * 80) { if ((it % 100 / 8 + it / 100 / 8) % 2 == 0) 200f else 60f }
        val soft = gaussian(sharp, 100, 80, 3f)
        fun score(x: FloatArray) = sharpness(IntArray(x.size) { x[it].toInt() * 0x10101 }, 100, 80)
        assertTrue(score(sharp) > 2 * score(soft))
    }

    private val portrait = Memory(256, 256).apply {
        val rgb = File("../../tests/portrait.ppm").readBytes().takeLast(256 * 256 * 3).map { it.toInt() and 255 }
        for (i in pixels.indices) pixels[i] = (255 shl 24) or (rgb[3 * i] shl 16) or (rgb[3 * i + 1] shl 8) or rgb[3 * i + 2]
    }

    private fun faces(image: Raster) =
        FaceFinder(File("../../videophotorip/models/yunet.onnx").readBytes()).use { it.find(image) }

    @Test
    fun findsFaces() {
        val face = faces(portrait).single()
        assertEquals(112f, face.x + face.w / 2, 8f)
        assertEquals(60f, face.y + face.h / 2, 8f)
        assertTrue(faces(photo).isEmpty())
    }

    @Test
    fun changingTheFaceSettingMatchesStartingOver() = Upscaler(model(), 4).use { upscaler ->
        val found = faces(portrait)
        val natural = Memory(512, 512)
        val changed = Memory(512, 512)
        upscaler.upscale(portrait, natural, 2, FaceKeeper(found, 1f))
        upscaler.upscale(portrait, changed, 2, FaceKeeper(found, 0f))
        assertTrue(!natural.pixels.contentEquals(changed.pixels))
        upscaler.upscale(portrait, changed, 2, FaceKeeper(found, 1f), onlyFaces = true)
        assertTrue(natural.pixels.contentEquals(changed.pixels))
    }

    @Test
    fun clock() {
        assertEquals("00:00.000", MainActivity.clock(0))
        assertEquals("01:00.000", MainActivity.clock(59_999_600))
        assertEquals("1:02:05.500", MainActivity.clock(3_725_500_000))
    }
}
