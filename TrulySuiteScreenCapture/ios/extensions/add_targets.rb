# Truly Suite Screen Capture's iOS extension target, added to the Xcode
# project on the Mac that builds it (2026-12-14, the user asked for "native
# extension versions of ... Screen Capture").
#
# Why: on an iPhone no app may record the whole screen itself. Only a
# Broadcast Upload extension, which the user starts from iOS's own Start
# Broadcast sheet, is handed the screen; ours (BroadcastUpload/
# SampleHandler.swift) writes it to an .mp4 in the App Group
# group.com.trulysuite.screencapture, and the app (truly_screen_record's
# iOS side) files each finished one in its list.
#
# Why a script: nobody here has a Mac, so the extension's target is not
# kept hand-written in project.pbxproj. tools/apple/apple_build.yml runs
# this (`ruby ios/extensions/add_targets.rb`, from the app's folder, before
# `flutter build ios --config-only` and pod install) in the runner's
# checkout only. It can be run any number of times: what is there already
# is left as it is.
#
# What it makes sure of:
# - a "BroadcastUpload" app extension target (iOS 16.0, Swift 5), bundle id
#   com.trulysuite.screencapture.BroadcastUpload, automatic signing, its
#   Info.plist and entitlements (the App Group), linking ReplayKit and
#   AVFoundation, with Debug, Release and Profile configurations
#   (xcodebuild -configuration Release needs Release on every target, and
#   Flutter's Profile is the third). Its base settings are
#   BroadcastUpload.xcconfig, which takes only Flutter's Generated.xcconfig
#   (the app's version and build number, which an extension must share),
#   never Debug/Release.xcconfig, which bring CocoaPods and Flutter in;
# - Runner embeds it ("Embed App Extensions", PlugIns, before Thin Binary:
#   after it Xcode reports a dependency cycle in Flutter's Runner) and
#   builds it first;
# - Runner signs with Runner/Runner.entitlements (the same App Group) on
#   every configuration.
require 'xcodeproj'

APP_ID = 'com.trulysuite.screencapture'
EXT_NAME = 'BroadcastUpload'
EXT_ID = "#{APP_ID}.#{EXT_NAME}"
DEPLOYMENT = '16.0'

ios_dir = File.expand_path('..', __dir__)
project_path = File.join(ios_dir, 'Runner.xcodeproj')
project = Xcodeproj::Project.open(project_path)
said = []

runner = project.targets.find { |t| t.name == 'Runner' }
abort 'add_targets.rb: no Runner target' unless runner

# ------------------------------------------------------------ the files
extensions_group = project.main_group.children.find { |g| g.display_name == 'extensions' } ||
                   project.main_group.new_group('extensions', 'extensions')
ext_group = extensions_group.children.find { |g| g.display_name == EXT_NAME } ||
            extensions_group.new_group(EXT_NAME, EXT_NAME)

def file_in(group, name)
  group.files.find { |f| f.path == name } || group.new_reference(name)
end

swift_ref = file_in(ext_group, 'SampleHandler.swift')
file_in(ext_group, 'Info.plist')
file_in(ext_group, "#{EXT_NAME}.entitlements")
xcconfig_ref = file_in(ext_group, "#{EXT_NAME}.xcconfig")

# ----------------------------------------------------------- the target
ext = project.targets.find { |t| t.name == EXT_NAME }
unless ext
  ext = project.new_target(:app_extension, EXT_NAME, :ios, DEPLOYMENT, nil, :swift)
  said << "added the #{EXT_NAME} app extension target"
end

unless ext.source_build_phase.files_references.include?(swift_ref)
  ext.add_file_references([swift_ref])
  said << 'added SampleHandler.swift to its sources'
end

%w[ReplayKit AVFoundation].each do |framework|
  linked = ext.frameworks_build_phase.files_references.any? do |ref|
    ref && ref.path.to_s.end_with?("#{framework}.framework")
  end
  next if linked
  ext.add_system_framework(framework)
  said << "linked #{framework}"
end

