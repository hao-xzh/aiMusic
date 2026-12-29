import AVFoundation
#if os(iOS)
import Flutter
#else
import FlutterMacOS
#endif
import just_audio

private final class PipoQueuePlayer: AudioPlayer, @unchecked Sendable {
  #if os(iOS)
  override func pipoBroadcast() {
    // Buffer KVO can precede currentItem KVO. Re-read the indexed source
    // on both broadcasts so a new index never inherits the last track's time.
    if player?.currentItem != nil { pipoUpdatePosition() }
    super.pipoBroadcast()
  }
  #endif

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
    #if os(iOS)
    // The eager player has no native repeat or lazy treadmill. If the end
    // notification wins, wait for AVQueuePlayer to commit the next item.
    // Its currentItem observer will publish the index exactly once.
    if let queue = player, queue.actionAtItemEnd == .advance, queue.items().count > 1 {
      return
    }
    #endif
    super.pipoItemEnded(notification)
  }
}

/// The local PCM transport and the streaming fallback share a control channel.
final class PipoSeamless {
  private let channel: FlutterMethodChannel
  private let registrar: FlutterPluginRegistrar
  #if os(macOS)
  private let pcm = PipoPCM()
  #endif
  private var players: [String: AudioPlayer] = [:]

  init(_ registrar: FlutterPluginRegistrar) {
    self.registrar = registrar
    #if os(iOS)
    let messenger = registrar.messenger()
    #else
    let messenger = registrar.messenger
    #endif
    channel = FlutterMethodChannel(name: "app.pipo.flutter/seamless", binaryMessenger: messenger)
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
    #if os(macOS)
    if call.method.hasPrefix("pcm") {
      return pcm.handle(call.method, args, reply)
    }
    #endif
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
    #if os(iOS)
    case "pipoSetEnd":
      // Keep the original item in place. The bridge and its continuation
      // must already be the immediate neighbours before shortening A.
      guard let queue = players[id]?.player,
            let item = queue.currentItem as? IndexedPlayerItem,
            let source = args["source"] as? String, item.audioSource?.sourceId == source
      else { return reply(false) }
      if args["cutUs"] == nil {
        item.forwardPlaybackEndTime = .invalid
        return reply(true)
      }
      guard let cutUs = args["cutUs"] as? NSNumber else { return reply(false) }
      let items = queue.items()
      let cut = CMTime(value: cutUs.int64Value, timescale: 1_000_000)
      let now = item.currentTime().seconds
      guard items.count >= 3, items.first === item,
            let bridge = items[1] as? IndexedPlayerItem,
            let tail = items[2] as? IndexedPlayerItem,
            let bridgeID = args["bridge"] as? String, bridge.audioSource?.sourceId == bridgeID,
            let tailID = args["tail"] as? String, tail.audioSource?.sourceId == tailID,
            bridge.status != .failed, tail.status != .failed,
            item.status == .readyToPlay, queue.actionAtItemEnd == .advance,
            now.isFinite, cut.seconds - now >= 2,
            item.duration.seconds.isFinite, cut.seconds < item.duration.seconds
      else { return reply(false) }
      // A clipped continuation still uses the original item's time base.
      item.forwardPlaybackEndTime = cut
      return reply(true)
    case "atSourceEnd":
      // A last item may already have paused before a neighbour was inserted.
      // Never advance a queue from a clamped or extrapolated Dart timestamp.
      guard let queue = players[id]?.player,
            let item = queue.currentItem as? IndexedPlayerItem,
            let source = args["source"] as? String, item.audioSource?.sourceId == source,
            queue.timeControlStatus == .paused, item.status == .readyToPlay,
            !item.forwardPlaybackEndTime.isValid,
            item.duration.seconds.isFinite, item.duration.seconds > 0
      else { return reply(false) }
      let position = item.currentTime().seconds
      reply(position.isFinite && position >= item.duration.seconds - 0.02)
    #endif
    #if os(macOS)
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
    #endif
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
    #if os(macOS)
    pcm.dispose()
    #endif
    channel.setMethodCallHandler(nil)
    for player in players.values { player.dispose(true) }
  }
}
