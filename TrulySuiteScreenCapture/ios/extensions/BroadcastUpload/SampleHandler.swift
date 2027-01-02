// Truly Suite Screen Capture's recorder on the iPhone (the user asked for
// "native extension versions of ... Screen Capture", 2026-12-14).
//
// Why an extension: iOS lets no app record the whole screen (other apps,
// the Home Screen) itself. Only a Broadcast Upload extension, started by
// the user from the system's Start Broadcast sheet, is handed the screen,
// as sample buffers, while the red status bar shows. This one writes them
// straight to an .mp4 (H.264 video, AAC microphone audio when the user
// turned the microphone on in that sheet) in the App Group container
// group.com.trulysuite.screencapture, which the app also opens: the app's
// side (truly_screen_record's TrulyScreenRecordPlugin.swift and
// screen_broadcast.dart) files each finished one in its list of
// recordings, as Android's MediaProjection recordings are.
//
// Limits it is written around:
// - An extension may use about 50 MB of memory, or iOS ends it: no frame
//   is copied or drawn here; the writer's own encoder takes the screen's
//   buffers, scaled down to at most 1920 on the long side.
// - It runs only while the broadcast does: broadcastFinished waits for the
//   file to be finished before it returns.
// - The file is written as "Recording-<time>.partial.mp4" and renamed to
//   "Screen recording <date>.mp4" once finished, so the app never files a
//   half-written one; movie fragments every 2 seconds keep most of one
//   whose extension was ended mid-way (the app files a stale .partial too).
// - The app's own sound (appAudio) is not kept: one audio track only, the
//   microphone, so it plays the same in every player (Android's players
//   play the first track only).
//
// The App Group and the two notification names are written again in the
// plugin (TrulyScreenRecordPlugin.swift): an extension cannot link it.

import AVFoundation
import CoreMedia
import ImageIO
import ReplayKit

private let appGroup = "group.com.trulysuite.screencapture"
private let startedNote = "com.trulysuite.screencapture.broadcast.started"
private let finishedNote = "com.trulysuite.screencapture.broadcast.finished"

/// The longest side of the video, in pixels: a full iPhone screen
/// (2796 high) is scaled down to this, in the encoder.
private let longestSide: CGFloat = 1920

class SampleHandler: RPBroadcastSampleHandler {
    /// Everything the writer touches runs here, one buffer at a time.
    private let queue = DispatchQueue(label: "trulysuite.screencapture.writer")

    private var writer: AVAssetWriter?
    private var video: AVAssetWriterInput?
    private var mic: AVAssetWriterInput?
    private var partURL: URL?
    private var started = false
    private var finished = false

