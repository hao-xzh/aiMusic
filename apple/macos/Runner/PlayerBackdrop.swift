import AppKit
import FlutterMacOS
import MetalPerformanceShaders
import QuartzCore

// Flutter reads on its raster thread. Only publish completed GPU writes and
// let the pixel-buffer pool reuse a surface after the engine releases it.
private final class BackdropTexture: NSObject, FlutterTexture {
    private let lock = NSLock()
    private var frame: CVPixelBuffer?

    func publish(_ pixel: CVPixelBuffer) {
        lock.lock()
        frame = pixel
        lock.unlock()
    }

    func copyPixelBuffer() -> Unmanaged<CVPixelBuffer>? {
        lock.lock()
        defer { lock.unlock() }
        return frame.map { Unmanaged.passRetained($0) }
    }
}

private final class BackdropDevice {
    static let shared = BackdropDevice()
    let gpu: MTLDevice
    let queue: MTLCommandQueue
    let compose, blend, grade, highlight: MTLComputePipelineState
    let cache: CVMetalTextureCache

    private init?() {
        var textureCache: CVMetalTextureCache?
        guard let gpu = MTLCreateSystemDefaultDevice(), MPSSupportsMTLDevice(gpu),
            let library = gpu.makeDefaultLibrary(), let queue = gpu.makeCommandQueue(),
            CVMetalTextureCacheCreate(nil, nil, gpu, nil, &textureCache) == kCVReturnSuccess,
            let textureCache
        else { return nil }
        func program(_ name: String) -> MTLComputePipelineState? {
            guard let function = library.makeFunction(name: name) else { return nil }
            return try? gpu.makeComputePipelineState(function: function)
        }
        guard let compose = program("pipoSleeves"), let blend = program("pipoSleeveBlend"),
            let grade = program("pipoColour"),
            let highlight = program("pipoSideLight")
        else { return nil }
        self.gpu = gpu
        self.queue = queue
        self.compose = compose
        self.blend = blend
        self.grade = grade
        self.highlight = highlight
        cache = textureCache
    }
}

private struct BackdropSurfaces {
    let layers, blurred: MTLTexture
    let blur: MPSImageGaussianBlur
    let pool: CVPixelBufferPool
    let size: CGSize

    init?(_ gpu: MTLDevice, viewport: CGSize, reusing old: BackdropSurfaces?) {
        // Do the spatial filtering on a small texture. Independent of Retina
        // scale, the longer edge is always 192 pixels.
        let factor = 192 / max(viewport.width, viewport.height)
        let w = max(1, Int((viewport.width * factor).rounded()))
        let h = max(1, Int((viewport.height * factor).rounded()))
        let radius = min(116, max(68, viewport.width * 0.078))
        let sigma = Float(radius * factor)
        if let old, old.blur.sigma == sigma {
            blur = old.blur
        } else {
            blur = MPSImageGaussianBlur(device: gpu, sigma: sigma)
            blur.edgeMode = .clamp
        }
        // A live resize often changes only logical coordinates. GPU writes
        // are serialized by requestFrame, even across a viewport change.
        if let old, old.layers.width == w, old.layers.height == h {
            layers = old.layers
            blurred = old.blurred
            pool = old.pool
            size = old.size
            return
        }
        let desc = MTLTextureDescriptor.texture2DDescriptor(
            pixelFormat: .rgba16Float, width: w, height: h, mipmapped: false)
        desc.usage = [.shaderRead, .shaderWrite]
        desc.storageMode = .private
        let attributes: [CFString: Any] = [
            kCVPixelBufferWidthKey: w, kCVPixelBufferHeightKey: h,
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey: true, kCVPixelBufferIOSurfacePropertiesKey: [:],
        ]
        var buffers: CVPixelBufferPool?
        guard let a = gpu.makeTexture(descriptor: desc), let b = gpu.makeTexture(descriptor: desc),
            CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &buffers) == kCVReturnSuccess,
            let buffers
        else { return nil }
        layers = a
        blurred = b
        pool = buffers
        size = CGSize(width: w, height: h)
    }

    func output(_ cache: CVMetalTextureCache) -> (CVPixelBuffer, CVMetalTexture, MTLTexture)? {
        var pixel: CVPixelBuffer?
        var wrapped: CVMetalTexture?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixel) == kCVReturnSuccess,
            let pixel,
            CVMetalTextureCacheCreateTextureFromImage(
                nil, cache, pixel, nil, .bgra8Unorm, layers.width, layers.height, 0, &wrapped
            ) == kCVReturnSuccess, let wrapped, let texture = CVMetalTextureGetTexture(wrapped)
        else { return nil }
        return (pixel, wrapped, texture)
    }
}

