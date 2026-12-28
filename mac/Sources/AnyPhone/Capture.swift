// mac/Sources/AnyPhone/Capture.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit

/// Photos, scans and drawings made on the phone for whatever is being written on this Mac. Offered
/// in every app that takes pictures: in its Services menu, also with a right click.
@MainActor
final class Capture: NSObject {
    static let shared = Capture()
    private static let kinds: [NSPasteboard.PasteboardType] = [.tiff, .png]

    func start() {
        NSApp.servicesProvider = self
        NSUpdateDynamicServices()
    }

    /// Asks the phone; nil if it was cancelled there.
    func ask(_ kind: WireCaptureKind, picture: Data? = nil, then: @escaping (NSImage?) -> Void) {
        Model.shared.ask { WireCaptureWanted(request: $0, kind: kind, picture: picture) } then: { r in
            guard let d = (r as? WireCaptured)?.picture else { return then(nil) }
            Task {
                // Without a sheet in it, the photo is still better than nothing.
                let page = await Task.detached(priority: .userInitiated) { () -> Still.Page? in
                    guard let whole = Still.read(d) else { return nil }
                    return Still.Page(image: (kind == .scan ? Still.page(in: whole) : nil) ?? whole)
                }.value
                then(page.map { NSImage(cgImage: $0.image, size: .zero) })
            }
        }
    }

    /// From the panel: the picture waits on the clipboard.
    func toClipboard(_ kind: WireCaptureKind) {
        ask(kind) { i in
            guard let i else { return }
            NSPasteboard.general.clearContents()
            NSPasteboard.general.writeObjects([i])
            Notifier.shared.say(kind == .scan ? "Scan copied" : kind == .photo ? "Photo copied" : "Sketch copied", "Paste it where you need it.")
        }
    }

    // MARK: - Services. The names are in Info.plist.

    @objc func takePhoto(_ p: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) { serve(.photo, p, error) }
    @objc func scanPage(_ p: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) { serve(.scan, p, error) }
    @objc func addSketch(_ p: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) { serve(.sketch, p, error) }

    @objc func markUp(_ p: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) {
        guard let i = NSImage(pasteboard: p), let t = i.tiffRepresentation, let png = NSBitmapImageRep(data: t)?.representation(using: .png, properties: [:]) else {
            error.pointee = "There is no picture to draw on."
            return
        }
        serve(.markup, p, error, picture: png)
    }

    /// The other app waits for the return of this call, so wait here while everything else goes on.
    private func serve(_ kind: WireCaptureKind, _ p: NSPasteboard, _ error: AutoreleasingUnsafeMutablePointer<NSString>, picture: Data? = nil) {
        guard Model.shared.isConnected else {
            error.pointee = "The phone is not connected to AnyPhone."
            return
        }
        var answer: NSImage??
        ask(kind, picture: picture) { answer = .some($0) }
        let end = Date.now.addingTimeInterval(170)
        while answer == nil, Date.now < end, Model.shared.isConnected { RunLoop.main.run(mode: .default, before: .now.addingTimeInterval(0.1)) }
        guard let i = answer ?? nil else { return }
        p.declareTypes(Self.kinds, owner: nil)
        if let t = i.tiffRepresentation {
            p.setData(t, forType: .tiff)
            p.setData(NSBitmapImageRep(data: t)?.representation(using: .png, properties: [:]), forType: .png)
        }
    }
}
