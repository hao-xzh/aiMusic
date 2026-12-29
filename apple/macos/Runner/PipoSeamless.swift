import AVFoundation
import FlutterMacOS
import just_audio

private final class PipoQueuePlayer: AudioPlayer, @unchecked Sendable {
  override func pipoItemEnded(_ notification: Notification) {
    if !Thread.isMainThread {
      DispatchQueue.main.async { [weak self] in self?.pipoItemEnded(notification) }
      return
    }
    // When currentItem KVO wins the race, just_audio already advanced its
    // index. Passing the old item's end on again would finish the new item.
    // The final item stays current (actionAtItemEnd == .pause).
    guard let ended = notification.object as? AVPlayerItem,
          player?.currentItem === ended else { return }
    super.pipoItemEnded(notification)
  }
}

/// The local PCM transport and the streaming fallback share a control channel.
final class PipoSeamless {
  private let channel: FlutterMethodChannel
  private let registrar: FlutterPluginRegistrar
  private let pcm = PipoPCM()
  private var players: [String: AudioPlayer] = [:]

  init(_ registrar: FlutterPluginRegistrar) {
    self.registrar = registrar
    channel = FlutterMethodChannel(name: "app.pipo.flutter/seamless", binaryMessenger: registrar.messenger)
    channel.setMethodCallHandler { [weak self] call, reply in
      guard let self else { return reply(FlutterMethodNotImplemented) }
      self.handle(call, reply: reply)
    }
  }

  private func handle(_ call: FlutterMethodCall, reply: @escaping FlutterResult) {
    if call.method == "disposeAll" {
      for player in players.values { player.dispose(false) }
      players.removeAll()
      return reply(nil)
    }
    guard let args = call.arguments as? [String: Any], let id = args["id"] as? String else {
      return reply(FlutterError(code: "invalid_player", message: nil, details: nil))
    }
    if call.method.hasPrefix("pcm") {
      return pcm.handle(call.method, args, reply)
    }
    switch call.method {
    case "init":
      guard players[id] == nil else {
        return reply(FlutterError(code: "duplicate_player", message: nil, details: nil))
      }
      let config = args["audioLoadConfiguration"] as? [String: Any] ?? ["darwinLoadControl": NSNull()]
      players[id] = PipoQueuePlayer(registrar: registrar, playerId: id, loadConfiguration: config,
                                    useLazyPreparation: false)
      reply(nil)
    case "dispose":
      players.removeValue(forKey: id)?.dispose(false)
      reply(nil)
    case "resumeBuffered":
      // Never infer contiguity from the last loaded range. A decoder may
      // have probed the end of a file long before the playhead reaches it.
      guard let queue = players[id]?.player,
            queue.timeControlStatus == .waitingToPlayAtSpecifiedRate,
            queue.reasonForWaitingToPlay == .toMinimizeStalls,
            let item = queue.currentItem as? IndexedPlayerItem,
            let source = args["source"] as? String, item.audioSource?.sourceId == source,
            item.status == .readyToPlay,
            let position = args["positionMs"] as? Int,
            let required = args["requiredMs"] as? Int, required >= 12000
      else { return reply(false) }
      let now = item.currentTime().seconds
      guard now.isFinite, abs(now - Double(position) / 1000) < 0.5,
            item.loadedTimeRanges.contains(where: { value in
              let range = value.timeRangeValue
              return range.start.seconds <= now && range.end.seconds - now >= Double(required) / 1000
            })
      else { return reply(false) }
      queue.playImmediately(atRate: 1)
      reply(true)
    case "mediaClock":
      // The source owns the conversion to clip-relative time. A queue index
      // transition alone does not establish a new audio-time anchor.
      guard let queue = players[id]?.player,
            let item = queue.currentItem as? IndexedPlayerItem,
            let source = item.audioSource, source.sourceId == args["source"] as? String,
            item.status == .readyToPlay
      else { return reply(nil) }
      let at = source.position.seconds
      let rate = queue.timeControlStatus == .playing
        ? item.timebase.map { CMTimebaseGetEffectiveRate($0) } ?? Double(queue.rate)
        : 0
      guard at.isFinite, rate.isFinite, rate >= 0 else { return reply(nil) }
      reply([at * 1000, rate])
    default:
      reply(FlutterMethodNotImplemented)
    }
  }

  deinit {
    pcm.dispose()
    channel.setMethodCallHandler(nil)
    for player in players.values { player.dispose(true) }
  }
}
