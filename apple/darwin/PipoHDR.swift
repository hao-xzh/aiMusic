import CoreImage
import Foundation
import Metal
import QuartzCore

#if os(iOS)
    import Flutter
    import UIKit
    typealias PipoHDRHostView = UIView
#else
    import FlutterMacOS
    import AppKit
    typealias PipoHDRHostView = NSView
#endif

/// The Flutter surface stays SDR. These transparent Metal layers request EDR
/// only while a registered player region is visible on a capable screen.
@MainActor
final class PipoHDR {
    private let channel: FlutterMethodChannel
    private weak var view: PipoHDRHostView?
    private var layers: [Int: EDRLayer] = [:]
    private var renderer: EDRRenderer?
    private var screenTimer: Timer?
    #if os(macOS)
        weak var textures: FlutterTextureRegistry?
        private var backdrops: [Int: PlayerBackdrop] = [:]
    #endif

    init(_ messenger: FlutterBinaryMessenger, view: PipoHDRHostView) {
        self.view = view
        channel = FlutterMethodChannel(name: "pipo/hdr", binaryMessenger: messenger)
        channel.setMethodCallHandler { [weak self] call, result in
            Task { @MainActor in
                guard let self else {
                    result(nil)
                    return
                }
                self.handle(call, result)
            }
        }
    }

    private var hostLayer: CALayer? { view?.layer }

    private struct Screen {
        let potential: CGFloat
        let current: CGFloat
        let scale: CGFloat

        static let unavailable = Screen(potential: 1, current: 1, scale: 1)
    }

    private var screen: Screen {
        #if os(iOS)
            let phone = UIDevice.current.userInterfaceIdiom == .phone
            if #available(iOS 16, *), let view, let window = view.window,
                let scene = window.windowScene,
                !phone || (!window.isHidden && !view.isHidden),
                scene.activationState == .foregroundActive ||
                    (phone && scene.activationState == .foregroundInactive)
            {
                let display = scene.screen
                return Screen(
                    potential: display.potentialEDRHeadroom,
                    current: display.currentEDRHeadroom, scale: display.scale)
            }
        #else
            if let window = view?.window, window.isVisible, !window.isMiniaturized,
                NSApplication.shared.isActive, let display = window.screen
            {
                return Screen(
                    potential: display.maximumPotentialExtendedDynamicRangeColorComponentValue,
                    current: display.maximumExtendedDynamicRangeColorComponentValue,
                    scale: window.backingScaleFactor)
            }
        #endif
        return .unavailable
    }

