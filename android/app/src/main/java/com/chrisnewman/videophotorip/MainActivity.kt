package com.chrisnewman.videophotorip

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity(), FramePlayer.Events, TextureView.SurfaceTextureListener {
    private lateinit var player: FramePlayer
    private lateinit var videoPage: LinearLayout
    private lateinit var photoPage: LinearLayout
    private lateinit var videoFrame: FrameLayout
    internal lateinit var texture: TextureView
    private lateinit var welcome: View
    private lateinit var welcomeText: TextView
    private lateinit var titleLabel: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var timeLabel: TextView
    private lateinit var lengthLabel: TextView
    private lateinit var playButton: ImageButton
    private lateinit var hint: TextView
    private lateinit var videoButtons: List<View>
    internal lateinit var compare: CompareView
    private lateinit var progress: ProgressBar
    internal lateinit var status: TextView
    private lateinit var faces: Choices
    private lateinit var look: Choices
    private lateinit var size: Choices
    internal lateinit var saveButton: LinearLayout
    private lateinit var shareButton: ImageButton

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
    private var foundFaces: List<Face> = emptyList()  // in the upscaled frame; background thread only
    private var faceStrength: Float? = null           // used for it, or null if only partly applied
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
        arrange(resources.configuration)
        showWelcome(true)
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

    /** A picture area with a panel of controls, below it or, in landscape, beside it. */
    private fun page(picture: View, panel: LinearLayout) = LinearLayout(this).apply {
        setBackgroundColor(Palette.canvas)
        isClickable = true  // touches must not reach the page underneath
        addView(picture)
        addView(ScrollView(context).apply {
            isFillViewport = true
            background = GradientDrawable().apply { setColor(Palette.surface) }
            isVerticalScrollBarEnabled = false
            addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        })
    }

    private fun arrange(config: Configuration) {
        val beside = config.orientation == Configuration.ORIENTATION_LANDSCAPE
        for (page in listOf(videoPage, photoPage)) {
            page.orientation = if (beside) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            page.getChildAt(0).layoutParams =
                if (beside) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
            val panel = page.getChildAt(1)
            panel.layoutParams =
                if (beside) LinearLayout.LayoutParams(dp(360), MATCH_PARENT) else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            val r = dp(28).toFloat()
            (panel.background as GradientDrawable).cornerRadii =
                if (beside) FloatArray(8) else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        arrange(config)
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(18))
    }

    private fun buildWelcome(): View {
        welcomeText = textLabel(15f).apply { gravity = Gravity.CENTER }
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(8), dp(32), dp(8))
            fun add(view: View, top: Int, w: Int = WRAP_CONTENT, h: Int = WRAP_CONTENT) =
                addView(view, LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top) })
            add(ImageView(context).apply {
                setImageResource(R.mipmap.ic_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, 0, dp(88), dp(88))
            add(textLabel(24f, Palette.text, bold = true).apply {
                text = getString(R.string.app_name)
                gravity = Gravity.CENTER
            }, 16)
            add(welcomeText, 8)
            add(pillButton("Choose a video", R.drawable.ic_video, primary = true) { chooseVideo() }, 24)
            add(textLabel(12f).apply { text = getString(R.string.version, version) }, 16)
        }
    }

    private fun buildVideoPage(): LinearLayout {
        texture = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        welcome = buildWelcome()
        titleLabel = textLabel(16f, Palette.text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        hint = textLabel(13f, Palette.text).apply {
            background = shape(Palette.raised, dp(16).toFloat())
            setPadding(dp(14), dp(7), dp(14), dp(7))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        videoFrame = FrameLayout(this).apply {
            addView(texture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(hint, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(14) })
            addView(welcome, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnClickListener { if (ready) togglePlay() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { fitTexture() } }
        }
        seekBar = SeekBar(this).apply {
            contentDescription = "Position in video"
            progressTintList = ColorStateList.valueOf(Palette.accent)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.muted)
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Palette.text)
                setSize(dp(20), dp(20))
            }
            splitTrack = false
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (fromUser) player.seek(startUs + value * 1000L)
                }
                override fun onStartTrackingTouch(bar: SeekBar) { draggingBar = true }
                override fun onStopTrackingTouch(bar: SeekBar) { draggingBar = false }
            })
        }
        timeLabel = textLabel(14f, Palette.text, bold = true).apply { fontFeatureSettings = "tnum" }
        lengthLabel = textLabel(13f).apply { fontFeatureSettings = "tnum" }

        val open = iconButton(R.drawable.ic_folder, "Open a video") { chooseVideo() }
        val back = iconButton(R.drawable.ic_frame_back, "Back one frame", 56, Palette.raised) { player.step(-1, shownUs) }
        playButton = iconButton(R.drawable.ic_play, "Play", 72, Palette.text, Palette.canvas) { togglePlay() }
        val forward = iconButton(R.drawable.ic_frame_forward, "Forward one frame", 56, Palette.raised) { player.step(1, shownUs) }
        val sharpest = pillButton("Sharpest", R.drawable.ic_sparkle, primary = false) {
            setReady(false)
            showHint("Looking for the sharpest moment nearby…")
            player.sharpest(shownUs)
        }
        val grab = pillButton("Grab photo", R.drawable.ic_camera, primary = true) { grabPhoto() }
        videoButtons = listOf(back, playButton, forward, sharpest, grab)

        fun gap(width: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(width), 1) }
        return page(videoFrame, panel().apply {
            stack(row(titleLabel to 1f, open to 0f))
            stack(seekBar)
            stack(row(timeLabel to 1f, lengthLabel to 0f).apply { setPadding(dp(12), 0, dp(12), 0) })
            stack(row(back to 0f, gap(24) to 0f, playButton to 0f, gap(24) to 0f, forward to 0f).apply {
                gravity = Gravity.CENTER
            }, 10)
            stack(row(sharpest to 1f, gap(12) to 0f, grab to 1.25f), 18)
        })
    }

    private fun showHint(text: String?) {
        hint.text = text
        hint.visibility = if (text == null) View.GONE else View.VISIBLE
    }

    private fun buildPhotoPage(): LinearLayout {
        compare = CompareView(this)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Palette.accent)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.muted)
        }
        status = textLabel(14f).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val reenhance = { if (original != null) enhance() }
        faces = Choices(this, "Faces", listOf("Natural", "Balanced", "Full AI"), 0, reenhance)
        look = Choices(this, "Look", listOf("Original", "Natural", "Vivid"), 1, reenhance)
        size = Choices(this, "Size", listOf("2× larger", "4× larger"), 0, reenhance)
        saveButton = pillButton("Save photo", R.drawable.ic_save, primary = true) { save() }
        val back = iconButton(R.drawable.ic_back, "Back to video") { leavePhoto {} }
        shareButton = iconButton(R.drawable.ic_share, "Share") { share() }
        val title = textLabel(18f, Palette.text, bold = true).apply {
            text = getString(R.string.your_photo)
            gravity = Gravity.CENTER
        }
        return page(compare, panel().apply {
            stack(row(back to 0f, title to 1f, shareButton to 0f))
            stack(status, 2)
            stack(progress, 4)
            stack(faces, 6)
            stack(look, 10)
            stack(size, 10)
            stack(saveButton, 18)
        })
    }

    private fun setReady(value: Boolean) {
        ready = value
        seekBar.enable(value)
        videoButtons.forEach { it.enable(value) }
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
        titleLabel.text = videoName
        showWelcome(false)
        showHint("Opening…")
        surface?.let { player.open(uri, it, null) }
    }

    private fun showWelcome(show: Boolean) {
        welcome.visibility = if (show) View.VISIBLE else View.GONE
        videoPage.getChildAt(1).visibility = if (show) View.GONE else View.VISIBLE
        texture.alpha = if (show) 0f else 1f
        welcomeText.text = getString(R.string.welcome)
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
        timeLabel.text = clock(shownUs - startUs)
    }

    override fun onOpened(width: Int, height: Int, startUs: Long, durationUs: Long) = runOnUiThread {
        videoWidth = width
        videoHeight = height
        this.startUs = startUs
        this.durationUs = durationUs
        seekBar.max = max(1, (durationUs / 1000).toInt())
        lengthLabel.text = clock(durationUs)
        showHint(null)
        fitTexture()
        setReady(true)
    }

    override fun onPlaying(playing: Boolean) = runOnUiThread {
        this.playing = playing
        val name = if (playing) "Pause" else "Play"
        playButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        playButton.contentDescription = name
        playButton.tooltipText = name
        if (playing) showHint(null)
        keepScreenOn(playing)
    }

    override fun onFailed(message: String) = runOnUiThread {
        videoUri = null
        setReady(false)
        showHint(null)
        showWelcome(true)
        alert(message)
    }

    override fun onSharpest(moved: Boolean) = runOnUiThread {
        setReady(true)
        showHint(if (moved) "Moved to a sharper frame" else "This is already the sharpest nearby")
        hint.postDelayed({ if (ready) showHint(null) }, 2500)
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
        size.select(if (max(frame.width, frame.height) <= 1280) 1 else 0)
        compare.setBefore(CompareView.levels(frame))
        photoPage.visibility = View.VISIBLE
        enhance()
    }

    // --- photo page ---------------------------------------------------------

    private fun enhance() {
        val frame = original ?: return
        val scale = if (size.selected == 0) 2 else 4
        val strength = floatArrayOf(0f, 1f, 1.8f)[look.selected]
        val keepFaces = floatArrayOf(1f, 0.5f, 0f)[faces.selected]
        val mine = ++job
        result = null
        savedUri = null
        compare.setAfter(emptyList())
        saveButton.enable(false)
        saveButton.setPillText("Save photo")
        shareButton.enable(false)
        progress.progress = 0
        progress.visibility = View.VISIBLE
        status.text = "Enhancing…"
        keepScreenOn(true)
        background.execute {
            try {
                if (mine != job) return@execute
                val photo = makePhoto(frame, scale, strength, keepFaces, mine)
                val levels = CompareView.levels(photo)
                val count = foundFaces.size
                runOnUiThread { if (mine == job) showResult(photo, levels, count) }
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

    private fun makePhoto(frame: Bitmap, scale: Int, strength: Float, keepFaces: Float, mine: Int): Bitmap {
        val ready = upscaled.takeIf { upscaledKey == frame to scale }
        if (ready == null) {
            forgetUpscaled()
            foundFaces = FaceFinder(model("yunet.onnx")).use { it.find(BitmapRaster(frame)) }
        }
        val big = ready ?: Bitmap.createBitmap(frame.width * scale, frame.height * scale, Bitmap.Config.ARGB_8888)
        if (ready == null || faceStrength != keepFaces) {
            val engine = upscaler ?: Upscaler(model("realesr-general-x4v3.onnx"),
                Runtime.getRuntime().availableProcessors().coerceIn(1, 4)).also { upscaler = it }
            faceStrength = null
            // A new face setting only changes the parts that have faces.
            engine.upscale(BitmapRaster(frame), BitmapRaster(big), scale, FaceKeeper(foundFaces, keepFaces), ready != null, { done ->
                runOnUiThread {
                    if (mine == job) {
                        progress.progress = (done * 1000).toInt()
                        status.text = if (done < 1) "Enhancing… ${(done * 100).toInt()}%" else "Finishing…"
                    }
                }
            }, { mine != job })
            upscaled = big
            upscaledKey = frame to scale
            faceStrength = keepFaces
        }
        // The upscaled picture may be updated later, so never hand it out.
        if (strength == 0f) return big.copy(Bitmap.Config.ARGB_8888, false)
        val photo = Bitmap.createBitmap(big.width, big.height, Bitmap.Config.ARGB_8888)
        finish(BitmapRaster(big), BitmapRaster(photo), strength, scale, FaceKeeper(foundFaces, keepFaces))
        return photo
    }

    private fun model(name: String) = assets.open(name).use { it.readBytes() }

    private fun showResult(photo: Bitmap, levels: List<Bitmap>, faceCount: Int) {
        keepScreenOn(false)
        result = photo
        compare.setAfter(levels)
        progress.visibility = View.INVISIBLE
        status.text = "${photo.width} × ${photo.height}" + when (faceCount) {
            0 -> ""
            1 -> "  ·  1 face found"
            else -> "  ·  $faceCount faces found"
        }
        saveButton.enable(true)
        shareButton.enable(true)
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
        saveButton.enable(false)
        shareButton.enable(false)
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
                    shareButton.enable(true)
                    saveButton.enable(uri == null)
                    if (uri != null) {
                        savedUri = uri
                        saveButton.setPillText("Saved to your gallery")
                    }
                }
                if (uri == null) alert("The photo couldn't be saved. Check that the phone has free space.")
                else then(uri)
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

        fun clock(us: Long): String {
            val ms = max(0, (us + 500) / 1000)
            val text = "%02d:%02d.%03d".format(ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
            return if (ms >= 3_600_000) "${ms / 3_600_000}:$text" else text
        }
    }
}
