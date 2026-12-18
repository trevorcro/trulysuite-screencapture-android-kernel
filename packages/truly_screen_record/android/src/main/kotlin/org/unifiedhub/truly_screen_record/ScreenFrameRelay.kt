package org.unifiedhub.truly_screen_record

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Between the screen capture and the recorder in Share Screen: each frame
 * of the screen comes here ([surface], for the virtual display), is drawn
 * on to the recorder's [target] as it is, and a few times a second is
 * looked at for whether it is black. An app that does not allow its screen
 * to be shared (FLAG_SECURE: banking apps, Netflix...) is captured as
 * plain black, so a screen black for a second, apart from [excluded] (the
 * face bubble, the NOT SHARING! banner), is told to [onBlocked] (true),
 * and the first frame with anything on it again (false). The user asked,
 * 2026-10-09.
 */
class ScreenFrameRelay(
    private val width: Int,
    private val height: Int,
    private val target: Surface,
    private val excluded: () -> List<Rect>,
    private val onBlocked: (Boolean) -> Unit,
) {
    private val thread = HandlerThread("screen-frames").also { it.start() }
    private val handler = Handler(thread.looper)
    private val reader: ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)

    /** Where the screen is captured to. */
    val surface: Surface get() = reader.surface

    private var bitmap: Bitmap? = null

    /** A frame's pixels, when its buffer is short of whole padded rows. */
    private var scratch: ByteBuffer? = null
    private val whole = Rect(0, 0, width, height)
    private var hardware = true
    private var lastCheck = 0L

    /** When the screen went black, or 0 while it has something on it. */
    private var blackSince = 0L
    private var blocked = false

    @Volatile
    private var closed = false

    init {
        reader.setOnImageAvailableListener({ relay(it) }, handler)
    }

    private fun relay(r: ImageReader) {
        if (closed) return
        val image = try {
            r.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val rowStride = plane.rowStride
            var buffer = plane.buffer
            val now = SystemClock.uptimeMillis()
            if (now - lastCheck >= 250) {
                lastCheck = now
                look(buffer, rowStride, plane.pixelStride, now)
            }
            // The last row is often not padded out to the stride.
            val needed = rowStride * height
            if (buffer.remaining() < needed) {
                val s = scratch?.takeIf { it.capacity() >= needed }
                    ?: ByteBuffer.allocateDirect(needed).also { scratch = it }
                s.clear()
                s.put(buffer)
                s.rewind()
                buffer = s
            }
            val rowPixels = rowStride / plane.pixelStride
            val bmp = bitmap?.takeIf { it.width == rowPixels }
                ?: Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
                    .also { bitmap = it }
            bmp.copyPixelsFromBuffer(buffer)
            draw(bmp)
        } catch (_: Exception) {
            // One frame lost; the next comes the same way.
        } finally {
            image.close()
        }
    }

    private fun draw(bmp: Bitmap) {
        val canvas: Canvas = try {
            if (hardware) target.lockHardwareCanvas() else target.lockCanvas(null)
        } catch (e: Exception) {
            // Some encoders take no hardware canvas: drawn in software then.
            if (!hardware) return
            hardware = false
            return
        }
        try {
            canvas.drawBitmap(bmp, whole, whole, null)
        } finally {
            target.unlockCanvasAndPost(canvas)
        }
    }

    /**
     * Whether the frame is black: a grid of points between the status bar
     * and the navigation bar, leaving out [excluded], with hardly any lit.
     */
    private fun look(buffer: ByteBuffer, rowStride: Int, pixelStride: Int, now: Long) {
        val skip = excluded()
        val top = height * 8 / 100
        val bottom = height * 92 / 100
        val cols = 24
        val rows = 40
        var seen = 0
        var lit = 0
        val limit = buffer.limit()
        for (j in 0 until rows) {
            val y = top + (bottom - top) * (2 * j + 1) / (2 * rows)
            for (i in 0 until cols) {
                val x = width * (2 * i + 1) / (2 * cols)
                if (skip.any { it.contains(x, y) }) continue
                val at = y * rowStride + x * pixelStride
                if (at + 2 >= limit) continue
                seen++
                val red = buffer.get(at).toInt() and 0xff
                val green = buffer.get(at + 1).toInt() and 0xff
                val blue = buffer.get(at + 2).toInt() and 0xff
                if (red > 12 || green > 12 || blue > 12) lit++
            }
        }
        if (seen < 100) return
        if (lit * 100 <= seen) {
            if (blackSince == 0L) {
                blackSince = now
                // A blocked app's screen sends few frames, maybe none
                // more: confirmed after a second whether or not any come.
                handler.postDelayed({ confirm() }, 1000)
            }
            confirm()
        } else {
            blackSince = 0L
            if (blocked) {
                blocked = false
                onBlocked(false)
            }
        }
    }

    private fun confirm() {
        if (closed || blocked || blackSince == 0L) return
        if (SystemClock.uptimeMillis() - blackSince < 1000) return
        blocked = true
        onBlocked(true)
    }

    fun release() {
        closed = true
        handler.removeCallbacksAndMessages(null)
        handler.post {
            try {
                reader.close()
            } catch (_: Exception) {
            }
            bitmap?.recycle()
            bitmap = null
            thread.quitSafely()
        }
    }
}