    private func handle(_ call: FlutterMethodCall, _ result: @escaping FlutterResult) {
        guard let args = call.arguments as? [String: Any], let id = args["id"] as? Int
        else {
            result(FlutterMethodNotImplemented)
            return
        }
        switch call.method {
        #if os(macOS)
        case "backdrop":
            guard let textures, let backdrop = backdrops[id] ?? PlayerBackdrop(registry: textures)
            else { result(nil); return }
            backdrops[id] = backdrop
            backdrop.update(args, result: result)
            let display = screen
            backdrop.display(hostLayer, potential: display.potential, headroom: display.current)
            syncMonitor()
        #endif
        case "place":
            guard let frame = edrRect(args["frame"]), let view, frame.width * frame.height > 0,
                let hostLayer
            else {
                remove(id)
                result(["potential": false, "enabled": false])
                return
            }
            let capability = screen
            guard capability.potential > 1.001 else {
                remove(id)
                result(["potential": false, "enabled": false])
                return
            }
            if renderer == nil { renderer = EDRRenderer() }
            guard let renderer else {
                result(["potential": false, "enabled": false])
                return
            }
            let layer = layers[id] ?? EDRLayer(renderer: renderer)
            layers[id] = layer
            let mode = args["mode"] as? String
            let isCover = mode == "cover"
            var target = frame
            var flip: CGFloat = 1
            #if os(macOS)
                if !view.isFlipped {
                    target.origin.y = view.bounds.height - frame.maxY
                    flip = -1
                }
            #endif
            target.origin.x += view.bounds.minX
            target.origin.y += view.bounds.minY
            let clip = args["exclude"] as? [[NSNumber]] ?? []
            layer.place(
                target, host: hostLayer, scale: capability.scale, cover: isCover,
                horizontal: args["horizontal"] as? Bool ?? false,
                zoom: CGFloat((args["zoom"] as? NSNumber)?.doubleValue ?? 1),
                fadeTop: CGFloat((args["fadeTop"] as? NSNumber)?.doubleValue ?? 0),
                fadeBottom: CGFloat((args["fadeBottom"] as? NSNumber)?.doubleValue ?? 0),
                exclude: clip.compactMap { edrRect($0) },
                disc: args["disc"] as? [String: NSNumber], flip: flip)
            #if os(iOS)
                if mode == "lyrics", UIDevice.current.userInterfaceIdiom == .phone {
                    layer.setLyricDiscRings(args["discRings"] as? [[NSNumber]])
                }
            #endif
            layer.update(capability.current)
            syncMonitor()
            result(["potential": true, "enabled": capability.current > 1.001])

        case "cover":
            guard let layer = layers[id], let bytes = args["bytes"] as? FlutterStandardTypedData
            else {
                result(false)
                return
            }
            result(layer.setCover(bytes.data, original: args["original"] as? Bool ?? false))

        case "clearCover":
            layers[id]?.clearCover()
            result(nil)

        case "lyrics":
            guard let layer = layers[id] else {
                result(false)
                return
            }
            if args["reset"] as? Bool == true { layer.clearMasks() }
            for upload in args["masks"] as? [[String: Any]] ?? [] {
                if let key = upload["key"] as? Int,
                    let bytes = upload["bytes"] as? FlutterStandardTypedData
                {
                    layer.mask(key, bytes.data)
                }
            }
            layer.setLyrics(args["glyphs"] as? [[String: Any]] ?? [])
            result(true)

        case "remove":
            remove(id)
            result(nil)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    private func syncMonitor() {
        // Lyric focus temporarily detaches both highlight layers. Keep their
        // renderer while the player backdrop is active, but never poll for
        // a retained texture on a covered route.
        #if os(macOS)
            let needed = !layers.isEmpty || backdrops.values.contains { $0.active }
        #else
            let needed = !layers.isEmpty
        #endif
        guard needed else {
            renderer = nil
            screenTimer?.invalidate()
            screenTimer = nil
            return
        }
        guard screenTimer == nil else { return }
        screenTimer = Timer.scheduledTimer(withTimeInterval: 0.25, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.updateScreen() }
        }
    }

    private func updateScreen() {
        let current = screen
        #if os(macOS)
            for backdrop in backdrops.values {
                backdrop.display(hostLayer, potential: current.potential, headroom: current.current)
            }
        #endif
        for layer in layers.values {
            if current.potential <= 1.001 {
                layer.detach()
            } else {
                layer.update(current.current)
            }
        }
    }

    private func remove(_ id: Int) {
        #if os(macOS)
            backdrops.removeValue(forKey: id)?.stop()
        #endif
        layers.removeValue(forKey: id)?.detach()
        syncMonitor()
    }
}

private func edrRect(_ values: Any?) -> CGRect? {
    guard let values = values as? [NSNumber], values.count == 4 else { return nil }
    let coordinates = values.map(\.doubleValue)
    guard coordinates.allSatisfy(\.isFinite), coordinates[2] > 0, coordinates[3] > 0 else { return nil }
    return CGRect(x: coordinates[0], y: coordinates[1], width: coordinates[2], height: coordinates[3])
}

@MainActor
private final class EDRRenderer {
    let device: MTLDevice
    let queue: MTLCommandQueue
    let context: CIContext
    let space: CGColorSpace
    let coverRamp: CIColorKernel
    let coverKernel: CIColorKernel
    let lyricKernel: CIColorKernel
    let edgeMask: CIColorKernel

