package org.unifiedhub.truly_screen_record

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * "Share Screen" in the Camera place (the user asked, 2026-10-08), on the
 * `trustedmutuals/screen_record` channel (lib/src/screen_recorder.dart;
 * out of truly_camera into truly_screen_record, the user asked, 2026-10-26):
 *
 *   canOverlay()            -> whether "Display over other apps" is on,
 *                              which the face bubble needs
 *   openOverlaySettings()   -> Android's page for turning it on
 *   start({bubble, audio})  -> asks Android's screen-capture consent, then
 *                              records (ScreenRecordService); answers null,
 *                              or why it could not
 *   stop()                  -> ends it; the file comes back as finished
 *   isRecording()
 *   bubbleSettings({size})  -> the face bubble's size
 *   bubbleSized({size})     -> Dart: changed on the bubble
 *
 *   finished({path})        -> Dart: the recording ended (Stop here, or the
 *                              notification's), with the MP4's path, or no
 *                              path when nothing was kept
 */
class ScreenRecordChannel(private val activity: Activity) {
    companion object {
        const val REQUEST_CODE = 7412
        const val PERMISSION_CODE = 7413
        private const val CHANNEL = "trustedmutuals/screen_record"
    }

    private var channel: MethodChannel? = null
    private var pendingStart: MethodChannel.Result? = null
    private var withBubble = true
    private var withAudio = true

    /** The whole screen asked for, with no app chooser (see askForScreen). */
    private var wholeScreen = false
    private val main = Handler(Looper.getMainLooper())

    fun register(messenger: BinaryMessenger) {
        val c = MethodChannel(messenger, CHANNEL)
        channel = c
        ScreenRecordService.onFinished = { path ->
            main.post { channel?.invokeMethod("finished", mapOf("path" to path)) }
        }
        FaceBubble.onSized = { share ->
            main.post { channel?.invokeMethod("bubbleSized", mapOf("size" to share)) }
        }
        c.setMethodCallHandler { call, result ->
            when (call.method) {
                "canOverlay" -> result.success(canOverlay())
                "openOverlaySettings" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            activity.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${activity.packageName}"),
                                ),
                            )
                            result.success(true)
                        } catch (e: Exception) {
                            result.success(false)
                        }
                    } else {
                        result.success(true)
                    }
                }
                "isRecording" -> result.success(ScreenRecordService.recording)
                // The session folder recording now, for Dart's recovery to
                // leave alone (null when not recording).
                "recordingDir" -> result.success(
                    if (ScreenRecordService.recording) ScreenRecordService.currentDir else null,
                )
                // Finished recordings still in the cache (the user lost a
                // 5 minute one, 2026-11-27: its "finished" never reached
                // Dart), for Dart to file what the roll lacks. Never the one
                // being recorded.
                "leftovers" -> {
                    val now = ScreenRecordService.currentFile
                    result.success(
                        (activity.cacheDir.listFiles() ?: emptyArray())
                            .filter {
                                it.isFile && it.name.startsWith("screen_") &&
                                    it.name.endsWith(".mp4") && it.length() > 0 &&
                                    it.absolutePath != now
                            }
                            .map { mapOf("path" to it.absolutePath, "bytes" to it.length(), "at" to it.lastModified()) },
                    )
                }
                "bubbleSettings" -> {
                    FaceBubble.sizeFraction = call.argument<Double>("size")
                    FaceBubble.current?.refresh()
                    result.success(null)
                }
                "start" -> {
                    if (ScreenRecordService.recording) {
                        result.success("Already recording.")
                        return@setMethodCallHandler
                    }
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                        result.success("This phone cannot record its screen.")
                        return@setMethodCallHandler
                    }
                    withBubble = (call.argument<Boolean>("bubble") ?: true) && canOverlay()
                    withAudio = call.argument<Boolean>("audio") ?: true
                    wholeScreen = call.argument<Boolean>("wholeScreen") ?: false
                    pendingStart?.success("Started again.")
                    pendingStart = result
                    // The camera (bubble), microphone and notification (its Stop)
                    // first, when not allowed yet; then the screen.
                    val missing = buildList {
                        if (withBubble) add(Manifest.permission.CAMERA)
                        if (withAudio) add(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                    }.filter {
                        ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
                    }
                    if (missing.isEmpty()) {
                        askForScreen()
                    } else {
                        ActivityCompat.requestPermissions(activity, missing.toTypedArray(), PERMISSION_CODE)
                    }
                }
                "stop" -> {
                    if (ScreenRecordService.recording) {
                        activity.startService(
                            Intent(activity, ScreenRecordService::class.java)
                                .setAction(ScreenRecordService.ACTION_STOP),
                        )
                    }
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        }
    }

    /** Android's screen-capture consent; its answer comes to [onActivityResult]. */
    private fun askForScreen() {
        val manager = activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
            as MediaProjectionManager
        try {
            // [wholeScreen] (Android 14 and later): the whole screen, with no
            // "A single app" choice. An app that records ITSELF needs it
            // (Truly Suite Breathwork, 2026-12-02): picking the asking app
            // in Android's app chooser relaunches its singleTask activity,
            // which finishes the chooser before its answer arrives, so the
            // app was told "not allowed" every time.
            val intent = if (wholeScreen && Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(
                    android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay(),
                )
            } else {
                manager.createScreenCaptureIntent()
            }
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, REQUEST_CODE)
        } catch (e: Exception) {
            val waiting = pendingStart
            pendingStart = null
            waiting?.success("Could not ask to record the screen: ${e.message}")
        }
    }

    /**
     * The answer to the camera and microphone question: what was refused is
     * left out (no bubble, or no sound), and the screen is asked for next.
     * True when it was ours.
     */
    fun onPermissionsResult(requestCode: Int): Boolean {
        if (requestCode != PERMISSION_CODE) return false
        if (pendingStart == null) return true
        fun granted(p: String) =
            ContextCompat.checkSelfPermission(activity, p) == PackageManager.PERMISSION_GRANTED
        if (withBubble && !granted(Manifest.permission.CAMERA)) withBubble = false
        if (withAudio && !granted(Manifest.permission.RECORD_AUDIO)) withAudio = false
        askForScreen()
        return true
    }

    private fun canOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(activity)

    /** Android's answer to the screen-capture consent; true when it was ours. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_CODE) return false
        val waiting = pendingStart
        pendingStart = null
        if (resultCode != Activity.RESULT_OK || data == null) {
            waiting?.success("Screen recording was not allowed.")
            return true
        }
        ScreenRecordService.onStarted = { problem ->
            main.post { waiting?.success(problem) }
            ScreenRecordService.onStarted = null
        }
        val intent = Intent(activity, ScreenRecordService::class.java)
            .putExtra(ScreenRecordService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(ScreenRecordService.EXTRA_DATA, data)
            .putExtra(ScreenRecordService.EXTRA_BUBBLE, withBubble)
            .putExtra(ScreenRecordService.EXTRA_AUDIO, withAudio)
        try {
            ContextCompat.startForegroundService(activity, intent)
        } catch (e: Exception) {
            ScreenRecordService.onStarted = null
            waiting?.success("Could not start recording: ${e.message}")
        }
        return true
    }
}
