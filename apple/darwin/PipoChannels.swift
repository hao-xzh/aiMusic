import Foundation
import ImageIO
import UniformTypeIdentifiers
import AVFoundation
#if os(iOS)
import Flutter
import UIKit
import PhotosUI
#else
import FlutterMacOS
import AppKit
#endif

final class PipoChannels {
    #if os(iOS)
    private let lifecycle: FlutterMethodChannel
    private let systemUI: FlutterMethodChannel
    private var idleTimerObserver: NSObjectProtocol?
    private var tasks = [Int: UIBackgroundTaskIdentifier]()
    private var taskToken = 0
    private var voiceRouteObserver: NSObjectProtocol?
    private var voiceSpeakerOverride = false

    private func endTask(_ token: Int) {
        if let task = tasks.removeValue(forKey: token) {
            UIApplication.shared.endBackgroundTask(task)
        }
    }
    #endif
    private let artwork: PipoCoverPicker
    private let voice: FlutterMethodChannel
    private var audio: AVAudioEngine?
    private var node: AVAudioPlayerNode?
    private var sourceRate = 0

    init(_ messenger: FlutterBinaryMessenger) {
        #if os(iOS)
        lifecycle = FlutterMethodChannel(name: "pipo/assistant_lifecycle", binaryMessenger: messenger)
        systemUI = FlutterMethodChannel(name: "app.pipo.flutter/system_ui", binaryMessenger: messenger)
        #endif
        artwork = PipoCoverPicker(messenger)
        voice = FlutterMethodChannel(name: "pipo/voice", binaryMessenger: messenger)
        #if os(iOS)
        systemUI.setMethodCallHandler { [weak self] call, result in
            if call.method == "diagnosticVersion" {
                let info = Bundle.main.infoDictionary
                if let version = info?["CFBundleShortVersionString"] as? String,
                   let build = info?["CFBundleVersion"] as? String {
                    result("\(version) (\(build))")
                } else {
                    result(nil)
                }
                return
            }
            guard call.method == "setKeepScreenOn" else {
                result(FlutterMethodNotImplemented)
                return
            }
            guard let enabled = call.arguments as? Bool else {
                result(FlutterError(code: "invalid_arguments", message: "Expected a boolean", details: nil))
                return
            }
            self?.setKeepScreenOn(enabled)
            result(nil)
        }
        lifecycle.setMethodCallHandler { [weak self] call, result in
            guard let self else { result(-1); return }
            switch call.method {
            case "begin":
                self.taskToken += 1
                let token = self.taskToken
                let task = UIApplication.shared.beginBackgroundTask(withName: "Assistant checkpoint") { [weak self] in
                    guard let self, self.tasks[token] != nil else { return }
                    self.lifecycle.invokeMethod("expiring", arguments: token)
                    self.endTask(token)
                }
                guard task != .invalid else { result(-1); return }
                self.tasks[token] = task
                result(token)
            case "end":
                if let token = call.arguments as? Int { self.endTask(token) }
                result(nil)
            default: result(FlutterMethodNotImplemented)
            }
        }
        #endif
        voice.setMethodCallHandler { [weak self] call, result in
            guard let self else { result(nil); return }
            #if os(iOS)
            if call.method == "route" {
                self.observeVoiceRoute()
                result(self.voiceSpeaker())
                return
            }
            if call.method == "speaker" {
                let session = AVAudioSession.sharedInstance()
                let enabled = (call.arguments as? [String:Any])?["enabled"] as? Bool ?? false
                do {
                    if self.voiceRouteObserver != nil && self.voiceSpeaker() == nil {
                        result(nil)
                        return
                    }
                    try session.overrideOutputAudioPort(enabled ? .speaker : .none)
                    if self.voiceRouteObserver != nil {
                        self.voiceSpeakerOverride = enabled
                        result(self.voiceSpeaker())
                    } else {
                        result(session.currentRoute.outputs.contains { $0.portType == .builtInSpeaker })
                    }
                } catch { result(FlutterError(code: "route", message: "无法切换音频输出", details: nil)) }
                return
            }
            #endif
            if call.method == "stop" {
                self.stopVoice()
                #if os(iOS)
                self.endVoiceRoute()
                #endif
                result(nil)
                return
            }
            guard call.method == "write", let args = call.arguments as? [String: Any],
                  let pcm = args["pcm"] as? FlutterStandardTypedData,
                  let rate = args["sampleRate"] as? Int, (8000...96000).contains(rate) else {
                result(FlutterMethodNotImplemented); return
            }
            do { try self.playVoice(pcm.data, rate: rate); result(nil) }
            catch { self.stopVoice(); result(FlutterError(code:"audio",message:"无法播放语音",details:nil)) }
        }
    }