    init?() {
        guard let device = MTLCreateSystemDefaultDevice(),
            let queue = device.makeCommandQueue(),
            let space = CGColorSpace(name: CGColorSpace.extendedLinearDisplayP3),
            let work = CGColorSpace(name: CGColorSpace.extendedLinearSRGB),
            let coverRamp = CIColorKernel(source: Self.coverRampSource),
            let coverKernel = CIColorKernel(source: Self.coverSource),
            let lyricKernel = CIColorKernel(source: Self.lyricSource),
            let edgeMask = CIColorKernel(source: Self.edgeMaskSource)
        else { return nil }
        self.device = device
        self.queue = queue
        self.space = space
        self.coverRamp = coverRamp
        self.coverKernel = coverKernel
        self.lyricKernel = lyricKernel
        self.edgeMask = edgeMask
        context = CIContext(
            mtlCommandQueue: queue,
            options: [
                .workingColorSpace: work, .outputColorSpace: space,
                .workingFormat: CIFormat.RGBAh.rawValue, .cacheIntermediates: false,
            ])
    }

    private static let coverRampSource = """
        kernel vec4 pipoCoverRamp(__sample pixel) {
            vec4 color = unpremultiply(pixel);
            float lum = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
            float ramp = smoothstep(0.40, 0.91, lum) * color.a;
            return vec4(vec3(ramp), 1.0);
        }
        """

    private static let coverSource = """
        kernel vec4 pipoCover(__sample pixel, __sample ramp, float headroom,
                              float embedded, float width, float height, float horizontal, float disc) {
            vec4 color = unpremultiply(pixel);
            float gain = min(headroom, pow(1.55, clamp(ramp.r, 0.0, 1.0)));
            vec3 enhanced = mix(color.rgb * gain, color.rgb, embedded);
            float maxComponent = max(enhanced.r, max(enhanced.g, enhanced.b));
            if (maxComponent > headroom) {
                enhanced *= headroom / maxComponent;
            }
            vec2 p = destCoord();
            float t = mix(1.0 - p.y / height, p.x / width, horizontal);
            float start = mix(0.60, 0.68, horizontal);
            float bright = mix(0.76, 0.82, horizontal);
            float fade = mix(0.90, 0.94, horizontal);
            float clip = t < bright ? mix(1.0, 0.8784, clamp((t - start) / (bright - start), 0.0, 1.0))
                       : t < fade ? mix(0.8784, 0.2784, (t - bright) / (fade - bright))
                       : mix(0.2784, 0.0, clamp((t - fade) / (1.0 - fade), 0.0, 1.0));
            // Restrict the additional light to the print. The hub, reflective
            // rim and type are drawn by Flutter, above the rotating picture.
            vec2 uv = p / vec2(width, height) - vec2(0.5);
            float radius = length(uv);
            float annulus = smoothstep(0.118, 0.14, radius) * (1.0 - smoothstep(0.48, 0.493, radius));
            float print = 1.0 - smoothstep(0.28, 0.32, abs(uv.y));
            clip = mix(clip, annulus * print * 0.50, disc);
            float originalLight = max(color.r, max(color.g, color.b));
            float coverage = mix(smoothstep(0.0, 0.12, ramp.r), smoothstep(1.0, 1.12, originalLight), embedded);
            float opacity = coverage * clip * color.a;
            return vec4(enhanced * opacity, opacity);
        }
        """

