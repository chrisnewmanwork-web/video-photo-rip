package com.chrisnewman.videophotorip

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.view.Surface
import java.io.IOException
import java.util.LinkedList
import kotlin.math.max

/**
 * Plays a video onto a surface and stops on exact frames, decoding in a
 * background thread. Times are in microseconds, as stored in the file.
 *
 * Each frame carries its time to the surface, so the screen side always knows
 * precisely which frame it is showing.
 */
class FramePlayer(private val context: Context, private val events: Events) {
    /** Called on the player's thread. */
    interface Events {
        fun onOpened(width: Int, height: Int, startUs: Long, durationUs: Long)
        fun onPlaying(playing: Boolean)
        fun onFailed(message: String)
        /** Wait until the frame is on screen and rate how crisp it is. */
        fun measure(timeUs: Long): Double
        fun onSharpest(moved: Boolean)
    }

    private val lock = Object()
    private val commands = LinkedList<Pair<String, () -> Unit>>()
    private var decoder: Decoder? = null
    private var playing = false
    private var clock = 0L  // System.nanoTime() / 1000 at video time 0

    private val thread = Thread(::loop, "frame-player").apply { start() }

    fun open(uri: Uri, surface: Surface, atUs: Long?) = send("open") {
        setPlaying(false)
        decoder?.close()
        decoder = null
        val opened = Decoder(context, uri, surface)
        decoder = opened
        events.onOpened(opened.width, opened.height, opened.startUs, opened.durationUs)
        if (atUs != null) opened.seek(atUs)
        opened.show()
    }

    /** Let go of the surface. Returns once it is safe to destroy it. */
    fun close() {
        val done = java.util.concurrent.CountDownLatch(1)
        synchronized(lock) { commands.clear() }
        send("close") {
            setPlaying(false)
            decoder?.close()
            decoder = null
            done.countDown()
        }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
    }

    fun quit() {
        close()
        send("quit") { throw InterruptedException() }
    }

    fun play() = withDecoder("play") {
        if (!it.next()) it.seek(it.startUs)
        it.show()
        clock = now() - it.timeUs
        setPlaying(true)
    }

    /** Stop on the frame the user was looking at. */
    fun pause(shownUs: Long) = withDecoder("pause") { stopAt(it, shownUs) }

    fun seek(timeUs: Long) = withDecoder("seek") {
        it.seek(timeUs)
        it.show()
        clock = now() - it.timeUs
    }

    fun step(direction: Int, shownUs: Long) = withDecoder("step") {
        if (playing) stopAt(it, shownUs)
        if (direction > 0) it.next() else it.seek(it.timeUs - 1)
        it.show()
    }

    /** Move to the crispest frame within 0.4 seconds, if one is clearly better. */
    fun sharpest(shownUs: Long) = withDecoder("sharpest") {
        stopAt(it, shownUs)
        val origin = it.timeUs
        var best = events.measure(origin) * 1.05
        var bestTime = origin
        it.seek(origin - 400_000)
        while (it.timeUs <= origin + 400_000) {
            it.show()
            val score = events.measure(it.timeUs)
            if (it.timeUs != origin && score > best) {
                best = score
                bestTime = it.timeUs
            }
            if (!it.next()) break
        }
        it.seek(bestTime)
        it.show()
        events.onSharpest(bestTime != origin)
    }

    private fun stopAt(decoder: Decoder, shownUs: Long) {
        setPlaying(false)
        if (decoder.timeUs != shownUs) decoder.seek(shownUs)
        decoder.show()
    }

    private fun withDecoder(name: String, action: (Decoder) -> Unit) = send(name) { decoder?.let(action) }

    private fun send(name: String, action: () -> Unit) = synchronized(lock) {
        // While dragging the slider only the newest position matters.
        if (name == "seek" && commands.peekLast()?.first == "seek") commands.removeLast()
        commands.add(name to action)
        lock.notifyAll()
    }

    private fun now() = System.nanoTime() / 1000

    private fun setPlaying(value: Boolean) {
        if (playing != value) {
            playing = value
            events.onPlaying(value)
        }
    }

    private fun loop() {
        while (true) {
            val command = synchronized(lock) {
                while (commands.isEmpty() && !playing) lock.wait()
                commands.poll()
            }
            try {
                if (command != null) command.second() else decoder?.let(::advance)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                setPlaying(false)
                decoder?.close()
                decoder = null
                events.onFailed(if (e is IOException) e.message ?: "This video couldn't be read."
                                else "This phone couldn't play the video.")
            }
        }
    }