# Debug, Release and Profile, each from Release's settings when missing.
configs = ext.build_configuration_list
%w[Debug Release Profile].each do |name|
  next if configs[name]
  source = configs['Release'] || configs.build_configurations.first
  copy = project.new(Xcodeproj::Project::Object::XCBuildConfiguration)
  copy.name = name
  copy.build_settings = Marshal.load(Marshal.dump(source.build_settings))
  configs.build_configurations << copy
  said << "added the #{name} configuration to #{EXT_NAME}"
end

ext.build_configurations.each do |config|
  config.base_configuration_reference = xcconfig_ref
  s = config.build_settings
  s['PRODUCT_BUNDLE_IDENTIFIER'] = EXT_ID
  s['PRODUCT_NAME'] = '$(TARGET_NAME)'
  s['INFOPLIST_FILE'] = "extensions/#{EXT_NAME}/Info.plist"
  s['GENERATE_INFOPLIST_FILE'] = 'NO'
  s['CODE_SIGN_ENTITLEMENTS'] = "extensions/#{EXT_NAME}/#{EXT_NAME}.entitlements"
  s['CODE_SIGN_STYLE'] = 'Automatic'
  s['IPHONEOS_DEPLOYMENT_TARGET'] = DEPLOYMENT
  s['SWIFT_VERSION'] = '5.0'
  s['TARGETED_DEVICE_FAMILY'] = '1,2'
  s['SDKROOT'] = 'iphoneos'
  s['SKIP_INSTALL'] = 'YES'
  s['APPLICATION_EXTENSION_API_ONLY'] = 'YES'
  s['ENABLE_BITCODE'] = 'NO'
  s['LD_RUNPATH_SEARCH_PATHS'] = ['$(inherited)', '@executable_path/Frameworks',
                                  '@executable_path/../../Frameworks']
  s['SWIFT_OPTIMIZATION_LEVEL'] = config.name == 'Debug' ? '-Onone' : '-O'
end
said << "set #{EXT_NAME}'s build settings (#{ext.build_configurations.map(&:name).join(', ')})"

# ------------------------------------------------- embedded in Runner
embed = runner.copy_files_build_phases.find { |p| p.name == 'Embed App Extensions' }
unless embed
  embed = runner.new_copy_files_build_phase('Embed App Extensions')
  said << 'added the Embed App Extensions phase to Runner'
end
embed.dst_subfolder_spec = '13' # PlugIns
embed.dst_path = ''
unless embed.files_references.include?(ext.product_reference)
  build_file = embed.add_file_reference(ext.product_reference, true)
  build_file.settings = { 'ATTRIBUTES' => ['RemoveHeadersOnCopy'] }
  said << "embedded #{EXT_NAME}.appex in Runner"
end

# Before Thin Binary (right after Embed Frameworks).
thin = runner.build_phases.index { |p| p.respond_to?(:name) && p.name == 'Thin Binary' }
if thin && runner.build_phases.index(embed) > thin
  runner.build_phases.move(embed, thin)
  said << 'moved Embed App Extensions before Thin Binary'
end

unless runner.dependencies.any? { |d| d.target == ext }
  runner.add_dependency(ext)
  said << "Runner now builds #{EXT_NAME} first"
end

# ---------------------------------------------- Runner's App Group
runner_group = project.main_group.children.find { |g| g.display_name == 'Runner' }
file_in(runner_group, 'Runner.entitlements') if runner_group
runner.build_configurations.each do |config|
  config.build_settings['CODE_SIGN_ENTITLEMENTS'] = 'Runner/Runner.entitlements'
end
said << "Runner signs with Runner/Runner.entitlements (#{runner.build_configurations.map(&:name).join(', ')})"

# Xcode's record of both targets' capabilities (automatic signing reads the
# entitlements themselves; this is what Xcode would have written).
attributes = project.root_object.attributes
attributes['TargetAttributes'] ||= {}
[runner, ext].each do |target|
  entry = (attributes['TargetAttributes'][target.uuid] ||= {})
  entry['CreatedOnToolsVersion'] ||= '15.0'
  entry['SystemCapabilities'] ||= {}
  entry['SystemCapabilities']['com.apple.ApplicationGroups.iOS'] = { 'enabled' => '1' }
end

project.save
puts 'add_targets.rb (Screen Capture):'
said.each { |line| puts "  - #{line}" }