    #if os(iOS)
    private func setKeepScreenOn(_ enabled: Bool) {
        let app = UIApplication.shared
        if enabled {
            // Only own the change if the idle timer was enabled when we arrived.
            guard app.applicationState != .background, idleTimerObserver == nil,
                  !app.isIdleTimerDisabled else { return }
            app.isIdleTimerDisabled = true
            idleTimerObserver = NotificationCenter.default.addObserver(
                forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main
            ) { [weak self] _ in
                self?.setKeepScreenOn(false)
            }
        } else if let observer = idleTimerObserver {
            NotificationCenter.default.removeObserver(observer)
            idleTimerObserver = nil
            app.isIdleTimerDisabled = false
        }
    }

    // Only phone calls opt into route observation. A headset owns the output
    // until it disconnects; never replace it with a built-in port on a late tap.
    private func voiceSpeaker() -> Bool? {
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        guard outputs.count == 1 else { return nil }
        switch outputs[0].portType {
        case .builtInSpeaker: return true
        case .builtInReceiver: return false
        default: return nil
        }
    }

    private func observeVoiceRoute() {
        guard voiceRouteObserver == nil else { return }
        voiceRouteObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main
        ) { [weak self] notification in
            guard let self, self.voiceRouteObserver != nil else { return }
            let reason = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            if reason == AVAudioSession.RouteChangeReason.newDeviceAvailable.rawValue {
                self.clearVoiceSpeaker()
            }
            let speaker = self.voiceSpeaker()
            if speaker != true { self.voiceSpeakerOverride = false }
            self.voice.invokeMethod("route", arguments: speaker)
        }
    }

    private func clearVoiceSpeaker() {
        guard voiceSpeakerOverride else { return }
        voiceSpeakerOverride = false
        if voiceSpeaker() == true {
            try? AVAudioSession.sharedInstance().overrideOutputAudioPort(.none)
        }
    }

    private func endVoiceRoute() {
        if let observer = voiceRouteObserver {
            NotificationCenter.default.removeObserver(observer)
            voiceRouteObserver = nil
        }
        clearVoiceSpeaker()
    }

    deinit {
        systemUI.setMethodCallHandler(nil)
        setKeepScreenOn(false)
        endVoiceRoute()
    }

    #endif

    private struct InvalidVoiceData: Error {}

    private func stopVoice() {
        node?.stop()
        audio?.stop()
        node = nil
        audio = nil
        sourceRate = 0
    }
    private func playVoice(_ data: Data, rate: Int) throws {
        guard data.count > 1, data.count % 2 == 0,
              let format = AVAudioFormat(standardFormatWithSampleRate:Double(rate),channels:1)
        else { throw InvalidVoiceData() }
        if sourceRate != rate || audio?.isRunning != true {
            stopVoice()
            let engine = AVAudioEngine(), player = AVAudioPlayerNode()
            engine.attach(player)
            engine.connect(player, to:engine.mainMixerNode, format:format)
            try engine.start()
            player.play()
            audio = engine
            node = player
            sourceRate = rate
        }
        let frames = AVAudioFrameCount(data.count/2)
        guard let buffer = AVAudioPCMBuffer(pcmFormat:format,frameCapacity:frames),
              let samples = buffer.floatChannelData?[0] else { throw InvalidVoiceData() }
        buffer.frameLength = frames
        data.withUnsafeBytes { (bytes:UnsafeRawBufferPointer) in
            for i in 0..<Int(frames) {
                let raw = bytes.loadUnaligned(fromByteOffset: i*2, as:Int16.self)
                samples[i] = Float(Int16(littleEndian:raw))/32768
            }
        }
        node?.scheduleBuffer(buffer)
    }
}

// The picker grants access to a single image. Only the re-encoded artwork is
// retained, with a new path for each revision and no photo-library metadata.
private final class PipoCoverPicker: NSObject {
    let channel: FlutterMethodChannel
    private var pending: FlutterResult?
    #if os(iOS)
    private var orientationObserver: NSObjectProtocol?
    #endif

