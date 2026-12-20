package org.unifiedhub.truly_screen_record

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Share Screen" in the Camera place (the user asked, 2026-10-08): records
 * the phone's screen, and the microphone, into an MP4, while a round
 * bubble of the front camera floats over everything ([FaceBubble]), so the
 * recording has the user's face over what they are showing.
 *
 * Started by [ScreenRecordChannel] with the screen-capture consent Android
 * asked for; runs as a foreground service (mediaProjection, plus camera and
 * microphone) with a notification whose Stop ends it. When it ends, the
 * file's path goes to [onFinished] (the channel tells Dart).
 */
class ScreenRecordService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_BUBBLE = "bubble"
        const val EXTRA_AUDIO = "audio"
        const val ACTION_STOP = "org.unifiedhub.truly_screen_record.SCREEN_RECORD_STOP"
        private const val CHANNEL = "screen_record"
        private const val NOTIFICATION_ID = 7411

        /** Recording now. */
        @Volatile
        var recording = false
            private set

        /** Told the finished file's path, or null when nothing was kept. */
        var onFinished: ((String?) -> Unit)? = null

        /** The file being recorded now, left alone by "leftovers". */
        @Volatile
        var currentFile: String? = null

        /**
         * The session folder being recorded into now (the pieces), which
         * Dart's recovery must leave alone while it records.
         */
        @Volatile
        var currentDir: String? = null

        /**
         * About how big each piece grows before the next one starts: ~30 s
         * at a screen's ~2 Mbit/s (Android 8+; before, one piece).
         */
        private const val PIECE_BYTES = 8L * 1024 * 1024

        /** Told when recording starts, or why it could not. */
        var onStarted: ((String?) -> Unit)? = null
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var bubble: FaceBubble? = null
    private var file: File? = null

    /**
     * Recorded in pieces, as the Camera does (the user asked, 2026-11-27,
     * after a 5 minute recording was lost: "this should work similar to
     * the camera app when video recording got cut off prematurely and it
     * can recover them"): truly_camera_roll's RecordingSession layout, the
     * app support folder's `recording_parts/<id>/piece_NNN.mp4` with
     * `session.json`. Each piece but the one recording is a finished MP4,
     * so a recording cut off (the app killed, the phone off) loses only
     * its last seconds; Dart's RecordingSession.recoverAll joins and files
     * them, at the stop and at every opening.
     */
    private var session: File? = null
    private val pieces = mutableListOf<File>()
    private val finishedPieces = mutableSetOf<File>()

    /** The frames on their way to the recorder, watched for black. */
    private var relay: ScreenFrameRelay? = null
    private var banner: NotSharingBanner? = null

    /** The bubble and banner, in the capture's pixels, refreshed here. */
    @Volatile
    private var skip: List<Rect> = emptyList()
    private var scale = 1f
    private val keepSkip = object : Runnable {
        override fun run() {
            skip = listOfNotNull(bubble?.bounds(), banner?.bounds()).map {
                Rect(
                    (it.left * scale).toInt(),
                    (it.top * scale).toInt(),
                    (it.right * scale).toInt() + 1,
                    (it.bottom * scale).toInt() + 1,
                )
            }
            if (recording) main.postDelayed(this, 250)
        }
    }
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            finish()
            return START_NOT_STICKY
        }
        if (recording) return START_NOT_STICKY
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        val withBubble = intent?.getBooleanExtra(EXTRA_BUBBLE, true) ?: true
        val withAudio = intent?.getBooleanExtra(EXTRA_AUDIO, true) ?: true
        if (resultCode != Activity.RESULT_OK || data == null) {
            onStarted?.invoke("Screen recording was not allowed.")
            stopSelf()
            return START_NOT_STICKY
        }
        // Foreground first: Android 14 hands out the projection only to a
        // service already in the foreground as mediaProjection.
        try {
            var types = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (withAudio) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    if (withBubble) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), types)
        } catch (e: Exception) {
            onStarted?.invoke("Could not start recording: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            start(resultCode, data, withBubble, withAudio)
            onStarted?.invoke(null)
        } catch (e: Exception) {
            cleanUp()
            onStarted?.invoke("Could not start recording: ${e.message}")
            stopForegroundCompat()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun start(resultCode: Int, data: Intent, withBubble: Boolean, withAudio: Boolean) {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("no screen capture")
        this.projection = projection

        // The screen's size, held to at most 1920 on its long side (what
        // every phone's encoder takes), in even numbers.
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        var width = metrics.widthPixels
        var height = metrics.heightPixels
        val longest = maxOf(width, height)
        if (longest > 1920) {
            width = width * 1920 / longest
            height = height * 1920 / longest
        }
        width -= width % 2
        height -= height % 2

        // filesDir is path_provider's getApplicationSupportDirectory().
        val dir = File(filesDir, "recording_parts/${System.currentTimeMillis() * 1000}")
        dir.mkdirs()
        session = dir
        currentDir = dir.absolutePath
        pieces.clear()
        finishedPieces.clear()
        val out = nextPiece()
        file = out

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        if (withAudio) recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        if (withAudio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(128_000)
            recorder.setAudioSamplingRate(44_100)
        }
        recorder.setVideoSize(width, height)
        recorder.setVideoFrameRate(30)
        // Lower than the 6 Mbit/s of before (the user asked, 2026-10-29):
        // a screen is mostly still, flat colour and text, which H.264 keeps
        // sharp with far less. About 0.06 bits a pixel a frame, so it goes
        // with the size: 720x1604 is about 2.1 Mbit/s, between 1 and 4.
        val bitRate = (width.toLong() * height * 30 * 6 / 100)
            .coerceIn(1_000_000L, 4_000_000L).toInt()
        recorder.setVideoEncodingBitRate(bitRate)
        recorder.setOutputFile(out.absolutePath)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            recorder.setMaxFileSize(PIECE_BYTES)
            recorder.setOnInfoListener { r, what, _ ->
                when (what) {
                    // Near the size: the next piece named, Android moves
                    // to it without a gap.
                    MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING -> try {
                        r.setNextOutputFile(nextPiece())
                    } catch (_: Exception) {
                    }
                    // The one before is finished now.
                    MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> {
                        if (pieces.size >= 2) finishedPieces.add(pieces[pieces.size - 2])
                        writeSession()
                    }
                    // No next piece in time: the recording ends here, kept.
                    MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ->
                        main.post { finish() }
                }
            }
        }
        recorder.prepare()
        this.recorder = recorder

        // Android 14 wants a callback before the virtual display is made.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { finish() }
            }
        }, main)
        // Through the relay, which watches for an app that does not allow
        // its screen to be shared (the user asked, 2026-10-09).
        scale = width.toFloat() / metrics.widthPixels
        val relay = ScreenFrameRelay(width, height, recorder.surface, { skip }) { blocked ->
            main.post { showBlocked(blocked) }
        }
        this.relay = relay
        display = projection.createVirtualDisplay(
            "trusted-mutuals-screen",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            relay.surface,
            null,
            main,
        )
        recorder.start()
        recording = true
        tellOurApps(true)
        if (withBubble) {
            bubble = FaceBubble(this).also { it.show() }
        }
        main.post(keepSkip)
    }

    /**
     * The app on screen does not allow sharing ([blocked]), or does again:
     * NOT SHARING! flashes over it, and the notification says so.
     */
    private fun showBlocked(blocked: Boolean) {
        if (!recording) return
        if (blocked) {
            banner = (banner ?: NotSharingBanner(this)).also { it.show() }
        } else {
            banner?.hide()
        }
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, notification(blocked))
        } catch (_: Exception) {
        }
    }

    /** The next piece's file, named in session.json before a byte of it. */
    private fun nextPiece(): File {
        val dir = session ?: throw IllegalStateException("no session")
        val f = File(dir, "piece_${pieces.size.toString().padStart(3, '0')}.mp4")
        pieces.add(f)
        writeSession()
        return f
    }

    /** session.json, as truly_camera_roll's RecordingSession writes it. */
    private fun writeSession() {
        val dir = session ?: return
        try {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
                .format(Date(dir.name.toLong() / 1000))
            val names = org.json.JSONArray(pieces.map { it.name })
            val done = org.json.JSONArray(finishedPieces.map { it.name })
            File(dir, "session.json").writeText(
                org.json.JSONObject()
                    .put("startedAt", iso)
                    .put("pieces", names)
                    .put("finished", done)
                    .toString(),
            )
        } catch (_: Exception) {
        }
    }

    /**
     * Stops, keeps the pieces when there are any, and ends the service;
     * Dart is told the session's folder (null when nothing was recorded).
     */
    private fun finish() {
        if (!recording && recorder == null) {
            stopSelf()
            return
        }
        try {
            recorder?.stop()
            pieces.lastOrNull()?.let { finishedPieces.add(it) }
        } catch (e: Exception) {
            // Stopped before any frame of the last piece: it goes; the
            // pieces before it are finished and stay.
            pieces.lastOrNull()?.delete()
        }
        writeSession()
        val dir = session
        val kept = dir?.takeIf { d ->
            d.listFiles()?.any { it.name.endsWith(".mp4") && it.length() > 0 } == true
        }?.absolutePath
        if (dir != null && kept == null) dir.deleteRecursively()
        cleanUp()
        stopForegroundCompat()
        stopSelf()
        onFinished?.invoke(kept)
    }

    /**
     * Recording, or not any more, told to our other apps (the user asked,
     * 2026-11-18: Truly Pocket Dial Protector holds its protection screen
     * off while the screen is recorded). Only apps signed with our release
     * key hold the permission to hear it.
     */
    private fun tellOurApps(on: Boolean) {
        try {
            sendBroadcast(
                Intent("com.trulysuite.action.SCREEN_RECORDING").putExtra("on", on),
                "com.trulysuite.permission.RECORDING_STATE",
            )
        } catch (_: Exception) {
        }
    }

    private fun cleanUp() {
        currentFile = null
        currentDir = null
        if (recording) tellOurApps(false)
        recording = false
        main.removeCallbacks(keepSkip)
        bubble?.hide()
        bubble = null
        banner?.hide()
        banner = null
        try {
            recorder?.release()
        } catch (_: Exception) {
        }
        recorder = null
        display?.release()
        display = null
        relay?.release()
        relay = null
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        if (recording) finish()
        super.onDestroy()
    }

    private fun notification(blocked: Boolean = false): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager?.getNotificationChannel(CHANNEL) == null
        ) {
            manager?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Screen recording", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenRecordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The app this plugin is in, whichever it is (All In One's
        // MainActivity, or Truly Suite Screen Capture's).
        val launch = (packageManager.getLaunchIntentForPackage(packageName) ?: Intent())
            .setPackage(packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(
            this,
            2,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (blocked) "Not sharing!" else "Sharing your screen")
            .setContentText(
                if (blocked) {
                    "This app does not allow its screen to be shared: the recording shows black."
                } else {
                    "Screen Capture Magic by Truly is recording. Tap Stop to finish."
                },
            )
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            // An Open button as well as the tap (the user asked, 2026-10-09).
            .addAction(0, "Open", open)
            .addAction(0, "Stop", stop)
            .build()
    }
}