@MainActor
final class PlayerBackdrop {
    private let device: BackdropDevice
    private let texture = BackdropTexture()
    private weak var registry: FlutterTextureRegistry?
    private let textureID: Int64
    private var surfaces: BackdropSurfaces?
    private var blurredState: SIMD4<Float>?
    private var art: MTLTexture?
    private typealias Sleeve = (
        previous: MTLTexture?, current: MTLTexture, weight: Float,
        fromTone: SIMD4<Float>, shownTone: SIMD4<Float>, progress: Double
    )
    private var published: Sleeve?
    private var viewport: CGSize = .zero
    private var ambient = SIMD4<Float>(0.3, 0.3, 0.4, 0.35)
    private var limits = SIMD4<Float>(0.35, 0.5, 1, 0)
    private var edr: CAMetalLayer?
    private static let edgeFadeSeconds = 1.1
    private var edgeOpacity: Float = 1
    private var edgeFade: (from: Float, start: Double)?
    private var timer: Timer?
    private var moving = false
    private(set) var active = false
    private var pending = false
    // Keep both the buffer and its Core Video wrapper until GPU completion.
    private var writing: (CVPixelBuffer, CVMetalTexture, Sleeve?)?
    private var stopped = false
    private var elapsed: Double = 0
    private var lastTime = CACurrentMediaTime()
    private static let fadeSeconds = 1.66
    private var fadeStart: Double?
    private var reduce = false
    private var revision = 0
    private var fading: Bool {
        guard !reduce, let published else { return false }
        return published.current !== art || published.previous != nil
    }
    private var ready: FlutterResult?

    nonisolated static func prepare() {
        DispatchQueue.global(qos: .utility).async { _ = BackdropDevice.shared }
    }

    init?(registry: FlutterTextureRegistry) {
        guard let device = BackdropDevice.shared else { return nil }
        self.device = device
        self.registry = registry
        textureID = registry.register(texture)
    }

    func update(_ args: [String: Any], result: @escaping FlutterResult) {
        guard let size = args["size"] as? [Double], size.count == 2,
            size.allSatisfy({ $0.isFinite && $0 > 0 }),
            let tint = args["tint"] as? [Double], tint.count == 3,
            let safe = args["safe"] as? [Double], safe.count == 2
        else { result(nil); return }
        let next = CGSize(width: size[0], height: size[1])
        if viewport != next || surfaces == nil {
            viewport = next
            surfaces = BackdropSurfaces(device.gpu, viewport: next, reusing: surfaces)
            blurredState = nil
        }
        let reduce = args["reduce"] as? Bool == true
        if let data = args["pixels"] as? FlutterStandardTypedData,
            let width = args["width"] as? Int, let height = args["height"] as? Int,
            (1...64).contains(width), (1...64).contains(height), data.data.count == width * height * 4
        {
            let desc = MTLTextureDescriptor.texture2DDescriptor(
                pixelFormat: .rgba8Unorm, width: width, height: height, mipmapped: false)
            desc.usage = .shaderRead
            guard let uploaded = device.gpu.makeTexture(descriptor: desc) else {
                result(nil)
                return
            }
            data.data.withUnsafeBytes { bytes in
                uploaded.replace(region: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0,
                                 withBytes: bytes.baseAddress!, bytesPerRow: 4 * width)
            }
            revision &+= 1
            fadeStart = nil
            art = uploaded
            blurredState = nil
        }
        guard art != nil, surfaces != nil, !stopped else { result(nil); return }
        if self.reduce != reduce {
            revision &+= 1
            fadeStart = nil
            self.reduce = reduce
        }
        updateEdgeOpacity(
            args["fadingToFallback"] as? Bool == true ? 0 : 1,
            revealing: args["revealingFromFallback"] as? Bool == true
        )
        ambient = SIMD4(Float(tint[0]), Float(tint[1]), Float(tint[2]), Float(safe[0]))
        limits.x = Float(safe[0])
        limits.y = Float(safe[1])
        limits.w = 82 / Float(viewport.height)
        active = args["active"] as? Bool == true
        moving = active && !reduce && args["moving"] as? Bool == true
        lastTime = CACurrentMediaTime()
        if published != nil {
            result(textureID)
        } else {
            ready?(nil)
            ready = result
        }
        if active {
            requestFrame()
        } else {
            revision &+= 1
            fadeStart = nil
            pending = false
        }
        schedule()
    }

