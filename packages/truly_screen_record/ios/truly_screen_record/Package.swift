// swift-tools-version: 5.9
// truly_screen_record on the iPhone (2026-12-14): the Start Broadcast sheet
// for the app's own Broadcast Upload extension, and the recordings it left
// in the App Group (TrulyScreenRecordPlugin.swift).
import PackageDescription

let package = Package(
    name: "truly_screen_record",
    platforms: [
        // Not above the app project's own (15.0 as Flutter makes it; the
        // archive is built for 16.0): Flutter's generated package takes
        // the project's, and SwiftPM refuses a plugin asking for more.
        .iOS("15.0")
    ],
    products: [
        .library(name: "truly-screen-record", targets: ["truly_screen_record"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_screen_record",
            dependencies: [],
            resources: [
                .process("PrivacyInfo.xcprivacy")
            ],
            linkerSettings: [
                .linkedFramework("ReplayKit"),
                .linkedFramework("AVFoundation"),
            ]
        )
    ]
)
