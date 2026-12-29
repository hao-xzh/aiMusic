import Accelerate
import AVFoundation
import FlutterMacOS

/// Dolby Digital Plus is playable by AVFoundation but not by the Rust
/// decoder. Keep decoding local and transient. Only onset strengths leave
/// this worker, never PCM or the media data.
final class PipoLyricOnsets {
  private let channel: FlutterMethodChannel
  private var active: (id: String, task: Task<Data?, Never>)?

  init(_ messenger: FlutterBinaryMessenger) {
    channel = FlutterMethodChannel(name: "app.pipo.flutter/lyric-onsets", binaryMessenger: messenger)
    channel.setMethodCallHandler { [weak self] call, reply in
      guard let self, let args = call.arguments as? [String: String],
        let id = args["requestId"] else { return reply(nil) }
      if call.method == "cancel" {
        if self.active?.id == id { self.active?.task.cancel() }
        return reply(nil)
      }
      guard call.method == "measure", let path = args["path"], path.hasPrefix("/") else {
        return reply(FlutterMethodNotImplemented)
      }
      self.active?.task.cancel()
      let task = Task.detached(priority: .utility) { try? await Self.measure(path) }
      self.active = (id, task)
      Task { @MainActor [weak self] in
        let data = await task.value
        guard self?.active?.id == id else { return reply(nil) }
        self?.active = nil
        guard !task.isCancelled, let data else { return reply(nil) }
        reply(FlutterStandardTypedData(bytes: data))
      }
    }
  }

  deinit { active?.task.cancel() }

  private static func measure(_ path: String) async throws -> Data? {
    let deadline = DispatchTime.now() + .seconds(12)
    let asset = AVURLAsset(url: URL(fileURLWithPath: path))
    guard let track = try await asset.loadTracks(withMediaType: .audio).first,
      !Task.isCancelled else { return nil }
    let reader = try AVAssetReader(asset: asset)
    let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
      AVFormatIDKey: kAudioFormatLinearPCM,
      AVSampleRateKey: 22050, AVNumberOfChannelsKey: 1,
      AVLinearPCMBitDepthKey: 32, AVLinearPCMIsFloatKey: true,
      AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false,
    ])
    output.alwaysCopiesSampleData = false
    guard reader.canAdd(output) else { return nil }
    reader.add(output)
    guard reader.startReading() else { return nil }
    defer { if reader.status == .reading { reader.cancelReading() } }

    // Match audio/structure.rs: 1024-sample centred Hann window, 256 hop,
    // harmonic peaks in the 250–3500 Hz band, positive spectral flux.
    let n = 1024, hop = 256
    guard let dft = vDSP_DFT_zop_CreateSetup(nil, vDSP_Length(n), .FORWARD) else { return nil }
    defer { vDSP_DFT_DestroySetup(dft) }
    var window = [Float](repeating: 0, count: n)
    vDSP_hann_window(&window, vDSP_Length(n), Int32(vDSP_HANN_DENORM))
    let zeros = [Float](repeating: 0, count: n)
    var frame = zeros, real = zeros, imag = zeros, prev = zeros, cur = zeros
    var samples = [Float](repeating: 0, count: n / 2)
    var flux = [Float]()
    while let sample = output.copyNextSampleBuffer() {
      guard !Task.isCancelled, DispatchTime.now() < deadline,
        flux.count < 900 * 22050 / hop,
        let description = CMSampleBufferGetFormatDescription(sample),
        let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointee,
        asbd.mChannelsPerFrame == 1, asbd.mSampleRate == 22050,
        asbd.mBytesPerFrame == 4, asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0,
        let block = CMSampleBufferGetDataBuffer(sample) else { return nil }
      let bytes = CMBlockBufferGetDataLength(block)
      guard bytes > 0, bytes % 4 == 0, bytes <= 4 * 1024 * 1024 else { return nil }
      let offset = samples.count
      samples.append(contentsOf: repeatElement(0, count: bytes / 4))
      let status = samples.withUnsafeMutableBytes {
        CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: bytes,
          destination: $0.baseAddress!.advanced(by: offset * 4))
      }
      guard status == kCMBlockBufferNoErr else { return nil }
      var start = 0
      while start + n <= samples.count {
        samples.withUnsafeBufferPointer {
          vDSP_vmul($0.baseAddress! + start, 1, window, 1, &frame, 1, vDSP_Length(n))
        }
        vDSP_DFT_Execute(dft, frame, zeros, &real, &imag)
        for k in 10...164 { cur[k] = log1pf(100 * hypotf(real[k], imag[k])) }
        var rise: Float = 0
        for k in 11...163 {
          let delta = cur[k] - max(prev[k - 1], prev[k], prev[k + 1])
          if delta > 0 {
            let peak = cur[k] >= cur[k - 1] && cur[k] >= cur[k + 1]
            rise += peak ? delta : delta * 0.3
          }
        }
        flux.append(flux.isEmpty ? 0 : rise)
        swap(&prev, &cur)
        start += hop
      }
      samples.removeFirst(start)
    }
    guard reader.status == .completed, !flux.isEmpty, !Task.isCancelled else { return nil }
    // Normalise against a half-second neighbourhood, then quantise in the
    // same units as the Android envelope so both use the same scorer.
    var sums: [Double] = [0]
    for value in flux { sums.append(sums.last! + Double(value)) }
    var sum = 0.0, squares = 0.0
    for i in flux.indices {
      let a = max(0, i - 21), b = min(flux.count, i + 22)
      let value = max(0, Double(flux[i]) - (sums[b] - sums[a]) / Double(b - a))
      flux[i] = Float(value)
      sum += value
      squares += value * value
    }
    let count = Double(flux.count)
    let deviation = sqrt(squares / count - pow(sum / count, 2))
    guard deviation.isFinite, deviation > 0.000001 else { return nil }
    return Data(flux.map { UInt8(min(255, (Double($0) * 32 / deviation).rounded())) })
  }
}
