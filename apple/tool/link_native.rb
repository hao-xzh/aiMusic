#!/usr/bin/env ruby
# frozen_string_literal: true

require 'xcodeproj'

apple_root = File.expand_path('..', __dir__)
platforms = ARGV.empty? ? %w[ios macos] : ARGV
abort "Usage: #{$PROGRAM_NAME} [ios] [macos]" unless (platforms - %w[ios macos]).empty?

archive = '"$(SRCROOT)/../build/pipo_native/$(PLATFORM_NAME)/libpipo_apple_bridge.a"'
flags = [
  archive,
  '-Wl,-u,_pipo_apple_bridge_invoke',
  '-Wl,-u,_pipo_apple_bridge_free',
  '-Wl,-export_dynamic',
  '-lc++',
  '-liconv',
  '-lresolv',
  '-Wl,-framework,CoreFoundation',
  '-Wl,-framework,Security'
]

platforms.uniq.each do |platform|
  path = File.join(apple_root, platform, 'Runner.xcodeproj')
  project = Xcodeproj::Project.open(path)
  runner = project.targets.find { |target| target.name == 'Runner' }
  abort "Runner target missing from #{path}" unless runner

  changed = false
  runner.build_configurations.each do |configuration|
    settings = configuration.build_settings
    old_flags = settings['OTHER_LDFLAGS']
    new_flags = Array(old_flags) + (flags - Array(old_flags))
    new_flags.unshift('$(inherited)') unless new_flags.include?('$(inherited)')
    next if old_flags == new_flags

    settings['OTHER_LDFLAGS'] = new_flags
    changed = true
  end
  project.save if changed
end