    // Flutter's opaque fallback covers the SDR texture but cannot cover this
    // native layer. Mirror its linear opacity, including a mid-fade reversal.
    private func updateEdgeOpacity(_ target: Float, revealing: Bool) {
        guard revealing || edgeOpacity != target || (reduce && edgeFade != nil) else { return }
        let now = CACurrentMediaTime()
        var from = edgeOpacity
        if revealing {
            from = 0
        } else if let edgeFade {
            let t = Float(min(1, (now - edgeFade.start) / Self.edgeFadeSeconds))
            from = edgeFade.from + (edgeOpacity - edgeFade.from) * t
        }
        edgeOpacity = target
        edgeFade = reduce || from == target ? nil : (from, now)
        if let edr { applyEdgeOpacity(edr) }
    }

    private func applyEdgeOpacity(_ layer: CAMetalLayer) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        layer.removeAnimation(forKey: "fallbackOpacity")
        layer.opacity = edgeOpacity
        guard let edgeFade, CACurrentMediaTime() - edgeFade.start < Self.edgeFadeSeconds
        else { return }
        let fade = CABasicAnimation(keyPath: "opacity")
        fade.fromValue = edgeFade.from
        fade.toValue = edgeOpacity
        fade.duration = Self.edgeFadeSeconds
        // Reattaching on an EDR display must not restart the transition.
        fade.beginTime = layer.convertTime(edgeFade.start, from: nil)
        fade.timingFunction = CAMediaTimingFunction(name: .linear)
        layer.add(fade, forKey: "fallbackOpacity")
    }

    // Keep the SDR texture beneath Flutter content. Only the extra edge
    // light goes to a small floating-point layer, using the same GPU frame.
    func display(_ host: CALayer?, potential: CGFloat, headroom: CGFloat) {
        guard active, let host, potential > 1.001, let surfaces else {
            edr?.removeFromSuperlayer()
            edr = nil
            limits.z = 1
            return
        }
        let layer = edr ?? CAMetalLayer()
        let limit = Float(min(1.62, max(1, headroom)))
        let changed = layer.frame != host.bounds || layer.drawableSize != surfaces.size ||
            abs(limits.z - limit) > 0.004 || layer.superlayer !== host
        guard changed else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        if edr == nil {
            layer.device = device.gpu
            layer.colorspace = CGColorSpace(name: CGColorSpace.extendedLinearSRGB)
            layer.pixelFormat = .rgba16Float
            layer.wantsExtendedDynamicRangeContent = true
            layer.isOpaque = false
            layer.framebufferOnly = false
            layer.maximumDrawableCount = 2
            edr = layer
        }
        layer.frame = host.bounds
        layer.drawableSize = surfaces.size
        if layer.superlayer !== host {
            host.addSublayer(layer)
            applyEdgeOpacity(layer)
        }
        CATransaction.commit()
        limits.z = limit
        requestFrame()
    }

    private func schedule() {
        if stopped || !active || (!moving && !fading) {
            timer?.invalidate()
            timer = nil
        } else if timer == nil {
            let tick = Timer(timeInterval: 1.0 / 15, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.requestFrame() }
            }
            timer = tick
            RunLoop.main.add(tick, forMode: .common)
        }
    }

    func stop() {
        stopped = true
        schedule()
        edr?.removeFromSuperlayer()
        edr = nil
        registry?.unregisterTexture(textureID)
        ready?(nil)
        ready = nil
    }

    private func requestFrame() {
        guard active, !stopped, let art, let surfaces else { return }
        guard writing == nil else { pending = true; return }
        guard let output = surfaces.output(device.cache),
            let commands = device.queue.makeCommandBuffer()
        else { ready?(nil); ready = nil; return }
        let now = CACurrentMediaTime()
        if moving { elapsed += min(0.15, now - lastTime) }
        lastTime = now
        let t: Double
        if !fading {
            t = 1
        } else if let fadeStart {
            t = min(1, max(0, (now - fadeStart) / Self.fadeSeconds))
        } else {
            // A hidden window keeps its last published progress. A newly
            // uploaded sleeve starts at zero when its first frame is ready.
            t = published?.current === art ? (published?.progress ?? 0) : 0
        }
        let state = SIMD4(Float(viewport.width), Float(viewport.height), Float(elapsed),
                          Float(t * t * (3 - 2 * t)))
        func pass(_ pipeline: MTLComputePipelineState, _ images: [MTLTexture], _ data: SIMD4<Float>,
                  grid: MTLTexture? = nil) -> Bool {
            guard let encoder = commands.makeComputeCommandEncoder() else { return false }
            encoder.setComputePipelineState(pipeline)
            for (i, texture) in images.enumerated() { encoder.setTexture(texture, index: i) }
            var params = data
            encoder.setBytes(&params, length: MemoryLayout<SIMD4<Float>>.stride, index: 0)
            let extent = grid ?? surfaces.layers
            encoder.dispatchThreads(
                MTLSize(width: extent.width, height: extent.height, depth: 1),
                threadsPerThreadgroup: MTLSize(width: 8, height: 8, depth: 1))
            encoder.endEncoding()
            return true
        }
        // Resolve the start only after the preceding GPU write has completed.
        // An upload alone never makes an intermediate sleeve visible.
        var previous: MTLTexture?
        var fromTone = ambient
        if t < 1, let published {
            fromTone = published.current === art ? published.fromTone : published.shownTone
            if published.current === art || published.weight == 0 {
                previous = published.previous
            } else if let old = published.previous, published.weight < 1 {
                let current = published.current
                let desc = MTLTextureDescriptor.texture2DDescriptor(
                    pixelFormat: .rgba16Float, width: max(old.width, current.width),
                    height: max(old.height, current.height), mipmapped: false)
                desc.usage = [.shaderRead, .shaderWrite]
                desc.storageMode = .private
                guard let mixed = device.gpu.makeTexture(descriptor: desc),
                    pass(device.blend, [old, current, mixed], SIMD4(0, 0, 0, published.weight), grid: mixed)
                else { ready?(nil); ready = nil; return }
                previous = mixed
            } else {
                previous = published.current
            }
        }
        // Tint and EDR headroom can change while the background is still.
        // Reuse the full precision GPU result until the source or pose changes.
        let recompute = blurredState != state
        if recompute {
            guard pass(device.compose, [previous ?? art, art, surfaces.layers], state)
            else { ready?(nil); ready = nil; return }
            surfaces.blur.encode(commandBuffer: commands, sourceTexture: surfaces.layers,
                                 destinationTexture: surfaces.blurred)
        }
        var tone = previous == nil ? ambient : fromTone + (ambient - fromTone) * state.w
        tone.w = ambient.w // The current viewport's safe inset is not a colour.
        guard pass(device.grade, [surfaces.blurred, output.2], tone)
        else { ready?(nil); ready = nil; return }
        if let drawable = edr?.nextDrawable(),
            pass(device.highlight, [output.2, drawable.texture], limits) {
            commands.present(drawable)
        }
        blurredState = previous == nil ? state : nil
        // Steady motion reuses the same sleeve, without retaining a new snapshot.
        let changed = previous != nil || published?.previous != nil ||
            published?.current !== art || published?.shownTone != tone
        writing = (output.0, output.1, changed ? (previous, art, state.w, fromTone, tone, t) : nil)
        let revision = self.revision
        commands.addCompletedHandler { [self] finished in
            let ok = finished.status == .completed
            Task { @MainActor in
                guard let writing = self.writing else { return }
                self.writing = nil
                guard !self.stopped else { return }
                defer {
                    if self.pending {
                        self.pending = false
                        self.requestFrame()
                    }
                }
                // Do not publish a late write over a newer selection or
                // complete the first-frame callback belonging to that request.
                guard self.active, self.revision == revision else {
                    self.blurredState = nil
                    return
                }
                if ok {
                    self.texture.publish(writing.0)
                    if let sleeve = writing.2 {
                        self.published = sleeve
                        if sleeve.previous == nil {
                            self.fadeStart = nil
                            self.schedule()
                        } else if self.fadeStart == nil {
                            self.fadeStart = CACurrentMediaTime() - sleeve.progress * Self.fadeSeconds
                        }
                    }
                    self.registry?.textureFrameAvailable(self.textureID)
                } else {
                    self.blurredState = nil
                }
                self.ready?(ok ? self.textureID : nil)
                self.ready = nil
            }
        }
        commands.commit()
    }
}
