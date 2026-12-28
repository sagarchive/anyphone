// mac/Sources/AnyPhone/PairingView.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import CoreImage.CIFilterBuiltins
import SwiftUI

struct PairingView: View {
    private let model = Model.shared
    @State private var copied: String?

    var body: some View {
        VStack(spacing: Space.edge) {
            switch model.pairing {
            case .showing(let code, let page): scan(code, page)
            case .asking(let name, let check): compare(name, check)
            case .idle: finished
            }
        }
        .padding(Space.page)
        .frame(width: 420, height: 564)
        .paper()
        .onDisappear { if case .showing = model.pairing { model.stopPairing() } }
    }

    @ViewBuilder private func scan(_ code: String, _ page: String) -> some View {
        Text("Scan with your phone").font(.display)
        if let q = Self.qr(page) {
            Image(nsImage: q)
                .interpolation(.none)
                .resizable()
                .aspectRatio(1, contentMode: .fit)
                .padding(Space.edge)
                // Dark mode must not invert it: cameras expect dark on light.
                .background(.white, in: .rect(cornerRadius: 16, style: .continuous))
                .frame(maxHeight: .infinity)
                .accessibilityLabel("Pairing code")
        }
        Text("With AnyPhone on the phone, tap Scan code there. Without it, use the camera: the page that opens has the app. Both need the same Wi-Fi.")
            .multilineTextAlignment(.center)
            .foregroundStyle(Ink.soft)
            .fixedSize(horizontal: false, vertical: true)
        Button {
            model.clipboard.copy(ClipItem(text: code, image: nil, fromPhone: true))
            copied = code
        } label: { Text(copied == code ? "Copied. Send It to Your Phone" : "Copy Code Instead").font(.name).frame(maxWidth: .infinity, minHeight: 36) }.buttonStyle(Press(look: .quiet, radius: Space.gap))
            // The engine closes a code after five minutes. Show a fresh one before that.
            .task(id: code) {
                try? await Task.sleep(for: .seconds(270))
                if !Task.isCancelled, case .showing(code, _) = model.pairing { model.startPairing() }
            }
    }

    @ViewBuilder private func compare(_ name: String, _ check: String) -> some View {
        VStack(spacing: Space.edge) {
            Text("Does \(name) show this number?").font(.display).multilineTextAlignment(.center)
            Readout(text: "\(check.prefix(3)) \(check.suffix(3))", size: 64).textSelection(.enabled)
            Text("The same number on both screens means nobody is in between.").foregroundStyle(Ink.soft).multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        HStack(spacing: Space.gap) {
            Button { model.answerPairing(false); model.startPairing() } label: { Text("Don't Allow").font(.name).frame(maxWidth: .infinity, minHeight: 36) }.buttonStyle(Press(look: .quiet, radius: Space.gap))
            Button { model.answerPairing(true) } label: { Text("Allow").font(.name).frame(maxWidth: .infinity, minHeight: 36) }.buttonStyle(Press(look: .solid, radius: Space.gap)).keyboardShortcut(.defaultAction)
        }
    }

    @ViewBuilder private var finished: some View {
        let done = model.isConnected ? model.phone : nil
        Blank(done.map { "\($0.name) is connected" } ?? "Connecting", done == nil ? "arrow.triangle.2.circlepath" : "checkmark.circle", done == nil ? model.problem ?? "This takes a few seconds." : "On the phone, choose what this Mac may use.")
        if done == nil {
            Button { model.startPairing() } label: { Text("Show New Code").font(.name).frame(maxWidth: .infinity, minHeight: 36) }.buttonStyle(Press(look: .quiet, radius: Space.gap))
        } else {
            Button { Windows.closePairing(); Windows.show(.phone) } label: { Text("Done").font(.name).frame(maxWidth: .infinity, minHeight: 36) }.buttonStyle(Press(look: .solid, radius: Space.gap)).keyboardShortcut(.defaultAction)
        }
    }

    static func qr(_ text: String) -> NSImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(text.utf8)
        f.correctionLevel = "M"
        // One picture point per code point would be blurred when enlarged.
        guard let o = f.outputImage?.transformed(by: .init(scaleX: 12, y: 12)), let c = CIContext().createCGImage(o, from: o.extent) else { return nil }
        return NSImage(cgImage: c, size: o.extent.size)
    }
}
