package org.unifiedhub.truly_screen_record

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * A round bubble of the front camera floating over every app (the user
 * asked, 2026-10-08), so a screen recording has the user's face over what
 * they are showing. Dragged anywhere with a finger. Needs "Display over
 * other apps" (SYSTEM_ALERT_WINDOW); without it, nothing shows.
 */
class FaceBubble(private val context: Context) {
    private val windows = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: FrameLayout? = null
    private var texture: TextureView? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private val density = context.resources.displayMetrics.density

    /** The smallest (80 dp) and largest (95% of the screen's narrow side) it can be pinched to. */
    private val minPx = (80 * density).toInt()
    private val maxPx = (narrowSide() * 0.95f).toInt().coerceAtLeast(minPx)

    /**
     * The bubble's size on screen, in pixels: pinched, or stepped through by
     * a double tap (the user asked, 2026-10-08). Kept for the next recording.
     */
    private var sizePx = (sizeFraction?.let { (it * narrowSide()).toInt() } ?: (140 * density).toInt())
        .coerceIn(minPx, maxPx)

    /** The camera picture's size, for fitting it again after a resize. */
    private var previewSize: Size? = null
    private var params: WindowManager.LayoutParams? = null

    private var face: FrameLayout? = null

    private fun narrowSide(): Int = minOf(
        context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels,
    )

    companion object {
        /** Its size as a share of the screen's narrow side, from Dart's settings (null: the default). */
        var sizeFraction: Double? = null

        /** Told the new size share after a pinch or double tap, for Dart to keep. */
        var onSized: ((Double) -> Unit)? = null

        /** The bubble showing now, for settings changed during a recording. */
        var current: FaceBubble? = null
    }

    /** Settings changed while it shows: everything applied again. */
    fun refresh() {
        val wanted = sizeFraction?.let { (it * narrowSide()).toInt() }
        if (wanted != null && wanted.coerceIn(minPx, maxPx) != sizePx) resize(wanted, report = false)
    }

    /** The face and its picture fitted to the bubble's size. */
    private fun fitFace() {
        val face = face ?: return
        face.layoutParams = FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER)
        face.invalidateOutline()
        texture?.layoutParams = FrameLayout.LayoutParams(sizePx, sizePx)
        previewSize?.let { applyTransform(it, sizePx) }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (root != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) return

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.TOP or Gravity.START
        val metrics = context.resources.displayMetrics
        params.x = metrics.widthPixels - sizePx - (16 * metrics.density).toInt()
        params.y = metrics.heightPixels - sizePx - (160 * metrics.density).toInt()