    // ------------------------------------------------------------ broadcast

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        queue.sync {
            guard let folder = Self.recordingsFolder() else {
                fail("The App Group folder is missing.")
                return
            }
            let stamp = Int(Date().timeIntervalSince1970 * 1000)
            partURL = folder.appendingPathComponent("Recording-\(stamp).partial.mp4")
            Self.writeLiveMarker(true)
        }
        Self.post(startedNote)
    }

    override func broadcastPaused() {
        // Nothing comes while paused; the video simply holds the last frame.
    }

    override func broadcastResumed() {}

    override func broadcastFinished() {
        // iOS may end the process as soon as this returns: wait for the
        // file (at most 10 seconds).
        let done = DispatchSemaphore(value: 0)
        queue.async { self.finish { done.signal() } }
        _ = done.wait(timeout: .now() + 10)
        Self.writeLiveMarker(false)
        Self.post(finishedNote)
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer,
                                      with sampleBufferType: RPSampleBufferType) {
        guard CMSampleBufferDataIsReady(sampleBuffer) else { return }
        queue.sync {
            switch sampleBufferType {
            case .video:
                appendVideo(sampleBuffer)
            case .audioMic:
                appendMic(sampleBuffer)
            case .audioApp:
                // Not kept (one audio track: see the top of this file).
                break
            @unknown default:
                break
            }
        }
    }

    // --------------------------------------------------------------- writing

    /// The first frame sets the writer up: its size and turn come from it.
    private func appendVideo(_ buffer: CMSampleBuffer) {
        if finished { return }
        if writer == nil { begin(with: buffer) }
        guard started, let video = video, video.isReadyForMoreMediaData else { return }
        if !video.append(buffer) { logWriterError("video") }
    }

    private func appendMic(_ buffer: CMSampleBuffer) {
        // Sound before the first frame has no place in the video yet.
        guard started, !finished, let mic = mic, mic.isReadyForMoreMediaData else { return }
        if !mic.append(buffer) { logWriterError("microphone") }
    }

    private func begin(with first: CMSampleBuffer) {
        guard let url = partURL,
              let image = CMSampleBufferGetImageBuffer(first) else { return }
        let width = CGFloat(CVPixelBufferGetWidth(image))
        let height = CGFloat(CVPixelBufferGetHeight(image))
        guard width > 0, height > 0 else { return }

        // Scaled to fit longestSide, both sides even (H.264 wants that).
        let scale = min(1, longestSide / max(width, height))
        let outWidth = Int((width * scale / 2).rounded()) * 2
        let outHeight = Int((height * scale / 2).rounded()) * 2

        do {
            try? FileManager.default.removeItem(at: url)
            let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
            writer.shouldOptimizeForNetworkUse = false
            // A recording cut off (iOS ending the extension) still plays up
            // to its last fragment.
            writer.movieFragmentInterval = CMTime(seconds: 2, preferredTimescale: 600)

            let bitsPerSecond = max(2_000_000, min(8_000_000, outWidth * outHeight * 3))
            let video = AVAssetWriterInput(mediaType: .video, outputSettings: [
                AVVideoCodecKey: AVVideoCodecType.h264,
                AVVideoWidthKey: outWidth,
                AVVideoHeightKey: outHeight,
                AVVideoScalingModeKey: AVVideoScalingModeResizeAspect,
                AVVideoCompressionPropertiesKey: [
                    AVVideoAverageBitRateKey: bitsPerSecond,
                    AVVideoProfileLevelKey: AVVideoProfileLevelH264HighAutoLevel,
                    AVVideoExpectedSourceFrameRateKey: 30,
                    AVVideoMaxKeyFrameIntervalDurationKey: 2,
                    AVVideoAllowFrameReorderingKey: false,
                ] as [String: Any],
            ])
            video.expectsMediaDataInRealTime = true
            // The screen's buffers are always the portrait panel; the turn
            // the phone was in when recording began is kept as the video's
            // transform, so it plays the right way up. A turn made later in
            // the same recording plays sideways (a file has one transform).
            video.transform = Self.transform(for: first)

            // The microphone, AAC: when the user left it off in the sheet no
            // sound comes and the track stays empty.
            let mic = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC,
                AVSampleRateKey: 44_100,
                AVNumberOfChannelsKey: 1,
                AVEncoderBitRateKey: 64_000,
            ])
            mic.expectsMediaDataInRealTime = true

            guard writer.canAdd(video) else {
                fail("The video could not be set up.")
                return
            }
            writer.add(video)
            if writer.canAdd(mic) { writer.add(mic) }

            guard writer.startWriting() else {
                fail(writer.error?.localizedDescription ?? "The video could not be started.")
                return
            }
            writer.startSession(atSourceTime: CMSampleBufferGetPresentationTimeStamp(first))
            self.writer = writer
            self.video = video
            self.mic = writer.inputs.contains(mic) ? mic : nil
            started = true
        } catch {
            fail(error.localizedDescription)
        }
    }

    /// The turn ReplayKit says the screen was in, as a video transform.
    private static func transform(for buffer: CMSampleBuffer) -> CGAffineTransform {
        guard let number = CMGetAttachment(
            buffer, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil)
            as? NSNumber,
            let orientation = CGImagePropertyOrientation(rawValue: number.uint32Value)
        else { return .identity }
        switch orientation {
        case .right, .rightMirrored: return CGAffineTransform(rotationAngle: .pi / 2)
        case .left, .leftMirrored: return CGAffineTransform(rotationAngle: -.pi / 2)
        case .down, .downMirrored: return CGAffineTransform(rotationAngle: .pi)
        default: return .identity
        }
    }

    /// Finishes the file and gives it its final name; [done] in any case.
    private func finish(_ done: @escaping () -> Void) {
        if finished { done(); return }
        finished = true
        guard let writer = writer, started else {
            // Nothing was recorded: no file is left behind.
            if let url = partURL { try? FileManager.default.removeItem(at: url) }
            done()
            return
        }
        guard writer.status == .writing else {
            // The writer failed on the way: what it wrote stays as .partial,
            // for the app to file if it plays.
            NSLog("Screen Capture: the writer stopped: %@",
                  writer.error?.localizedDescription ?? "unknown")
            done()
            return
        }
        video?.markAsFinished()
        mic?.markAsFinished()
        writer.finishWriting {
            if writer.status == .completed, let url = self.partURL {
                Self.keep(url)
            } else {
                NSLog("Screen Capture: the recording did not finish: %@",
                      writer.error?.localizedDescription ?? "unknown")
                // Kept as .partial: the app files it if it plays.
            }
            done()
        }
    }

    /// "Recording-<ms>.partial.mp4" becomes "Screen recording <date>.mp4".
    private static func keep(_ url: URL) {
        let folder = url.deletingLastPathComponent()
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyy-MM-dd 'at' HH.mm.ss"
        var target = folder.appendingPathComponent(
            "Screen recording \(format.string(from: Date())).mp4")
        var n = 2
        while FileManager.default.fileExists(atPath: target.path) {
            target = folder.appendingPathComponent(
                "Screen recording \(format.string(from: Date())) (\(n)).mp4")
            n += 1
        }
        do {
            try FileManager.default.moveItem(at: url, to: target)
        } catch {
            NSLog("Screen Capture: could not name the recording: %@", error.localizedDescription)
        }
    }

    private func logWriterError(_ what: String) {
        if let error = writer?.error {
            NSLog("Screen Capture: %@ not written: %@", what, error.localizedDescription)
        }
    }

    /// Ends the broadcast with [reason], which iOS shows the user.
    private func fail(_ reason: String) {
        NSLog("Screen Capture: %@", reason)
        finished = true
        Self.writeLiveMarker(false)
        finishBroadcastWithError(NSError(
            domain: "com.trulysuite.screencapture", code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Screen Capture could not record: \(reason)"]))
    }

    // ---------------------------------------------------- shared with the app

    /// <App Group>/Recordings, made if needed.
    private static func recordingsFolder() -> URL? {
        guard let root = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: appGroup) else { return nil }
        let folder = root.appendingPathComponent("Recordings", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder
    }

    /// <App Group>/live: there while a broadcast records, so the app opened
    /// meanwhile shows Stop capture.
    private static func writeLiveMarker(_ live: Bool) {
        guard let root = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: appGroup) else { return }
        let marker = root.appendingPathComponent("live")
        if live {
            try? Data("\(Date().timeIntervalSince1970)".utf8).write(to: marker)
        } else {
            try? FileManager.default.removeItem(at: marker)
        }
    }

    /// Tells the app (if it is running) at once, through a Darwin
    /// notification: the only kind that crosses from an extension.
    private static func post(_ name: String) {
        CFNotificationCenterPostNotification(
            CFNotificationCenterGetDarwinNotifyCenter(),
            CFNotificationName(name as CFString), nil, nil, true)
    }
}
