package com.chrisnewman.videophotorip

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the real app. steps.mp4 has 90 frames at 60 per second, each a slightly
 * lighter grey than the last; only frame 40 has any texture.
 */
@RunWith(AndroidJUnit4::class)
class AppTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var app: MainActivity

    private fun <T> ui(block: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = block() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun waitFor(what: String, seconds: Int = 30, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + seconds * 1000
        while (!ui(condition)) {
            assertTrue("timed out: $what, showing ${app.shownUs}", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(20)
        }
    }

    private fun tap(text: String) = ui {
        val found = ArrayList<android.view.View>()
        app.window.decorView.findViewsWithText(found, text, android.view.View.FIND_VIEWS_WITH_TEXT)
        found.first { it.isShown && it.isEnabled }.performClick()
    }

    private fun frame() = Math.round(app.shownUs * 60 / 1e6).toInt()

    private fun gray(b: Bitmap): Double {
        val small = Bitmap.createScaledBitmap(b, 32, 18, true)
        return (0 until 32 * 18).map { Color.green(small.getPixel(it % 32, it / 32)) }.average()
    }

    private fun screenshot(name: String) {
        SystemClock.sleep(500)
        val shot = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(context.getExternalFilesDir(null), "$name.jpg").outputStream().use {
            Bitmap.createScaledBitmap(shot, shot.width / 2, shot.height / 2, true)
                .compress(Bitmap.CompressFormat.JPEG, 80, it)
        }
    }

    @Test
    fun picksExactFramesAndSavesAPhoto() {
        val clip = File(context.cacheDir, "steps.mp4")
        instrumentation.context.assets.open("steps.mp4").use { i -> clip.outputStream().use { i.copyTo(it) } }
        app = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        ui { app.openVideo(Uri.fromFile(clip)) }
        waitFor("first frame") { app.shownUs >= 0 && frame() == 0 }

        for (i in 1..5) {
            tap("Frame ▶")
            waitFor("step to $i") { frame() == i }
        }
        for (i in 4 downTo 2) {
            tap("◀ Frame")
            waitFor("step back to $i") { frame() == i }
        }
        // The picture on screen really is the frame its time claims.
        val level2 = ui { gray(app.texture.getBitmap(64, 36)!!) }
        tap("Play")
        waitFor("play to the end") { frame() == 89 }
        val level89 = ui { gray(app.texture.getBitmap(64, 36)!!) }
        assertEquals(87 * 2 * 255 / 219.0, level89 - level2, 6.0)
        waitFor("stopped") { app.window.decorView.let { v ->
            val found = ArrayList<android.view.View>()
            v.findViewsWithText(found, "Play", android.view.View.FIND_VIEWS_WITH_TEXT)
            found.isNotEmpty()
        } }

        // Go back to near the only detailed frame, and let the app find it.
        while (ui { frame() } > 45) {
            val at = ui { frame() }
            tap("◀ Frame")
            waitFor("step back from $at") { frame() == at - 1 }
        }
        tap("Find sharpest")
        waitFor("sharpest", 60) { app.window.decorView.let { v ->
            val found = ArrayList<android.view.View>()
            v.findViewsWithText(found, "sharper frame", android.view.View.FIND_VIEWS_WITH_TEXT)
            found.isNotEmpty()
        } && frame() == 40 }
        screenshot("video")

        tap("Grab photo")
        waitFor("enhanced", 300) { app.result != null }
        val (original, photo) = ui { app.original!! to app.result!! }
        assertEquals(640, original.width)
        assertEquals(360, original.height)
        assertEquals(2560, photo.width)
        assertEquals(1440, photo.height)
        assertEquals(gray(original), gray(photo), 25.0)
        screenshot("photo")

        tap("Save")
        waitFor("saved") { app.savedUri != null }
        val saved = context.contentResolver.openInputStream(app.savedUri!!).use { BitmapFactory.decodeStream(it) }
        assertEquals(2560, saved!!.width)
        context.contentResolver.delete(app.savedUri!!, null, null)
        tap("◀ Video")
        waitFor("back") { app.original == null && frame() == 40 }
    }
}
