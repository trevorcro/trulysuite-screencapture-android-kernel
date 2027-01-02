# truly_screen_record on the iPhone through CocoaPods, for a build with
# Swift Package Manager off (Package.swift is the same code): the Start
# Broadcast sheet for the app's Broadcast Upload extension and the
# recordings it left in the App Group (2026-12-14).
Pod::Spec.new do |s|
  s.name             = 'truly_screen_record'
  s.version          = '0.1.0'
  s.summary          = 'Truly Suite Screen Capture on the iPhone: the Start Broadcast sheet and the recordings.'
  s.homepage         = 'https://trulysuite.com'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Truly Suite' => 'trulysuite.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'truly_screen_record/Sources/truly_screen_record/**/*.swift'
  s.resource_bundles = { 'truly_screen_record_privacy' => ['truly_screen_record/Sources/truly_screen_record/PrivacyInfo.xcprivacy'] }
  s.dependency 'Flutter'
  s.platform         = :ios, '15.0'
  s.frameworks       = 'ReplayKit', 'AVFoundation'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.swift_version    = '5.0'
end