    // iPhone and iPad reuse a line atlas for independently moving syllables.
    // Enforce the glyph's destination inside the kernel as well as its
    // extent, even when Core Image fuses successive source-over operations.
    #if os(iOS)
        static let clipLyricAtlas = UIDevice.current.userInterfaceIdiom == .phone
            || UIDevice.current.userInterfaceIdiom == .pad
    #else
        static let clipLyricAtlas = false
    #endif
    private static let lyricClip = """
        vec2 p = destCoord();
        if (p.x < tile.x || p.y < tile.y || p.x >= tile.z || p.y >= tile.w) {
            return vec4(0.0);
        }
        """

    private static let lyricSource = """
        kernel vec4 pipoLyric(__sample mask, float headroom, float edge, float feather,
                              float rtl, float swept, float emphasis, vec3 tint,
                              float opacity\(clipLyricAtlas ? ", vec4 tile" : "")) {
            \(clipLyricAtlas ? lyricClip : "")
            float direction = mix(1.0, -1.0, rtl);
            float progress = clamp(((destCoord().x - edge) * direction + feather)
                              / max(0.001, feather * 2.0), 0.0, 1.0) * swept;
            float sung = mix(1.30, 1.72, emphasis);
            float peak = sung + 0.08;
            float ratio = mix(sung, peak, smoothstep(0.0, 0.24, progress));
            ratio = mix(ratio, 1.0, smoothstep(0.24, 1.0, progress));
            float alpha = opacity * mask.a * mix(1.0, 1.0 - smoothstep(0.22, 1.0, progress), swept);
            float strength = 0.42 * clamp(progress / 0.24, 0.0, 1.0)
                           + 0.58 * clamp((progress - 0.24) / 0.24, 0.0, 1.0)
                           - 0.58 * clamp((progress - 0.48) / 0.28, 0.0, 1.0)
                           - 0.42 * clamp((progress - 0.76) / 0.24, 0.0, 1.0);
            vec3 ink = mix(vec3(1.0), tint, strength);
            return vec4(ink * min(headroom, ratio) * alpha, alpha);
        }
        """

    #if os(macOS)
    // Keep the EDR overlay on the same two-stage fade as the desktop text.
    private static let edgeMaskSource = """
        kernel vec4 pipoViewport(__sample color, float height, float top, float bottom) {
            float y = destCoord().y;
            float t = clamp((height - y) / max(0.001, top), 0.0, 1.0);
            float b = clamp(y / max(0.001, bottom), 0.0, 1.0);
            float upper = 0.38 * min(t / 0.4, 1.0) + 0.62 * max((t - 0.4) / 0.6, 0.0);
            float lower = 0.45 * min(b / 0.2, 1.0) + 0.55 * max((b - 0.2) / 0.8, 0.0);
            return color * min(upper, lower);
        }
        """
    #else
    // Centered iPhone lyrics use Flutter's 0x61 and 0x73 alpha stops at
    // 2% and 98% of the viewport. iPad keeps its linear edge mask.
    private static let edgeMaskSource = UIDevice.current.userInterfaceIdiom == .phone ? """
        kernel vec4 pipoViewport(__sample color, float height, float top, float bottom) {
            float y = destCoord().y;
            float t = clamp((height - y) / max(0.001, top), 0.0, 1.0);
            float b = clamp(y / max(0.001, bottom), 0.0, 1.0);
            float upper = (97.0 * min(t / 0.4, 1.0) + 158.0 * max((t - 0.4) / 0.6, 0.0)) / 255.0;
            float lower = (115.0 * min(b / 0.2, 1.0) + 140.0 * max((b - 0.2) / 0.8, 0.0)) / 255.0;
            return color * min(upper, lower);
        }
        """ : """
        kernel vec4 pipoViewport(__sample color, float height, float top, float bottom) {
            float y = destCoord().y;
            float edge = min(clamp((height - y) / max(0.001, top), 0.0, 1.0),
                             clamp(y / max(0.001, bottom), 0.0, 1.0));
            return color * edge;
        }
        """
    #endif
}

@MainActor
private final class EDRLayer {
    private let renderer: EDRRenderer
    private let layer = CAMetalLayer()
    private var logical = CGSize.zero
    private var scale: CGFloat = 1
    private var cover = false
    private var discClip: CALayer?
    private var discPlane: CALayer?
    #if os(iOS)
        private var lyricDiscRings: [[NSNumber]]?
    #endif
    private var period: Double = 0
    private var horizontal = false
    private var zoom: CGFloat = 1
    private var fadeTop: CGFloat = 0
    private var fadeBottom: CGFloat = 0
    private var exclude: [CGRect] = []
    private var headroom: CGFloat = 1
    private var dirty = false
    private var inFlight = false
    private var coverImage: CIImage?
    private var authoredHDR = false
    private var masks: [Int: CIImage] = [:]
    private var glyphs: [[String: Any]] = []

