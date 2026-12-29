import AVFoundation
import Darwin
import FlutterMacOS
import OSLog

/// A session keeps one player timeline for cached originals and the rendered bridge.
final class PipoPCM {
  private let log = Logger(subsystem: "app.pipo.flutter", category: "Playback")

  private enum PCMError: Error {
    case unsupportedSource
    case incompleteRead
    case underrun
  }

  private final class Source {
    let file: AVAudioFile
    let frames: AVAudioFramePosition
    let rate: Double

    init(path: String) throws {
      guard path.hasPrefix("/") else { throw PCMError.unsupportedSource }
      file = try AVAudioFile(forReading: URL(fileURLWithPath: path),
                             commonFormat: .pcmFormatFloat32, interleaved: false)
      frames = file.length
      rate = file.processingFormat.sampleRate
      guard file.processingFormat.channelCount == 2, (1_000...768_000).contains(rate), frames > 0 else {
        throw PCMError.unsupportedSource
      }
    }

    func read(at frame: AVAudioFramePosition, count: AVAudioFrameCount) throws -> AVAudioPCMBuffer {
      guard let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: count) else {
        throw PCMError.incompleteRead
      }
      if file.framePosition != frame { file.framePosition = frame }
      try file.read(into: buffer, frameCount: count)
      guard buffer.frameLength > 0 else { throw PCMError.incompleteRead }
      return buffer
    }

    // MP3 packet seeks can land early on VBR files. Decode the short intro
    // sequentially off the scheduling queue to reach the exact splice frame.
    func prime(at frame: AVAudioFramePosition, count: AVAudioFrameCount) throws -> AVAudioPCMBuffer {
      if frame > 0, Double(frame) <= rate * 30,
         file.fileFormat.streamDescription.pointee.mFormatID == kAudioFormatMPEGLayer3 {
        var decoded: AVAudioFramePosition = 0
        while decoded < frame {
          let buffer = try read(at: decoded, count: AVAudioFrameCount(min(8192, frame - decoded)))
          decoded += AVAudioFramePosition(buffer.frameLength)
        }
      }
      return try read(at: frame, count: count)
    }

    func frame(_ time: Int, units: Double) -> AVAudioFramePosition {
      let value = (Double(max(0, time)) * rate / units).rounded()
      return value >= Double(frames) ? frames : AVAudioFramePosition(value)
    }