    init(_ messenger: FlutterBinaryMessenger) {
        channel = FlutterMethodChannel(name: "app.pipo.flutter/cover", binaryMessenger: messenger)
        super.init()
        channel.setMethodCallHandler { [weak self] call, result in
            guard let self else { result(nil); return }
            switch call.method {
            case "pick": self.pick(result)
            #if os(iOS)
            case "portrait": self.watchOrientation(); result(nil)
            case "stopOrientation": self.endOrientation(); result(nil)
            #endif
            default: result(FlutterMethodNotImplemented)
            }
        }
    }

    private func pick(_ result: @escaping FlutterResult) {
        guard pending == nil else { result(nil); return }
        pending = result
        #if os(iOS)
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        guard let root = scenes.first(where: { $0.activationState == .foregroundActive })?
                .windows.first(where: { $0.isKeyWindow })?.rootViewController else {
            finish(error: true)
            return
        }
        var presenter = root
        while let next = presenter.presentedViewController { presenter = next }
        var config = PHPickerConfiguration()
        config.filter = .images
        config.selectionLimit = 1
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = self
        presenter.present(picker, animated: true)
        #else
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        panel.begin { [weak self] response in
            guard response == .OK, let url = panel.url else { self?.finish(); return }
            DispatchQueue.global(qos: .userInitiated).async { self?.read(url) }
        }
        #endif
    }

    private func read(_ url: URL) {
        let saved = autoreleasepool { Self.store(url) }
        DispatchQueue.main.async { [weak self] in self?.finish(saved, error: saved == nil) }
    }

    private func finish(_ path: String? = nil, error: Bool = false) {
        let reply = pending
        pending = nil
        if error {
            reply?(FlutterError(code: "cover", message: "无法保存封面，请重新选择图片", details: nil))
        } else {
            reply?(path)
        }
    }

    private static func store(_ url: URL) -> String? {
        let fm = FileManager.default
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: 1280,
            kCGImageSourceShouldCacheImmediately: true
        ]
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
              var folder = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else { return nil }
        #if os(macOS)
        // Match path_provider's application-specific macOS support directory.
        guard let bundle = Bundle.main.bundleIdentifier else { return nil }
        folder.appendPathComponent(bundle, isDirectory: true)
        #endif
        folder.appendPathComponent("PipoCovers", isDirectory: true)
        do {
            try fm.createDirectory(at: folder, withIntermediateDirectories: true)
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try folder.setResourceValues(flags)
        } catch { return nil }
        let file = folder.appendingPathComponent(UUID().uuidString + ".jpg")
        guard let destination = CGImageDestinationCreateWithURL(file as CFURL, UTType.jpeg.identifier as CFString, 1, nil)
            else { return nil }
        CGImageDestinationAddImage(destination, image,
            [kCGImageDestinationLossyCompressionQuality: 0.92] as CFDictionary)
        guard CGImageDestinationFinalize(destination) else {
            try? fm.removeItem(at: file)
            return nil
        }
        return file.path
    }

    #if os(iOS)
    private func watchOrientation() {
        guard orientationObserver == nil, UIDevice.current.userInterfaceIdiom == .phone else { return }
        UIDevice.current.beginGeneratingDeviceOrientationNotifications()
        orientationObserver = NotificationCenter.default.addObserver(
            forName: UIDevice.orientationDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in self?.checkPortrait() }
        checkPortrait()
    }
    private func checkPortrait() {
        guard UIDevice.current.orientation == .portrait else { return }
        endOrientation()
        channel.invokeMethod("upright", arguments: nil)
    }
    private func endOrientation() {
        guard let orientationObserver else { return }
        NotificationCenter.default.removeObserver(orientationObserver)
        self.orientationObserver = nil
        UIDevice.current.endGeneratingDeviceOrientationNotifications()
    }
    deinit { endOrientation() }
    #endif
}

#if os(iOS)
extension PipoCoverPicker: PHPickerViewControllerDelegate {
    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else { finish(); return }
        provider.loadFileRepresentation(forTypeIdentifier: UTType.image.identifier) { [weak self] url, _ in
            guard let url else {
                DispatchQueue.main.async { self?.finish(error: true) }
                return
            }
            // The provider revokes access as soon as this completion returns.
            self?.read(url)
        }
    }
}
#endif