    init(renderer: EDRRenderer) {
        self.renderer = renderer
        layer.device = renderer.device
        layer.pixelFormat = .rgba16Float
        layer.colorspace = renderer.space
        layer.framebufferOnly = false
        layer.isOpaque = false
        layer.maximumDrawableCount = 2
        layer.masksToBounds = true
        if #available(macOS 10.15, iOS 16, *) {
            layer.wantsExtendedDynamicRangeContent = true
        }
    }

    func place(
        _ frame: CGRect, host: CALayer, scale: CGFloat, cover: Bool,
        horizontal: Bool, zoom: CGFloat, fadeTop: CGFloat, fadeBottom: CGFloat,
        exclude: [CGRect], disc: [String: NSNumber]?, flip: CGFloat
    ) {
        let newSize = CGSize(
            width: max(1, (frame.width * scale).rounded()),
            height: max(1, (frame.height * scale).rounded()))
        if let disc {
            placeDisc(frame, host: host, pose: disc, flip: flip)
        } else if layer.superlayer !== host {
            host.addSublayer(layer)
            dirty = true
        }
        if layer.drawableSize != newSize || layer.contentsScale != scale {
            layer.contentsScale = scale
            layer.drawableSize = newSize
            dirty = true
        }
        if self.horizontal != horizontal || self.zoom != zoom || self.cover != cover || self.fadeTop != fadeTop
            || self.fadeBottom != fadeBottom || self.exclude != exclude
        {
            dirty = true
        }
        self.logical = frame.size
        self.scale = scale
        self.cover = cover
        self.horizontal = horizontal
        self.zoom = zoom
        self.fadeTop = fadeTop
        self.fadeBottom = fadeBottom
        self.exclude = exclude
        if disc == nil && layer.frame != frame {
            CATransaction.begin()
            CATransaction.setDisableActions(true)
            layer.frame = frame
            CATransaction.commit()
        }
    }

    #if os(iOS)
        func setLyricDiscRings(_ rings: [[NSNumber]]?) {
            let existing = layer.mask as? CAShapeLayer
            if rings == lyricDiscRings,
                rings == nil || (existing?.frame == layer.bounds && existing?.contentsScale == scale)
            { return }

            CATransaction.begin()
            CATransaction.setDisableActions(true)
            defer { CATransaction.commit() }
            guard let rings, rings.count == 2,
                rings.allSatisfy({ $0.count == 6 && $0.allSatisfy { $0.doubleValue.isFinite } })
            else {
                layer.mask = nil
                lyricDiscRings = nil
                return
            }

            // UIKit and Flutter share top-left logical coordinates. Keep the
            // area outside the projected disc and reopen its centre hole.
            let path = CGMutablePath()
            path.addRect(CGRect(origin: .zero, size: layer.bounds.size))
            let unit = CGRect(x: -1, y: -1, width: 2, height: 2)
            for ring in rings {
                let m = ring.map { CGFloat($0.doubleValue) }
                path.addEllipse(in: unit, transform: CGAffineTransform(
                    a: m[0], b: m[1], c: m[2], d: m[3], tx: m[4], ty: m[5]))
            }
            let mask = existing ?? CAShapeLayer()
            mask.frame = layer.bounds
            mask.contentsScale = scale
            mask.fillRule = .evenOdd
            mask.path = path
            if existing == nil { layer.mask = mask }
            lyricDiscRings = rings
        }
    #endif

