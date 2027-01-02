// truly_screen_record on the iPhone (2026-12-14, the user asked for "native
// extension versions of ... Screen Capture").
//
// Why it differs from Android: iOS lets no app record the whole screen
// itself, and no app may start a whole-screen recording either. The user
// starts it from iOS's own Start Broadcast sheet, which this opens
// (RPSystemBroadcastPickerView, set to the app's own Broadcast Upload
// extension); iOS then runs that extension (the app's
// ios/extensions/BroadcastUpload/SampleHandler.swift), which writes the
// video into the App Group container "group.<app id>"/Recordings. The red
// status bar shows meanwhile; it is stopped there, in Control Centre, or by
// opening the sheet again. So there is no face bubble, no overlay and no
// notification here: those are Android's (ScreenRecordService.kt).
//
// This side only opens the sheet, says whether a recording is going, and
// lists and deletes the finished files; screen_broadcast.dart files each
// in the app's list (CameraRoll), where play, save to Photos, share and
// delete are the same as Android's.
//
// Channel "trulysuite/screen_broadcast":
//   pick              -> opens the Start Broadcast sheet (Stop when live)
//   status            -> {live, ready}: recording now; App Group there
//   recordings        -> [{path, name, bytes, at, durationMs, partial}]
//   delete {path}     -> removes one of those
// and to Dart: changed {live}, when a recording starts or ends.
//
// The App Group, the extension's id and the two notification names follow
// the app's bundle id (com.trulysuite.screencapture), and are written again
// in SampleHandler.swift, which cannot link this.
import AVFoundation
import Flutter
import ReplayKit
import UIKit

public class TrulyScreenRecordPlugin: NSObject, FlutterPlugin {
    private let channel: FlutterMethodChannel
    private var picker: RPSystemBroadcastPickerView?

    private static var appId: String { Bundle.main.bundleIdentifier ?? "com.trulysuite.screencapture" }
    private static var appGroup: String { "group.\(appId)" }
    private static var extensionId: String { "\(appId).BroadcastUpload" }
    private static var startedNote: String { "\(appId).broadcast.started" }
    private static var finishedNote: String { "\(appId).broadcast.finished" }

    /// A .partial file untouched this long, with nothing recording, was
    /// left by an extension iOS ended: it is listed, to be filed if it plays.
    private static let staleSeconds: TimeInterval = 30

    init(channel: FlutterMethodChannel) {
        self.channel = channel
        super.init()
        listen()
    }

    public static func register(with registrar: FlutterPluginRegistrar) {
        let channel = FlutterMethodChannel(
            name: "trulysuite/screen_broadcast", binaryMessenger: registrar.messenger())
        registrar.addMethodCallDelegate(TrulyScreenRecordPlugin(channel: channel), channel: channel)
    }

