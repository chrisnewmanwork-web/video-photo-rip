package com.chrisnewman.videophotorip

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// The same method as find_faces and FaceKeeper in videophotorip/enhance.py.

class Face(val x: Float, val y: Float, val w: Float, val h: Float)

/** The YuNet face detector. */
class FaceFinder(model: ByteArray) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = env.createSession(model)

    override fun close() = session.close()

    fun find(image: Raster): List<Face> {
        val found = ArrayList<Pair<Float, Face>>()
        // Small faces need the detail; very large ones are only recognised when reduced.
        search(shrink(image, 1920), image, found)
        if (found.isEmpty() || max(image.width, image.height) > 640) search(shrink(image, 640), image, found)
        val faces = ArrayList<Face>()
        for ((_, face) in found.sortedByDescending { it.first }) {
            if (faces.all { overlap(face, it) < 0.3f }) faces += face
        }
        return faces
    }

    private fun search(small: Small, image: Raster, found: MutableList<Pair<Float, Face>>) {
        val w = (small.w + 31) / 32 * 32
        val h = (small.h + 31) / 32 * 32
        val sx = image.width.toFloat() / small.w
        val sy = image.height.toFloat() / small.h
        val input = ByteBuffer.allocateDirect(3 * w * h * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (c in 0 until 3) for (y in 0 until small.h) for (x in 0 until small.w) {
            input.put((c * h + y) * w + x, small.rgb[2 - c][y * small.w + x] * 255)  // blue first
        }
        OnnxTensor.createTensor(env, input, longArrayOf(1, 3, h.toLong(), w.toLong())).use { tensor ->
            session.run(mapOf("input" to tensor)).use { out ->
                for (stride in intArrayOf(8, 16, 32)) {
                    fun values(name: String) = (out.get("${name}_$stride").get() as OnnxTensor).floatBuffer
                    val cls = values("cls")
                    val obj = values("obj")
                    val box = values("bbox")
                    for (i in 0 until cls.remaining()) {
                        val score = sqrt(cls[i].coerceIn(0f, 1f) * obj[i].coerceIn(0f, 1f))
                        if (score <= 0.6f) continue
                        val cx = (i % (w / stride) + box[4 * i]) * stride
                        val cy = (i / (w / stride) + box[4 * i + 1]) * stride
                        val fw = exp(box[4 * i + 2]) * stride
                        val fh = exp(box[4 * i + 3]) * stride
                        found += score to Face((cx - fw / 2) * sx, (cy - fh / 2) * sy, fw * sx, fh * sy)
                    }
                }
            }
        }
    }

    private fun overlap(a: Face, b: Face): Float {
        val w = min(a.x + a.w, b.x + b.w) - max(a.x, b.x)
        val h = min(a.y + a.h, b.y + b.h) - max(a.y, b.y)
        val both = max(w, 0f) * max(h, 0f)
        return both / (a.w * a.h + b.w * b.h - both)
    }
}

/**
 * Where the faces are, and how much of the real footage to keep there.
 *
 * The upscaler draws what it expects to see. On a small or blurred face that
 * means a waxy mask which may not look like the person, so the real pixels are
 * kept instead. [strength] 1 keeps them entirely, 0 leaves faces to the AI.
 */
class FaceKeeper(private val faces: List<Face>, val strength: Float) {
    /** The same for a picture enlarged by [scale]. */
    fun scaled(scale: Int) =
        FaceKeeper(faces.map { Face(it.x * scale, it.y * scale, it.w * scale, it.h * scale) }, strength)

    /** Share of real footage for an area of the frame, or null if no face is near. */
    fun mask(x: Int, y: Int, w: Int, h: Int): FloatArray? {
        var out: FloatArray? = null
        for (f in faces) {
            // Full strength over the face, fading out around the head.
            val rx = f.w * 0.75f
            val ry = f.h * 0.75f
            val cx = f.x + f.w / 2
            val cy = f.y + f.h / 2
            if (cx + 1.3f * rx < x || cx - 1.3f * rx > x + w || cy + 1.3f * ry < y || cy - 1.3f * ry > y + h) continue
            val mask = out ?: FloatArray(w * h).also { out = it }
            for (j in 0 until h) for (i in 0 until w) {
                val dx = (x + i + 0.5f - cx) / rx
                val dy = (y + j + 0.5f - cy) / ry
                val t = ((1.3f - sqrt(dx * dx + dy * dy)) / 0.5f).coerceIn(0f, 1f)
                mask[j * w + i] = max(mask[j * w + i], t * t * (3 - 2 * t))
            }
        }
        return out
    }
}