        val view = TextureView(context)
        val oval = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setOval(0, 0, v.width, v.height)
            }
        }
        val faceFrame = FrameLayout(context).apply {
            addView(view, FrameLayout.LayoutParams(sizePx, sizePx))
            outlineProvider = oval
            clipToOutline = true
            elevation = 13f
        }
        val frame = FrameLayout(context).apply {
            addView(faceFrame, FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER))
        }
        face = faceFrame

        this.params = params

        // One finger drags it; two pinch it bigger or smaller; a double tap
        // steps small, medium, large (the user asked, 2026-10-08).
        val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                resize((sizePx * detector.scaleFactor).toInt())
                return true
            }
        })
        val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val steps = listOf((100 * density).toInt(), (160 * density).toInt(), (260 * density).toInt(), maxPx)
                resize(steps.firstOrNull { it > sizePx + (8 * density).toInt() } ?: steps.first())
                return true
            }
        })
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = true
        frame.setOnTouchListener { _, event ->
            pinch.onTouchEvent(event)
            taps.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = true
                }
                // A second finger: a pinch, not a drag, until all are lifted.
                MotionEvent.ACTION_POINTER_DOWN -> dragging = false
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (dragging && !pinch.isInProgress && (abs(dx) > 2 || abs(dy) > 2)) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        try {
                            windows.updateViewLayout(frame, params)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            true
        }

        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) = openCamera(surface)
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {
                previewSize?.let { applyTransform(it, w) }
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        texture = view
        root = frame
        try {
            windows.addView(frame, params)
            current = this
        } catch (e: Exception) {
            root = null
            texture = null
        }
    }

    /**
     * The bubble at [wanted] pixels across (held between [minPx] and
     * [maxPx]), staying centred where it was, the picture fitted again.
     */
    private fun resize(wanted: Int, report: Boolean = true) {
        val frame = root ?: return
        val params = params ?: return
        val size = wanted.coerceIn(minPx, maxPx)
        if (size == sizePx) return
        val grow = size - sizePx
        params.x -= grow / 2
        params.y -= grow / 2
        params.width = size
        params.height = size
        sizePx = size
        val share = size.toDouble() / narrowSide()
        sizeFraction = share
        try {
            windows.updateViewLayout(frame, params)
        } catch (_: Exception) {
        }
        fitFace()
        if (report) onSized?.invoke(share)
    }

    /** Where it is on the screen, for Share Screen's black check to leave out. */
    fun bounds(): android.graphics.Rect? = root?.screenRect()

    fun hide() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        try {
            camera?.close()
        } catch (_: Exception) {
        }
        camera = null
        thread?.quitSafely()
        thread = null
        handler = null
        root?.let {
            try {
                windows.removeView(it)
            } catch (_: Exception) {
            }
        }
        root = null
        texture = null
        face = null
        if (current === this) current = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(surface: SurfaceTexture) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_FRONT
        } ?: manager.cameraIdList.firstOrNull() ?: return
        val characteristics = manager.getCameraCharacteristics(id)
        val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java) ?: return
        // A small, roughly 4:3 or square preview is plenty for a bubble.
        val preview = sizes.filter { it.width <= 960 && it.height <= 960 }
            .maxByOrNull { it.width * it.height } ?: sizes.last()
        surface.setDefaultBufferSize(preview.width, preview.height)
        previewSize = preview
        applyTransform(preview, face?.layoutParams?.width ?: sizePx)

        val worker = HandlerThread("face-bubble").also { it.start() }
        thread = worker
        val h = Handler(worker.looper)
        handler = h
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camera = device
                    val target = Surface(surface)
                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(target)
                    }
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(
                        listOf(target),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    request.set(
                                        CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                                    )
                                    s.setRepeatingRequest(request.build(), null, h)
                                } catch (_: Exception) {
                                }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {}
                        },
                        h,
                    )
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    camera = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    camera = null
                }
            }, h)
        } catch (_: Exception) {
            // In use elsewhere, or not allowed: the bubble stays empty.
        }
    }

    /**
     * Fills the round bubble with the camera picture (centre-cropped) and
     * mirrors it as a selfie view is. Held upright the picture comes the
     * right way up already; on its side it is turned a quarter.
     */
    private fun applyTransform(preview: Size, sidePx: Int) {
        val view = texture ?: return
        @Suppress("DEPRECATION")
        val rotation = windows.defaultDisplay.rotation
        val landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        // Upright, the picture is as tall as the buffer is wide.
        val contentW = (if (landscape) preview.width else preview.height).toFloat()
        val contentH = (if (landscape) preview.height else preview.width).toFloat()
        val side = sidePx.toFloat()
        val cx = side / 2
        val cy = side / 2
        val stretchX = side / contentW
        val stretchY = side / contentH
        val fill = maxOf(stretchX, stretchY)
        val matrix = Matrix()
        matrix.setScale(fill / stretchX, fill / stretchY, cx, cy)
        if (landscape) {
            matrix.postRotate(if (rotation == Surface.ROTATION_90) -90f else 90f, cx, cy)
        }
        matrix.postScale(-1f, 1f, cx, cy)
        view.setTransform(matrix)
    }
}
