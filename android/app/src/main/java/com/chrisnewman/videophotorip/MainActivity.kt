package com.chrisnewman.videophotorip

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity(), FramePlayer.Events, TextureView.SurfaceTextureListener {
    private lateinit var player: FramePlayer
    private lateinit var videoPage: View
    private lateinit var photoPage: View
    private lateinit var videoFrame: FrameLayout
    internal lateinit var texture: TextureView
    private lateinit var prompt: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var timeLabel: TextView
    private lateinit var playButton: Button
    private lateinit var hint: TextView
    private lateinit var videoButtons: List<Button>
    internal lateinit var compare: CompareView
    private lateinit var progress: ProgressBar
    internal lateinit var status: TextView
    private lateinit var sizeBox: Spinner
    private lateinit var lookBox: Spinner
    internal lateinit var saveButton: Button
    private lateinit var shareButton: Button

    private var videoUri: Uri? = null
    private var videoName = "video"
    private var surface: Surface? = null
    private var videoWidth = 16
    private var videoHeight = 9
    private var startUs = 0L
    private var durationUs = 0L
    private var ready = false
    private var playing = false
    private var draggingBar = false

    /** Time of the frame that is on screen right now, read from the frame itself. */
    @Volatile
    internal var shownUs = -1L
    private val shownLock = Object()

    private val background = Executors.newSingleThreadExecutor()
    @Volatile
    private var job = 0
    private var upscaler: Upscaler? = null       // background thread only
    private var upscaled: Bitmap? = null         // background thread only
    private var upscaledKey: Pair<Bitmap, Int>? = null
    internal var original: Bitmap? = null
    internal var result: Bitmap? = null
    private var photoUs = 0L
    internal var savedUri: Uri? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        player = FramePlayer(applicationContext, this)
        videoPage = buildVideoPage()
        photoPage = buildPhotoPage()
        // The photo page covers the video page, which stays alive underneath.
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(videoPage)
            addView(photoPage)
        })
        photoPage.visibility = View.GONE
        setReady(false)
        if (state == null) openShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openShared(intent)
    }

    private fun openShared(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (uri?.scheme == "content") leavePhoto { openVideo(uri) }
    }

    override fun onPause() {
        super.onPause()
        if (playing) player.pause(shownUs)
    }

    override fun onDestroy() {
        job++
        player.quit()
        background.execute { upscaler?.close() }
        background.shutdown()
        super.onDestroy()
    }

    // --- layout -------------------------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(text: String, primary: Boolean = false, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(10), 0, dp(10), 0)
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        backgroundTintList = ColorStateList(states, intArrayOf(Color.rgb(0x1F, 0x22, 0x29),
            if (primary) Color.rgb(0x2F, 0x6F, 0xDE) else Color.rgb(0x2A, 0x2E, 0x37)))
        setTextColor(ColorStateList(states, intArrayOf(Color.rgb(0x8A, 0x90, 0x9C), Color.WHITE)))
        setOnClickListener { action() }
    }

    private fun label(text: String = "") = TextView(this).apply {
        this.text = text
        setTextColor(Color.rgb(0xB4, 0xB9, 0xC3))
        setPadding(dp(8), dp(2), dp(8), dp(2))
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun page(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.color.background)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        isClickable = true  // touches must not reach the page underneath
        for ((i, v) in views.withIndex()) {
            addView(v, LinearLayout.LayoutParams(MATCH_PARENT, if (i == 0) 0 else WRAP_CONTENT, if (i == 0) 1f else 0f))
        }
    }

    private fun welcome() =
        "Tap to choose a video\n\nVersion ${packageManager.getPackageInfo(packageName, 0).versionName}"

    private fun buildVideoPage(): View {
        texture = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        prompt = label(welcome()).apply {
            textSize = 20f
            gravity = Gravity.CENTER
        }
        videoFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(0x0C, 0x0D, 0x10))
            addView(texture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(prompt, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnClickListener { if (ready) togglePlay() else chooseVideo() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { fitTexture() } }
        }
        seekBar = SeekBar(this).apply {
            contentDescription = "Position in video"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) player.seek(startUs + value * 1000L)
                }
                override fun onStartTrackingTouch(bar: SeekBar) { draggingBar = true }
                override fun onStopTrackingTouch(bar: SeekBar) { draggingBar = false }
            })
        }
        timeLabel = label("00:00.000 / 00:00.000")
        hint = label().apply { gravity = Gravity.END }
        playButton = button("Play") { togglePlay() }
        videoButtons = listOf(
            button("◀ Frame") { player.step(-1, shownUs) },
            playButton,
            button("Frame ▶") { player.step(1, shownUs) },
            button("Find sharpest") {
                setReady(false)
                hint.text = "Looking…"
                player.sharpest(shownUs)
            },
            button("Grab photo", primary = true) { grabPhoto() },
        )
        val (back, play, forward, sharpest, grab) = videoButtons
        return page(videoFrame, seekBar, row(timeLabel, hint), row(back, play, forward),
            row(button("Open…") { chooseVideo() }, sharpest, grab))
    }

    private fun spinner(name: String, items: List<String>) = Spinner(this).apply {
        contentDescription = name
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (requested != null && requested != choice()) enhance()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun buildPhotoPage(): View {
        compare = CompareView(this)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        status = label()
        sizeBox = spinner("Size", listOf("2× size", "4× size"))
        lookBox = spinner("Look", listOf("No colour edit", "Natural", "Vivid")).apply { setSelection(1) }
        saveButton = button("Save", primary = true) { save() }
        shareButton = button("Share") { share() }
        return page(compare, progress, status, row(sizeBox, lookBox),
            row(button("◀ Video") { leavePhoto {} }, shareButton, saveButton))
    }

    private fun setReady(value: Boolean) {
        ready = value
        seekBar.isEnabled = value
        videoButtons.forEach { it.isEnabled = value }
    }

    /** Make the video as large as fits, keeping its shape. */
    private fun fitTexture() {
        val (w, h) = videoFrame.width to videoFrame.height
        if (w == 0 || h == 0) return
        val scale = min(w.toFloat() / videoWidth, h.toFloat() / videoHeight)
        val tw = max(1, (videoWidth * scale).toInt())
        val th = max(1, (videoHeight * scale).toInt())
        val params = texture.layoutParams
        if (params.width != tw || params.height != th) {
            params.width = tw
            params.height = th
            texture.layoutParams = params
        }
    }

    // --- video page ---------------------------------------------------------

    private fun chooseVideo() {
        val intent = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES)
                     else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
        @Suppress("DEPRECATION")
        startActivityForResult(intent.setType("video/*"), PICK_VIDEO)
    }

    @Deprecated("The replacement needs an extra library")
    override fun onActivityResult(request: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data
        if (request == PICK_VIDEO && resultCode == RESULT_OK && uri != null) openVideo(uri)
    }

    internal fun openVideo(uri: Uri) {
        videoUri = uri
        shownUs = -1
        videoName = displayName(uri)
        setReady(false)
        prompt.text = "Opening…"
        prompt.visibility = View.VISIBLE
        surface?.let { player.open(uri, it, null) }
    }

    private fun displayName(uri: Uri): String {
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        return (name ?: uri.lastPathSegment ?: "video").substringAfterLast('/').substringBeforeLast('.')
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(st).also { s ->
            videoUri?.let { player.open(it, s, if (shownUs >= 0) shownUs else null) }
        }
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        player.close()
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
        // Android calls this while drawing, just before it swaps the new picture
        // in. Once drawing is over, the time belongs to what is on screen.
        texture.post { if (videoUri != null && texture.surfaceTexture === st) onFrameShown(st) }
    }

    private fun onFrameShown(st: SurfaceTexture) {
        synchronized(shownLock) {
            shownUs = st.timestamp / 1000
            shownLock.notifyAll()
        }
        if (!draggingBar) seekBar.progress = ((shownUs - startUs) / 1000).toInt()
        timeLabel.text = getString(R.string.position, clock(shownUs - startUs), clock(durationUs))
    }

    override fun onOpened(width: Int, height: Int, startUs: Long, durationUs: Long) = runOnUiThread {
        videoWidth = width
        videoHeight = height
        this.startUs = startUs
        this.durationUs = durationUs
        seekBar.max = max(1, (durationUs / 1000).toInt())
        prompt.visibility = View.GONE
        hint.text = ""
        fitTexture()
        setReady(true)
    }

    override fun onPlaying(playing: Boolean) = runOnUiThread {
        this.playing = playing
        playButton.text = if (playing) "Pause" else "Play"
        if (playing) hint.text = ""
        keepScreenOn(playing)
    }

    override fun onFailed(message: String) = runOnUiThread {
        videoUri = null
        setReady(false)
        prompt.text = welcome()
        prompt.visibility = View.VISIBLE
        alert(message)
    }

    override fun onSharpest(moved: Boolean) = runOnUiThread {
        setReady(true)
        hint.text = if (moved) "Moved to a sharper frame" else "Already the sharpest"
    }

    override fun measure(timeUs: Long): Double {
        synchronized(shownLock) {
            val end = System.nanoTime() + 1_000_000_000
            while (shownUs != timeUs) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return 0.0
                shownLock.wait(left)
            }
        }
        var bitmap: Bitmap? = null
        val done = CountDownLatch(1)
        runOnUiThread {
            bitmap = capture(1280)
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        val b = bitmap ?: return 0.0
        val pixels = IntArray(b.width * b.height)
        b.getPixels(pixels, 0, b.width, 0, 0, b.width, b.height)
        return sharpness(pixels, b.width, b.height).also { b.recycle() }
    }

    /** The frame that is on screen, at the video's own resolution or smaller. */
    private fun capture(maxSide: Int = Int.MAX_VALUE): Bitmap? {
        val scale = min(1f, maxSide.toFloat() / max(videoWidth, videoHeight))
        return texture.getBitmap(max(1, (videoWidth * scale).toInt()), max(1, (videoHeight * scale).toInt()))
    }

    private fun togglePlay() = if (playing) player.pause(shownUs) else player.play()

    internal fun grabPhoto() {
        val frame = capture() ?: return
        // Copying brings in any waiting picture, so read the time afterwards.
        photoUs = texture.surfaceTexture!!.timestamp / 1000
        player.pause(photoUs)
        original = frame
        // The work is the same for both sizes, but 4x of Full HD needs a lot of memory.
        sizeBox.setSelection(if (max(frame.width, frame.height) <= 1280) 1 else 0)
        compare.setBefore(CompareView.levels(frame))
        photoPage.visibility = View.VISIBLE
        enhance()
    }

    // --- photo page ---------------------------------------------------------

    private var requested: Pair<Int, Int>? = null

    private fun choice() = sizeBox.selectedItemPosition to lookBox.selectedItemPosition

    private fun enhance() {
        val frame = original ?: return
        requested = choice()
        val scale = if (sizeBox.selectedItemPosition == 0) 2 else 4
        val strength = floatArrayOf(0f, 1f, 1.8f)[lookBox.selectedItemPosition]
        val mine = ++job
        result = null
        savedUri = null
        compare.setAfter(emptyList())
        saveButton.isEnabled = false
        saveButton.text = "Save"
        shareButton.isEnabled = false
        progress.progress = 0
        progress.visibility = View.VISIBLE
        status.text = "Enhancing…"
        keepScreenOn(true)
        background.execute {
            try {
                if (mine != job) return@execute
                val photo = makePhoto(frame, scale, strength, mine)
                val levels = CompareView.levels(photo)
                runOnUiThread { if (mine == job) showResult(photo, levels) }
            } catch (_: CancellationException) {
            } catch (_: OutOfMemoryError) {
                forgetUpscaled()
                runOnUiThread { if (mine == job) failed("This phone doesn't have enough memory for a photo this large. Try the 2× size.") }
            } catch (e: Exception) {
                runOnUiThread { if (mine == job) failed("The photo couldn't be enhanced.\n\n${e.message}") }
            }
        }
    }

    private fun forgetUpscaled() {
        upscaled = null
        upscaledKey = null
    }

    private fun makePhoto(frame: Bitmap, scale: Int, strength: Float, mine: Int): Bitmap {
        var big = upscaled
        if (big == null || upscaledKey != frame to scale) {
            forgetUpscaled()
            val engine = upscaler ?: Upscaler(assets.open(MODEL).use { it.readBytes() },
                Runtime.getRuntime().availableProcessors().coerceIn(1, 4)).also { upscaler = it }
            big = Bitmap.createBitmap(frame.width * scale, frame.height * scale, Bitmap.Config.ARGB_8888)
            engine.upscale(BitmapRaster(frame), BitmapRaster(big), scale, { done ->
                runOnUiThread {
                    if (mine == job) {
                        progress.progress = (done * 1000).toInt()
                        status.text = if (done < 1) "Enhancing… ${(done * 100).toInt()}%" else "Finishing…"
                    }
                }
            }, { mine != job })
            upscaled = big
            upscaledKey = frame to scale
        }
        if (strength == 0f) return big
        val photo = Bitmap.createBitmap(big.width, big.height, Bitmap.Config.ARGB_8888)
        finish(BitmapRaster(big), BitmapRaster(photo), strength, scale)
        return photo
    }

    private fun showResult(photo: Bitmap, levels: List<Bitmap>) {
        keepScreenOn(false)
        result = photo
        compare.setAfter(levels)
        progress.visibility = View.INVISIBLE
        status.text = "${original!!.width} × ${original!!.height}  →  ${photo.width} × ${photo.height}"
        saveButton.isEnabled = true
        shareButton.isEnabled = true
    }

    private fun failed(message: String) {
        keepScreenOn(false)
        progress.visibility = View.INVISIBLE
        status.text = "Not enhanced"
        alert(message)
    }

    /** Save into the gallery, in Pictures/Video Photo Rip. Runs [then] with the saved photo. */
    private fun save(then: (Uri) -> Unit = {}) {
        val photo = result ?: return
        savedUri?.let { return then(it) }
        val mine = job
        saveButton.isEnabled = false
        shareButton.isEnabled = false
        val name = "$videoName ${clock(photoUs - startUs).replace(':', '-')}.jpg"
        background.execute {
            val uri = try {
                store(photo, name)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (mine == job) {
                    shareButton.isEnabled = true
                    saveButton.isEnabled = uri == null
                    if (uri != null) {
                        savedUri = uri
                        saveButton.text = "Saved ✓"
                    }
                }
                if (uri == null) alert("The photo couldn't be saved. Check that the phone has free space.")
                else {
                    Toast.makeText(this, "Saved to your gallery", Toast.LENGTH_SHORT).show()
                    then(uri)
                }
            }
        }
    }

    private fun store(photo: Bitmap, name: String): Uri {
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Video Photo Rip")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(images, values) ?: throw java.io.IOException("no entry")
        try {
            val written = contentResolver.openOutputStream(uri)?.use { photo.compress(Bitmap.CompressFormat.JPEG, 96, it) }
            if (written != true) throw java.io.IOException("not written")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun share() = save { uri ->
        val send = Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, null))
    }

    /** Return to the video, asking first if the photo would be lost. */
    private fun leavePhoto(then: () -> Unit) {
        if (photoPage.visibility != View.VISIBLE || result == null || savedUri != null) {
            closePhoto()
            return then()
        }
        AlertDialog.Builder(this).setMessage("Leave without saving this photo?")
            .setPositiveButton("Discard") { _, _ ->
                closePhoto()
                then()
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun closePhoto() {
        job++
        requested = null
        original = null
        result = null
        compare.setBefore(emptyList())
        background.execute { forgetUpscaled() }
        photoPage.visibility = View.GONE
        keepScreenOn(false)
    }

    @Deprecated("Simplest way to support every Android version here")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (photoPage.visibility == View.VISIBLE) leavePhoto {} else super.onBackPressed()
    }

    private fun alert(message: String) {
        if (!isFinishing) AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show()
    }

    private fun keepScreenOn(on: Boolean) =
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    private class BitmapRaster(private val bitmap: Bitmap) : Raster {
        override val width get() = bitmap.width
        override val height get() = bitmap.height
        override fun read(into: IntArray, x: Int, y: Int, w: Int, h: Int) = bitmap.getPixels(into, 0, w, x, y, w, h)
        override fun write(from: IntArray, x: Int, y: Int, w: Int, h: Int) = bitmap.setPixels(from, 0, w, x, y, w, h)
    }

    companion object {
        private const val PICK_VIDEO = 1
        private const val MODEL = "realesr-general-x4v3.onnx"

        fun clock(us: Long): String {
            val ms = max(0, (us + 500) / 1000)
            val text = "%02d:%02d.%03d".format(ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
            return if (ms >= 3_600_000) "${ms / 3_600_000}:$text" else text
        }
    }
}