    // Only the compositing transform moves. Reuse the same EDR texture
    // through the spin instead of uploading a full CD every display frame.
    private func placeDisc(_ frame: CGRect, host: CALayer, pose: [String: NSNumber], flip: CGFloat) {
        func scalar(_ key: String) -> CGFloat { CGFloat(pose[key]?.doubleValue ?? 0) }
        let crop = discClip ?? CALayer()
        let plane = discPlane ?? CALayer()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        if discClip == nil {
            crop.masksToBounds = true
            // Keep the disc above the lyric highlights even when an EDR
            // surface is recreated after a route change or a display switch.
            crop.zPosition = 1
            crop.addSublayer(plane)
            plane.addSublayer(layer)
            discClip = crop
            discPlane = plane
            dirty = true
        }
        if crop.superlayer !== host { host.addSublayer(crop) }
        let height = frame.height * scalar("visible")
        crop.frame = CGRect(x: frame.minX, y: flip > 0 ? frame.minY : frame.maxY - height,
                            width: frame.width, height: height)
        plane.bounds = CGRect(origin: .zero, size: frame.size)
        plane.position = CGPoint(x: frame.width / 2, y: frame.midY - crop.frame.minY)
        // Flutter uses screen coordinates. Convert the same projective plane
        // to the host layer's y direction, including its perspective terms.
        var transform = CATransform3DIdentity
        transform.m11 = scalar("xx")
        transform.m12 = flip * scalar("xy")
        transform.m14 = scalar("xw")
        transform.m21 = flip * scalar("yx")
        transform.m22 = scalar("yy")
        transform.m24 = flip * scalar("yw")
        transform.m41 = scalar("dx")
        transform.m42 = flip * scalar("dy")
        plane.transform = transform
        layer.bounds = plane.bounds
        layer.position = CGPoint(x: frame.width / 2, y: frame.height / 2)
        let angle = flip * scalar("turn") * 2 * CGFloat.pi
        let seconds = pose["seconds"]?.doubleValue ?? 0
        if seconds == 0 || seconds != period || layer.animation(forKey: "spin") == nil {
            layer.removeAnimation(forKey: "spin")
            layer.setAffineTransform(CGAffineTransform(rotationAngle: angle))
            if seconds > 0 {
                let spin = CABasicAnimation(keyPath: "transform.rotation.z")
                spin.fromValue = angle
                spin.toValue = angle + flip * 2 * CGFloat.pi
                spin.duration = seconds
                spin.repeatCount = .infinity
                spin.timingFunction = CAMediaTimingFunction(name: .linear)
                layer.add(spin, forKey: "spin")
            }
            period = seconds
        }
    }

    func detach() {
        discClip?.removeFromSuperlayer()
        layer.removeFromSuperlayer()
        headroom = 1
        dirty = true
    }

    func update(_ value: CGFloat) {
        let peak: CGFloat = cover ? (authoredHDR ? 4 : 1.55) : 1.8
        let limit = value.isFinite ? max(1, min(peak, value)) : 1
        if abs(limit - headroom) > 0.004 || (headroom > 1.001) != (limit > 1.001) {
            headroom = limit
            dirty = true
        }
        draw()
    }

    func clearCover() {
        coverImage = nil
        authoredHDR = false
        dirty = true
        draw()
    }