    deinit {
        CFNotificationCenterRemoveEveryObserver(
            CFNotificationCenterGetDarwinNotifyCenter(),
            Unmanaged.passUnretained(self).toOpaque())
        NotificationCenter.default.removeObserver(self)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = call.arguments as? [String: Any] ?? [:]
        switch call.method {
        case "pick":
            result(pick())
        case "status":
            result(["live": Self.live(), "ready": Self.recordingsFolder() != nil])
        case "recordings":
            // UIScreen is read here, on the main thread; the files away from it.
            let recordingNow = Self.live()
            DispatchQueue.global(qos: .userInitiated).async {
                let list = Self.recordings(recordingNow: recordingNow)
                DispatchQueue.main.async { result(list) }
            }
        case "delete":
            guard let path = args["path"] as? String,
                  let folder = Self.recordingsFolder(),
                  URL(fileURLWithPath: path).standardizedFileURL.path
                      .hasPrefix(folder.standardizedFileURL.path) else {
                return result(false)
            }
            do {
                try FileManager.default.removeItem(atPath: path)
                result(true)
            } catch {
                NSLog("truly_screen_record: delete %@: %@", path, error.localizedDescription)
                result(false)
            }
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    // ------------------------------------------------- the Start Broadcast sheet

    /// Opens iOS's sheet for our extension, with its microphone button: the
    /// picker is a button that only the user can press, so an invisible one
    /// is put in the window and its button pressed for them (no other way
    /// to open it from an app's own button). Answers why not, or nil.
    private func pick() -> String? {
        guard let window = Self.keyWindow() else { return "The app has no window yet." }
        picker?.removeFromSuperview()
        let view = RPSystemBroadcastPickerView(frame: CGRect(x: 0, y: 0, width: 44, height: 44))
        view.preferredExtension = Self.extensionId
        view.showsMicrophoneButton = true
        view.alpha = 0.011
        view.isUserInteractionEnabled = false
        window.addSubview(view)
        picker = view
        guard let button = Self.button(in: view) else {
            return "iOS did not open its Start Broadcast sheet."
        }
        button.sendActions(for: .allTouchEvents)
        return nil
    }

    private static func button(in view: UIView) -> UIButton? {
        for sub in view.subviews {
            if let button = sub as? UIButton { return button }
            if let found = button(in: sub) { return found }
        }
        return nil
    }

    private static func keyWindow() -> UIWindow? {
        let windows = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .flatMap { $0.windows }
        return windows.first { $0.isKeyWindow } ?? windows.first
    }

    // ------------------------------------------------------ recording now?

    /// The extension's marker is there and iOS says the screen is being
    /// captured (the marker alone could be left by an extension iOS ended).
    private static func live() -> Bool {
        guard let root = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: appGroup) else { return false }
        let marker = root.appendingPathComponent("live")
        return FileManager.default.fileExists(atPath: marker.path) && UIScreen.main.isCaptured
    }

    /// The extension's Darwin notifications (started, finished) and iOS's
    /// own "captured" change, each told to Dart as `changed`.
    private func listen() {
        let center = CFNotificationCenterGetDarwinNotifyCenter()
        let me = Unmanaged.passUnretained(self).toOpaque()
        for name in [Self.startedNote, Self.finishedNote] {
            CFNotificationCenterAddObserver(
                center, me,
                { _, observer, _, _, _ in
                    guard let observer = observer else { return }
                    let plugin = Unmanaged<TrulyScreenRecordPlugin>
                        .fromOpaque(observer).takeUnretainedValue()
                    DispatchQueue.main.async { plugin.tellChanged() }
                },
                name as CFString, nil, .deliverImmediately)
        }
        NotificationCenter.default.addObserver(
            self, selector: #selector(capturedChanged),
            name: UIScreen.capturedDidChangeNotification, object: nil)
    }

    @objc private func capturedChanged() { tellChanged() }

    private func tellChanged() {
        channel.invokeMethod("changed", arguments: ["live": Self.live()])
    }

    // --------------------------------------------------------- the files

    private static func recordingsFolder() -> URL? {
        guard let root = FileManager.default.containerURL(
            forSecurityApplicationGroupIdentifier: appGroup) else { return nil }
        let folder = root.appendingPathComponent("Recordings", isDirectory: true)
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder
    }

    /// The finished recordings, and any .partial one left by an extension
    /// iOS ended (nothing recording, untouched for staleSeconds), oldest
    /// first. Its length is read from the file (cheap: the header only).
    private static func recordings(recordingNow: Bool) -> [[String: Any]] {
        guard let folder = recordingsFolder() else { return [] }
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey, .creationDateKey]
        guard let urls = try? FileManager.default.contentsOfDirectory(
            at: folder, includingPropertiesForKeys: keys, options: [.skipsHiddenFiles])
        else { return [] }
        var list: [[String: Any]] = []
        for url in urls where url.pathExtension.lowercased() == "mp4" {
            let values = try? url.resourceValues(forKeys: Set(keys))
            let modified = values?.contentModificationDate ?? Date()
            let partial = url.lastPathComponent.hasSuffix(".partial.mp4")
            if partial && (recordingNow || Date().timeIntervalSince(modified) < staleSeconds) {
                continue
            }
            let at = values?.creationDate ?? modified
            let seconds = CMTimeGetSeconds(AVURLAsset(url: url).duration)
            list.append([
                "path": url.path,
                "name": url.lastPathComponent,
                "bytes": values?.fileSize ?? 0,
                "at": Int(at.timeIntervalSince1970 * 1000),
                "durationMs": seconds.isFinite ? Int(seconds * 1000) : 0,
                "partial": partial,
            ])
        }
        return list.sorted { ($0["at"] as? Int ?? 0) < ($1["at"] as? Int ?? 0) }
    }
}