    func milliseconds(_ frame: AVAudioFramePosition) -> Int {
      Int(Double(frame) * 1_000 / rate)
    }
  }

  private struct Track {
    let token: Int
    let source: Source
  }

  private struct Section {
    let track: Track
    let source: Source
    let sourceStart: AVAudioFramePosition
    let start: AVAudioFramePosition
    var end: AVAudioFramePosition
    let bridge: Bool
    var firstBuffer: AVAudioPCMBuffer?

    func sourceFrame(at frame: AVAudioFramePosition) -> AVAudioFramePosition {
      sourceStart + frame - start
    }
  }

  // Control, decoding and scheduling run off the main and audio-render threads.
  // Opening/priming a replacement must not block the current source's refill.
  private let queue = DispatchQueue(label: "app.pipo.pcm", qos: .userInitiated)
  private let preparationQueue = DispatchQueue(label: "app.pipo.pcm.prepare", qos: .userInitiated)
  private var timer: DispatchSourceTimer?
  private var configurationObserver: NSObjectProtocol?
  private var engine: AVAudioEngine?
  private var node: AVAudioPlayerNode?
  private var id: String?
  private var sections: [Section] = []
  private var rate: Double = 0
  private var chunk: AVAudioFrameCount = 0
  private var presentationLatency: Double = 0
  // A replacement node starts at sample zero. Sections keep their absolute
  // frame coordinates, including a bridge already in progress.
  private var nodeOrigin: AVAudioFramePosition = 0
  private var scheduledThrough: AVAudioFramePosition = 0
  private var renderedThrough: AVAudioFramePosition = 0
  private var playedThrough: AVAudioFramePosition = 0
  private var audibleFrame: AVAudioFramePosition = 0
  private var playStartedHostTime: UInt64 = 0
  private var scheduleRevision: UInt64 = 0
  private var stageRevision: UInt64 = 0
  private var playing = false
  private var ended = false
  private var failed = false
  private var disposed = false

  init() {}

  deinit {
    timer?.cancel()
    if let observer = configurationObserver { NotificationCenter.default.removeObserver(observer) }
  }

  func dispose() {
    queue.async {
      self.disposed = true
      self.close()
    }
  }

  func handle(_ method: String, _ args: [String: Any], _ reply: @escaping FlutterResult) {
    let respond: FlutterResult = { result in DispatchQueue.main.async { reply(result) } }
    queue.async { self.call(method, args, respond) }
  }

  private func call(_ method: String, _ args: [String: Any], _ reply: @escaping FlutterResult) {
    guard !disposed, let requestedID = args["id"] as? String else {
      return reply(method == "pcmPosition" ? nil : false)
    }
    if method == "pcmOpen" {
      guard let path = args["path"] as? String, let token = args["token"] as? Int,
            let position = args["positionMs"] as? Int, let play = args["play"] as? Bool else {
        return reply(false)
      }
      return reply(open(requestedID, path: path, token: token, position: position, play: play))
    }
    guard id == requestedID else { return reply(method == "pcmPosition" ? nil : false) }
    refreshClock()
    switch method {
    case "pcmPosition":
      reply(position())
    case "pcmStage":
      stage(args, reply)
    case "pcmClear":
      reply(clear(args["token"] as? Int))
    case "pcmSeek":
      guard let position = args["positionMs"] as? Int, let current = sections.first,
            args["token"] as? Int == current.track.token, !failed else { return reply(false) }
      let resumePlayback = playing
      reset(to: current.track, sourceFrame: current.track.source.frame(position, units: 1_000))
      log.notice("PCM seek targetMs=\(position) resume=\(resumePlayback)")
      reply(!resumePlayback || ended || play())
    case "pcmPlay":
      reply(play())
    case "pcmPause":
      guard !failed else { return reply(false) }
      node?.pause()
      playing = false
      stopTimer()
      log.notice("PCM pause audible=\(self.audibleFrame) rendered=\(self.renderedThrough)")
      reply(true)
    case "pcmClose":
      close()
      reply(true)
    default:
      reply(FlutterMethodNotImplemented)
    }
  }

  private func open(_ id: String, path: String, token: Int, position: Int, play shouldPlay: Bool) -> Bool {
    close()
    guard let source = try? Source(path: path) else { return false }
    self.id = id
    rate = source.rate
    chunk = AVAudioFrameCount(max(1, source.rate * 0.06))
    reset(to: Track(token: token, source: source), sourceFrame: source.frame(position, units: 1_000))
    return !shouldPlay || ended || play()
  }

  private func attachOutput() -> Bool {
    guard let source = sections.first?.source else { return false }
    let engine = AVAudioEngine()
    let node = AVAudioPlayerNode()
    let outputFormat = engine.outputNode.outputFormat(forBus: 0)
    guard outputFormat.sampleRate > 0, outputFormat.channelCount > 0 else { return false }
    engine.attach(node)
    engine.connect(node, to: engine.mainMixerNode, format: source.file.processingFormat)
    engine.prepare()
    self.engine = engine
    self.node = node
    configurationObserver = NotificationCenter.default.addObserver(
      forName: .AVAudioEngineConfigurationChange, object: engine, queue: nil
    ) { [weak self, weak engine] _ in
      guard let self, let engine else { return }
      self.queue.async {
        guard self.engine === engine, !self.failed else { return }
        if self.playing {
          self.fail()
        } else {
          // Bluetooth can disconnect or renegotiate while paused. The node
          // is gone, but the recording and pending splice are still valid.
          self.detachOutput()
          self.log.notice("PCM paused route change, retaining frame=\(self.audibleFrame)")
        }
      }
    }
    return true
  }

  private func reset(to track: Track, sourceFrame: AVAudioFramePosition) {
    stageRevision &+= 1
    stopNode()
    sections = [Section(track: track, source: track.source, sourceStart: sourceFrame,
                        start: 0, end: track.source.frames - sourceFrame, bridge: false)]
    nodeOrigin = 0
    scheduledThrough = 0
    renderedThrough = 0
    playedThrough = 0
    audibleFrame = 0
    ended = sourceFrame == track.source.frames
    failed = false
  }

  private func close() {
    stageRevision &+= 1
    detachOutput()
    id = nil
    sections.removeAll()
  }

  private func detachOutput() {
    if let observer = configurationObserver { NotificationCenter.default.removeObserver(observer) }
    configurationObserver = nil
    stopNode()
    engine?.stop()
    engine = nil
    node = nil
    nodeOrigin = audibleFrame
    scheduledThrough = nodeOrigin
    renderedThrough = nodeOrigin
    playedThrough = nodeOrigin
  }

  private func stopNode() {
    scheduleRevision &+= 1
    stopTimer()
    node?.stop()
    playing = false
  }

  private func fail() {
    guard !failed else { return }
    log.error("PCM fallback rendered=\(self.renderedThrough) scheduled=\(self.scheduledThrough) played=\(self.playedThrough)")
    stageRevision &+= 1
    stopNode()
    engine?.stop()
    failed = true
  }

  private func stage(_ args: [String: Any], _ reply: @escaping FlutterResult) {
    guard let token = args["token"] as? Int, sections.first?.track.token == token,
          let next = args["next"] as? Int, let path = args["path"] as? String,
          !failed, !ended else { return reply(false) }

    let bridgePath = args["bridge"] as? String
    let cutUs = args["cutUs"] as? Int
    let resumeUs = args["resumeUs"] as? Int
    let hasBridge = args["bridge"] != nil || args["cutUs"] != nil || args["resumeUs"] != nil
    if hasBridge {
      guard bridgePath != nil, let cutUs, cutUs > 0, let resumeUs, resumeUs >= 0 else { return reply(false) }
    }
    stageRevision &+= 1
    let revision = stageRevision
    let rate = self.rate
    let chunk = self.chunk
    preparationQueue.async {
      guard self.queue.sync(execute: { self.stageRevision == revision }) else { return reply(false) }
      let prepared = Result { () -> [Section] in
        let source = try Source(path: path)
        guard source.rate == rate else { throw PCMError.unsupportedSource }
        let track = Track(token: next, source: source)
        let resumeFrame = source.frame(resumeUs ?? 0, units: 1_000_000)
        guard resumeFrame < source.frames else { throw PCMError.unsupportedSource }
        var timeline: [Section] = []
        var start: AVAudioFramePosition = 0
        if let bridgePath {
          let bridge = try Source(path: bridgePath)
          guard bridge.rate == rate, bridge.file.fileFormat.streamDescription.pointee.mFormatID == kAudioFormatLinearPCM else {
            throw PCMError.unsupportedSource
          }
          let count = AVAudioFrameCount(min(AVAudioFramePosition(chunk), bridge.frames))
          let first = try bridge.read(at: 0, count: count)
          timeline.append(Section(track: track, source: bridge, sourceStart: 0,
                                  start: 0, end: bridge.frames, bridge: true, firstBuffer: first))
          start = bridge.frames
        }
        let length = source.frames - resumeFrame
        let first = try source.prime(at: resumeFrame, count: AVAudioFrameCount(min(AVAudioFramePosition(chunk), length)))
        timeline.append(Section(track: track, source: source, sourceStart: resumeFrame,
                                start: start, end: start + length, bridge: false, firstBuffer: first))
        return timeline
      }
      self.queue.async {
        self.refreshClock()
        guard self.stageRevision == revision, !self.failed, !self.ended,
              self.sections.first?.track.token == token, let sections = try? prepared.get() else {
          return reply(false)
        }
        reply(self.commit(sections, cutUs: cutUs))
      }
    }
  }

  private var currentOriginalIndex: Int { sections.first?.bridge == true ? 1 : 0 }

  private func commit(_ next: [Section], cutUs: Int?) -> Bool {
    let index = currentOriginalIndex
    guard sections.indices.contains(index) else { return false }
    let original = sections[index]
    let originalEnd = original.start + original.source.frames - original.sourceStart
    var cut = originalEnd
    if let cutUs {
      let frame = original.source.frame(cutUs, units: 1_000_000)
      guard frame > original.sourceStart, frame < original.source.frames else { return false }
      cut = original.start + frame - original.sourceStart
    }
    // Buffers already handed to the node cannot be edited independently.
    guard scheduledThrough <= min(cut, original.end),
          cut - renderedThrough >= AVAudioFramePosition(chunk) else { return false }
    sections[index].end = cut
    sections.removeSubrange((index + 1)..<sections.count)
    sections.append(contentsOf: next.map { section in
      Section(track: section.track, source: section.source, sourceStart: section.sourceStart,
              start: section.start + cut, end: section.end + cut,
              bridge: section.bridge, firstBuffer: section.firstBuffer)
    })
    log.notice("PCM staged bridge=\(cutUs != nil) atFrame=\(cut) resumeFrame=\(next.last?.sourceStart ?? 0)")
    return true
  }

  private func clear(_ token: Int?) -> Bool {
    guard let token, sections.first?.track.token == token, !failed else { return false }
    stageRevision &+= 1
    let index = currentOriginalIndex
    guard sections.count > index + 1 else { return true }
    let original = sections[index]
    guard scheduledThrough <= original.end, renderedThrough < original.end else { return false }
    sections[index].end = original.start + original.source.frames - original.sourceStart
    sections.removeSubrange((index + 1)..<sections.count)
    return true
  }

  private func play() -> Bool {
    guard !failed, !ended else { return false }
    if playing { return true }
    // A configuration notification may still be queued when Play arrives.
    if let engine, !engine.isRunning { detachOutput() }
    if engine == nil, !attachOutput() { return false }
    guard let engine, let node else { return false }
    do {
      if !engine.isRunning { try engine.start() }
      presentationLatency = max(engine.outputNode.presentationLatency, node.outputPresentationLatency)
      try refill()
    } catch {
      fail()
      return false
    }
    playStartedHostTime = mach_absolute_time()
    node.play()
    playing = true
    log.notice("PCM play rate=\(self.rate) latencyMs=\(self.presentationLatency * 1000) played=\(self.playedThrough)")
    let timer = DispatchSource.makeTimerSource(queue: queue)
    timer.schedule(deadline: .now() + .milliseconds(20), repeating: .milliseconds(20), leeway: .milliseconds(3))
    timer.setEventHandler { [weak self] in self?.tick() }
    self.timer = timer
    timer.resume()
    return true
  }

  private func stopTimer() {
    timer?.cancel()
    timer = nil
  }

  private func tick() {
    refreshClock()
    guard playing else { return }
    do { try refill() } catch { fail() }
  }

  private func refill() throws {
    guard let node else { return }
    let target = renderedThrough + AVAudioFramePosition(chunk) * 8
    while scheduledThrough < target,
          let index = sections.firstIndex(where: { scheduledThrough < $0.end }) {
      let section = sections[index]
      let count = AVAudioFrameCount(min(AVAudioFramePosition(chunk), section.end - scheduledThrough))
      let buffer: AVAudioPCMBuffer
      if scheduledThrough == section.start, let first = section.firstBuffer, first.frameLength <= count {
        buffer = first
      } else {
        buffer = try section.source.read(at: section.sourceFrame(at: scheduledThrough), count: count)
      }
      if playing, let render = node.lastRenderTime, render.isHostTimeValid, render.hostTime >= playStartedHostTime,
         let time = node.playerTime(forNodeTime: render), time.isSampleTimeValid,
         nodeOrigin + time.sampleTime >= scheduledThrough {
        throw PCMError.underrun
      }
      sections[index].firstBuffer = nil
      let start = AVAudioTime(sampleTime: scheduledThrough - nodeOrigin, atRate: rate)
      let end = scheduledThrough + AVAudioFramePosition(buffer.frameLength)
      let revision = scheduleRevision
      node.scheduleBuffer(buffer, at: start, options: [], completionCallbackType: .dataPlayedBack) { [weak self] _ in
        self?.queue.async { [weak self] in
          guard let self, self.scheduleRevision == revision else { return }
          // This callback already includes device latency.
          self.playedThrough = max(self.playedThrough, end)
        }
      }
      scheduledThrough = end
    }
  }

  private func refreshClock() {
    guard playing, !failed, !ended, let total = sections.last?.end else { return }
    var presented = playedThrough
    guard engine?.isRunning == true, let node else { return fail() }
    let now = AVAudioTime.seconds(forHostTime: mach_absolute_time())
    // Stop/seek can leave the last render timestamp on the old timebase.
    if let render = node.lastRenderTime, render.isHostTimeValid, render.hostTime >= playStartedHostTime,
       let time = node.playerTime(forNodeTime: render), time.isSampleTimeValid {
      let timelineFrame = nodeOrigin + time.sampleTime
      renderedThrough = max(renderedThrough, timelineFrame)
      if renderedThrough >= scheduledThrough, scheduledThrough < total { return fail() }
      let sinceRender = now - AVAudioTime.seconds(forHostTime: render.hostTime)
      let frame = timelineFrame + AVAudioFramePosition(((sinceRender - presentationLatency) * rate).rounded(.down))
      // Until playback is confirmed, stay at the original or restored frame.
      if playedThrough > nodeOrigin {
        presented = max(presented, min(frame, playedThrough + AVAudioFramePosition(chunk)))
      }
    } else if now - AVAudioTime.seconds(forHostTime: playStartedHostTime) > 1 {
      return fail()
    }
    audibleFrame = max(audibleFrame, min(scheduledThrough, presented))
    while sections.count > 1, let first = sections.first, audibleFrame >= first.end {
      sections.removeFirst()
      log.notice("PCM boundary frame=\(first.end) audible=\(self.audibleFrame) enteringBridge=\(self.sections[0].bridge) sourceMs=\(self.sections[0].source.milliseconds(self.sections[0].sourceStart))")
    }
    if playedThrough >= total {
      ended = true
      stopNode()
    }
  }

  private func position() -> [String: Any]? {
    guard let section = sections.first else { return nil }
    let frame = section.sourceFrame(at: min(audibleFrame, section.end))
    return [
      "token": section.track.token,
      "positionMs": section.source.milliseconds(frame),
      "bridge": section.bridge,
      "durationMs": section.track.source.milliseconds(section.track.source.frames),
      "playing": playing,
      "ended": ended,
      "failed": failed,
    ]
  }
}