    private fun advance(decoder: Decoder) {
        if (!decoder.next()) {
            setPlaying(false)
            decoder.show()
            return
        }
        var wait = clock + decoder.timeUs - now()
        if (wait < -500_000) {  // can't keep up: slow down, don't jump
            clock -= wait
            wait = 0
        }
        if (wait > 0) synchronized(lock) {
            if (commands.isEmpty()) lock.wait(wait / 1000, (wait % 1000 * 1000).toInt())
        }
        if (wait > -30_000) decoder.show()
    }
}

/** Steps through a file one exact frame at a time. */
private class Decoder(context: Context, uri: Uri, surface: Surface) {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var inputDone = false
    private var outputDone = false
    private var held = -1          // decoded picture for timeUs, not yet shown
    private var upcoming: Pair<Int, Long>? = null

    var width = 0
        private set
    var height = 0
        private set
    val startUs: Long
    val durationUs: Long
    var timeUs = 0L
        private set

    init {
        try {
            extractor.setDataSource(context, uri, null)
        } catch (e: Exception) {
            extractor.release()
            throw IOException("This file couldn't be opened as a video.", e)
        }
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        if (track == null) {
            extractor.release()
            throw IOException("This file has no video in it.")
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0
        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        if (Build.VERSION.SDK_INT >= 31) {  // HDR video: ask for ordinary colours
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        var created: MediaCodec? = null
        try {
            created = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            created.configure(format, surface, null, 0)
            created.start()
            codec = created
            if (!next()) throw IOException("No pictures could be read from this video.")
        } catch (e: IOException) {
            created?.release()
            extractor.release()
            throw e
        } catch (e: Exception) {
            created?.release()
            extractor.release()
            throw IOException("This phone can't play this kind of video.", e)
        }
        startUs = timeUs
        measureSize(codec.outputFormat, format, rotation)
    }

    private fun measureSize(out: MediaFormat, source: MediaFormat, rotation: Int) {
        var w = out.getInteger(MediaFormat.KEY_WIDTH)
        var h = out.getInteger(MediaFormat.KEY_HEIGHT)
        if (out.containsKey("crop-right") && out.containsKey("crop-left")) {
            w = out.getInteger("crop-right") - out.getInteger("crop-left") + 1
            h = out.getInteger("crop-bottom") - out.getInteger("crop-top") + 1
        }
        if (source.containsKey("sar-width") && source.containsKey("sar-height")) {
            val sar = source.getInteger("sar-width").toFloat() / max(1, source.getInteger("sar-height"))
            if (sar > 0) w = Math.round(w * sar)
        }
        width = if (rotation % 180 == 0) w else h
        height = if (rotation % 180 == 0) h else w
    }

    /** Advance one frame. Returns false at the end, keeping the last frame. */
    fun next(): Boolean {
        val item = upcoming ?: decode() ?: return false
        upcoming = null
        drop()
        held = item.first
        timeUs = item.second
        return true
    }

    /** Move to the frame on screen at [target], or the nearest one there is. */
    fun seek(target: Long) {
        var back = 0L
        while (true) {
            val at = max(0L, target - back)
            drop()
            upcoming = null
            codec.flush()
            inputDone = false
            outputDone = false
            extractor.seekTo(at, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val first = decode()
            if (first == null) {
                if (at == 0L) return
            } else {
                held = first.first
                timeUs = first.second
                // Some files land after the requested point, so back off and retry.
                if (timeUs <= target || at == 0L) break
            }
            back = back * 2 + 1_000_000
        }
        while (true) {
            val following = decode() ?: return
            upcoming = following
            if (following.second > target) return
            next()
        }
    }

    /** Send the current frame to the screen, unless it is there already. */
    fun show() {
        if (held >= 0) codec.releaseOutputBuffer(held, true)
        held = -1
    }

    private fun drop() {
        if (held >= 0) codec.releaseOutputBuffer(held, false)
        held = -1
    }

    /** The next decoded picture as (buffer, time), or null at the end. */
    private fun decode(): Pair<Int, Long>? {
        var idle = 0
        while (!outputDone) {
            if (!inputDone) {
                val input = codec.dequeueInputBuffer(0)
                if (input >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    idle = 0
                }
            }
            val output = codec.dequeueOutputBuffer(info, 5_000)
            if (output >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                if (info.size > 0 || !outputDone) return output to info.presentationTimeUs
                codec.releaseOutputBuffer(output, false)
            } else if (output == MediaCodec.INFO_TRY_AGAIN_LATER && ++idle > 1000) {
                throw IOException("This video stopped responding.")
            }
        }
        return null
    }

    fun close() {
        try {
            codec.stop()
        } catch (_: IllegalStateException) {
        }
        codec.release()
        extractor.release()
    }
}
