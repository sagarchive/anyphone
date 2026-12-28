// mac/Sources/AnyPhone/VirtualDisplay.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit

/// A display that exists only in memory. macOS has no public way to add one; these four classes of
/// CoreGraphics are what display apps use. Everything is looked up at run time, so if a later macOS
/// changes them, this fails with a message instead of taking the app down.
@MainActor
final class VirtualDisplay {
    let id: CGDirectDisplayID
    private let display: AnyObject
    private let width: Int

    private typealias InitMode = @convention(c) (AnyObject, Selector, UInt32, UInt32, Double) -> Unmanaged<AnyObject>?
    private typealias Apply = @convention(c) (AnyObject, Selector, AnyObject) -> Bool

    /// Pixels, and dots per inch as the phone shows them.
    /// `serial`: macOS remembers by it how this display was used.
    init?(name: String, width: Int, height: Int, dpi: Int, fps: Int, serial: Int = 1) {
        guard let describe = NSClassFromString("CGVirtualDisplayDescriptor") as? NSObject.Type,
              let settings = NSClassFromString("CGVirtualDisplaySettings") as? NSObject.Type,
              let mode = NSClassFromString("CGVirtualDisplayMode"), let main = NSClassFromString("CGVirtualDisplay") else { return nil }
        let d = describe.init()
        for (key, value) in [
            ("name", name), ("maxPixelsWide", width), ("maxPixelsHigh", height), ("queue", DispatchQueue.main),
            ("sizeInMillimeters", NSValue(size: NSSize(width: Double(width) / Double(max(dpi, 1)) * 25.4, height: Double(height) / Double(max(dpi, 1)) * 25.4))),
            ("vendorID", 0x4150), ("productID", 0x7068), ("serialNum", serial),
        ] as [(String, Any)] {
            guard d.responds(to: NSSelectorFromString("set\(key.prefix(1).uppercased())\(key.dropFirst()):")) else { continue }
            d.setValue(value, forKey: key)
        }
        // What `init` gives back is ours to release. Kept once too often, the display would stay until the app quits,
        // and macOS would refuse the next one.
        let alloc = NSSelectorFromString("alloc"), start = NSSelectorFromString("initWithDescriptor:"), apply = NSSelectorFromString("applySettings:")
        guard class_respondsToSelector(main, start), class_respondsToSelector(main, apply),
              let empty = (main as AnyObject).perform(alloc)?.takeUnretainedValue(),
              let display = empty.perform(start, with: d)?.takeRetainedValue() else { return nil }
        // Twice the pixels per point, as on every Mac screen of today, and one to one for more room.
        let modes = [(width / 2, height / 2), (width, height)].compactMap { Self.mode(mode, alloc, $0.0, $0.1, fps) }
        let s = settings.init()
        guard !modes.isEmpty, s.responds(to: NSSelectorFromString("setModes:")) else { return nil }
        if s.responds(to: NSSelectorFromString("setHiDPI:")) { s.setValue(1, forKey: "hiDPI") }
        s.setValue(modes, forKey: "modes")
        guard let f = class_getMethodImplementation(main, apply), unsafeBitCast(f, to: Apply.self)(display, apply, s),
              let n = (display.value(forKey: "displayID") as? NSNumber)?.uint32Value, n != 0 else { return nil }
        self.display = display
        id = n
        self.width = width
    }

    private static func mode(_ c: AnyClass, _ alloc: Selector, _ w: Int, _ h: Int, _ fps: Int) -> AnyObject? {
        let start = NSSelectorFromString("initWithWidth:height:refreshRate:")
        guard class_respondsToSelector(c, start), let f = class_getMethodImplementation(c, start), let empty = (c as AnyObject).perform(alloc)?.takeUnretainedValue() else { return nil }
        return unsafeBitCast(f, to: InitMode.self)(empty, start, UInt32(w), UInt32(h), Double(fps))?.takeRetainedValue()
    }

    var modes: [CGDisplayMode] {
        CGDisplayCopyAllDisplayModes(id, [kCGDisplayShowDuplicateLowResolutionModes: true] as CFDictionary) as? [CGDisplayMode] ?? []
    }

    /// Text at one pixel per point would be tiny on a phone. Says whether that is settled; macOS
    /// lists the modes a moment after the display.
    func preferSharp() -> Bool {
        guard let now = CGDisplayCopyDisplayMode(id) else { return false }
        if now.pixelWidth >= now.width * 2 { return true }
        guard let sharp = modes.first(where: { $0.pixelWidth == width && $0.width == width / 2 }) else { return false }
        return CGDisplaySetDisplayMode(id, sharp, nil) == .success
    }

    var isOnline: Bool { CGDisplayIsOnline(id) != 0 }
    var bounds: CGRect { CGDisplayBounds(id) }
}
