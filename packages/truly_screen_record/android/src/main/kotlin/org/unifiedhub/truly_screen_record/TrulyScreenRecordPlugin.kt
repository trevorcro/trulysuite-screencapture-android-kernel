package org.unifiedhub.truly_screen_record

import android.content.Intent
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.PluginRegistry

/**
 * The Camera's Screen Capture as a plugin of its own (the user asked,
 * 2026-10-26: each Play-restricted permission in one package, which an app
 * gets only by depending on it). Out of TrulyCameraPlugin, so an app with
 * the camera alone (Hub, SMS, Phone, Spam Blocker, Friends) has no
 * mediaProjection/camera/microphone foreground service and no "Display
 * over other apps"; Truly Suite Camera depends on this and fills in
 * TrulyCamera.screenCapture.
 *
 *   trustedmutuals/screen_record          ScreenRecordChannel.kt
 *
 * The same channel name and calls as before, so the Dart side is
 * unchanged. Android's answers (the screen-capture consent, the camera and
 * microphone question) are passed to the channel that asked.
 */
class TrulyScreenRecordPlugin :
    FlutterPlugin,
    ActivityAware,
    PluginRegistry.ActivityResultListener,
    PluginRegistry.RequestPermissionsResultListener {

    private var messenger: BinaryMessenger? = null
    private var binding: ActivityPluginBinding? = null
    private var screenRecord: ScreenRecordChannel? = null

    override fun onAttachedToEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = engine.binaryMessenger
    }

    override fun onDetachedFromEngine(engine: FlutterPlugin.FlutterPluginBinding) {
        messenger = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attach(binding)

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) = attach(binding)

    override fun onDetachedFromActivityForConfigChanges() = detach()

    override fun onDetachedFromActivity() = detach()

    private fun attach(binding: ActivityPluginBinding) {
        this.binding = binding
        binding.addActivityResultListener(this)
        binding.addRequestPermissionsResultListener(this)
        val messenger = messenger ?: return
        // "Share Screen", with the face bubble.
        screenRecord = ScreenRecordChannel(binding.activity).also { it.register(messenger) }
    }

    private fun detach() {
        binding?.removeActivityResultListener(this)
        binding?.removeRequestPermissionsResultListener(this)
        binding = null
        screenRecord = null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        return screenRecord?.onActivityResult(requestCode, resultCode, data) ?: false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ): Boolean {
        return screenRecord?.onPermissionsResult(requestCode) == true
    }
}