    func setCover(_ data: Data, original: Bool) -> Bool {
        let options: [CIImageOption: Any] = [.applyOrientationProperty: true]
        var decoded = CIImage(data: data, options: options)
        authoredHDR = false
        if original, #available(macOS 14, iOS 17, *),
            let gain = CIImage(data: data, options: [.auxiliaryHDRGainMap: true]),
            !gain.extent.isEmpty,
            let expanded = CIImage(
                data: data,
                options: [
                    .applyOrientationProperty: true, .expandToHDR: true,
                ])
        {
            decoded = expanded
            authoredHDR = true
        } else if original, #available(macOS 15, iOS 18, *),
            let native = decoded, native.contentHeadroom > 1
        {
            authoredHDR = true
        }
        guard let decoded, !decoded.extent.isEmpty, decoded.extent.width <= 4096,
            decoded.extent.height <= 4096
        else {
            clearCover()
            return false
        }
        coverImage = decoded
        dirty = true
        draw()
        return true
    }

    func mask(_ key: Int, _ bytes: Data) {
        if let image = CIImage(data: bytes), !image.extent.isEmpty,
            image.extent.width <= 4096, image.extent.height <= 2048
        {
            masks[key] = image
        } else if EDRRenderer.clipLyricAtlas {
            masks.removeValue(forKey: key)
        }
    }

    func clearMasks() {
        masks.removeAll()
    }

    func setLyrics(_ rows: [[String: Any]]) {
        glyphs = rows
        dirty = true
        draw()
    }

    private var pixelBounds: CGRect { CGRect(origin: .zero, size: layer.drawableSize) }

    private func pixelRect(_ logicalRect: CGRect) -> CGRect {
        CGRect(
            x: logicalRect.minX * scale,
            y: (logical.height - logicalRect.maxY) * scale,
            width: logicalRect.width * scale, height: logicalRect.height * scale)
    }

    private func position(_ image: CIImage, into rect: CGRect) -> CIImage {
        let extent = image.extent
        return image.transformed(by: CGAffineTransform(translationX: -extent.minX, y: -extent.minY))
            .transformed(
                by: CGAffineTransform(
                    scaleX: rect.width / extent.width,
                    y: rect.height / extent.height)
            )
            .transformed(by: CGAffineTransform(translationX: rect.minX, y: rect.minY))
    }

    private func coverFrame(_ source: CIImage) -> CIImage? {
        let bounds = pixelBounds
        let sourceSize = source.extent.size
        let fit = max(bounds.width / sourceSize.width, bounds.height / sourceSize.height) * zoom
        let width = sourceSize.width * fit
        let height = sourceSize.height * fit
        let aligned = CGRect(
            x: (bounds.width - width) / 2, y: (bounds.height - height) / 2,
            width: width, height: height)
        let placed = position(source, into: aligned)
        let scale = min(0.25, 256 / max(sourceSize.width, sourceSize.height))
        let reduced = source.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        guard let chroma = renderer.coverRamp.apply(extent: reduced.extent, arguments: [reduced])
        else { return nil }
        let ramp = position(chroma, into: aligned)
        return renderer.coverKernel.apply(
            extent: bounds,
            arguments: [
                placed, ramp, headroom, authoredHDR ? 1 : 0,
                bounds.width, bounds.height, horizontal ? 1 : 0, discClip == nil ? 0 : 1,
            ])
    }

    private static let white = CIVector(x: 1, y: 1, z: 1)

    private static func linearTint(_ value: Any?) -> CIVector {
        guard let rgb = value as? [NSNumber], rgb.count == 3 else { return white }
        func linear(_ index: Int) -> CGFloat {
            let v = min(1.0, max(0.0, rgb[index].doubleValue))
            return CGFloat(v <= 0.04045 ? v / 12.92 : pow((v + 0.055) / 1.055, 2.4))
        }
        return CIVector(x: linear(0), y: linear(1), z: linear(2))
    }

    private func lyricFrame() -> CIImage {
        var merged = CIImage(color: .clear).cropped(to: pixelBounds)
        for row in glyphs {
            guard let key = row["key"] as? Int, let source = masks[key],
                let frame = edrRect(row["bounds"])
            else { continue }
            let rect = pixelRect(frame)
            let mask = position(source, into: rect)
            let opacity = (row["opacity"] as? NSNumber)?.doubleValue ?? 1
            func add(
                _ clip: CGRect, edge: CGFloat, feather: CGFloat, rtl: Bool,
                swept: Bool, emphasis: Double, tint: CIVector
            ) {
                let part = pixelRect(clip).intersection(rect).intersection(pixelBounds)
                guard !part.isNull, part.width > 0, part.height > 0 else { return }
                var arguments: [Any] = [
                    EDRRenderer.clipLyricAtlas ? mask.cropped(to: part) : mask,
                    headroom, edge * scale, feather * scale,
                    rtl ? 1 : 0, swept ? 1 : 0, max(0, min(1, emphasis)), tint,
                    max(0, min(1, opacity)),
                ]
                if EDRRenderer.clipLyricAtlas {
                    arguments.append(CIVector(x: part.minX, y: part.minY, z: part.maxX, w: part.maxY))
                }
                guard let result = renderer.lyricKernel.apply(extent: part, arguments: arguments)
                else { return }
                merged = result.composited(over: merged)
            }
            for box in row["completed"] as? [[NSNumber]] ?? [] {
                if let clip = edrRect(box) {
                    add(clip, edge: 0, feather: 0, rtl: false, swept: false, emphasis: 0, tint: Self.white)
                }
            }
            for sweep in row["sweeps"] as? [[String: Any]] ?? [] {
                guard let clip = edrRect(sweep["rect"]),
                    let edge = (sweep["edge"] as? NSNumber)?.doubleValue,
                    let feather = (sweep["feather"] as? NSNumber)?.doubleValue,
                    edge.isFinite, feather.isFinite
                else { continue }
                add(
                    clip, edge: CGFloat(edge), feather: CGFloat(feather),
                    rtl: sweep["rtl"] as? Bool ?? false, swept: true,
                    emphasis: (sweep["emphasis"] as? NSNumber)?.doubleValue ?? 0,
                    tint: Self.linearTint(sweep["tint"]))
            }
        }
        if fadeTop > 0 || fadeBottom > 0 {
            return renderer.edgeMask.apply(
                extent: pixelBounds,
                arguments: [
                    merged, pixelBounds.height, fadeTop * scale, fadeBottom * scale,
                ]) ?? merged
        }
        return merged
    }

    private func draw() {
        guard dirty, !inFlight, layer.superlayer != nil, pixelBounds.width > 0,
            pixelBounds.height > 0
        else { return }
        let frame: CIImage
        if headroom <= 1.001 {
            frame = CIImage(color: .clear).cropped(to: pixelBounds)
        } else if cover, let coverImage, let artwork = coverFrame(coverImage) {
            frame = artwork
        } else if !cover, !glyphs.isEmpty {
            frame = lyricFrame()
        } else {
            frame = CIImage(color: .clear).cropped(to: pixelBounds)
        }
        var output = frame
        for clip in exclude {
            let skip = CIImage(color: .black).cropped(to: pixelRect(clip))
            output = skip.applyingFilter(
                "CIDestinationOutCompositing",
                parameters: [
                    kCIInputBackgroundImageKey: output
                ])
        }
        guard let drawable = layer.nextDrawable(), let buffer = renderer.queue.makeCommandBuffer()
        else { return }
        let destination = CIRenderDestination(mtlTexture: drawable.texture, commandBuffer: buffer)
        destination.colorSpace = renderer.space
        destination.alphaMode = .premultiplied
        destination.isFlipped = true
        destination.isClamped = false
        do {
            _ = try renderer.context.startTask(
                toRender: output, from: pixelBounds,
                to: destination, at: .zero)
        } catch {
            return
        }
        dirty = false
        inFlight = true
        buffer.present(drawable)
        buffer.addCompletedHandler { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                self.inFlight = false
                self.draw()
            }
        }
        buffer.commit()
    }
}
