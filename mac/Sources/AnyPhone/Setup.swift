// mac/Sources/AnyPhone/Setup.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import Foundation
import Observation
import SwiftUI

/// The one-time setup over a cable. What it turns on, Android remembers; only the helper has to be
/// started again after the phone was restarted, which happens by itself when the cable is in.
@MainActor @Observable
final class Setup {
    enum Step: Equatable {
        case cable, turningOn, done, failed(String)
    }

    private(set) var step = Step.cable
    @ObservationIgnored private var isBusy = false

    func begin() { step = .cable }

    func start() {
        step = .turningOn
        run("all") { self.step = $0.map { .failed($0) } ?? .done }
    }

    /// The helper ended, for example because the phone was restarted. Without a cable nothing happens.
    func restartHelper() { run("start") { _ in } }

    /// Android's own tool for cables, wherever it was installed.
    private static var adb: String? {
        ["/opt/homebrew/bin/adb", "/usr/local/bin/adb", NSHomeDirectory() + "/Library/Android/sdk/platform-tools/adb"]
            .first { FileManager.default.isExecutableFile(atPath: $0) }
    }

    /// Says what to do about it, not what the tool calls it.
    nonisolated static func explain(_ said: String) -> String {
        if said.contains("unauthorized") { return "Unlock the phone and allow this Mac there. Then try again." }
        if said.contains("no devices") || said.contains("not found") || said.contains("offline") {
            return "No phone on the cable. Check that USB debugging is on, and that the cable carries data, not only power."
        }
        return said.isEmpty ? "The phone did not answer." : said
    }

    /// `then` gets what went wrong, or nil.
    private func run(_ mode: String, then: @escaping @MainActor (String?) -> Void) {
        guard !isBusy else { return }
        guard let adb = Self.adb else { return then("This Mac needs Android's small tool for cables. In Terminal: brew install android-platform-tools") }
        guard let apk = Model.shared.extras?.apk, !apk.contains("'") else { return then("The phone has to be connected in AnyPhone first.") }
        isBusy = true
        Task.detached {
            let p = Process(), out = Pipe()
            p.executableURL = URL(fileURLWithPath: adb)
            p.arguments = ["-d", "shell", "CLASSPATH='\(apk)' app_process / app.anyphone.Setup \(mode)"]
            (p.standardOutput, p.standardError) = (out, out)
            var said = ""
            do {
                try p.run()
                said = String(decoding: out.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
            } catch { said = error.localizedDescription }
            let problem = said.contains("started") ? nil : Self.explain(said.trimmingCharacters(in: .whitespacesAndNewlines))
            await MainActor.run {
                self.isBusy = false
                then(problem)
            }
        }
    }
}

struct SetupView: View {
    private let model = Model.shared
    private var setup: Setup { model.setup }

    var body: some View {
        VStack(spacing: Space.edge) {
            switch setup.step {
            case .cable: cable
            case .turningOn: Blank("Turning everything on", "arrow.triangle.2.circlepath", "This takes a few seconds.")
            case .done:
                Blank("Everything is on", "checkmark.circle", model.extras?.calls == false ? "This phone's hardware does not hand over the sound of calls, so you keep talking on the phone. Everything else works."
                    : "Calls you answer on this Mac now use its microphone and speakers.")
                button("Done") { Windows.closeSetup() }
            case .failed(let why):
                Blank("That did not work", "exclamationmark.triangle", why)
                button("Try Again") { setup.start() }
            }
        }
        .padding(Space.page)
        .frame(width: 460, height: 460)
        .paper()
    }

    @ViewBuilder private var cable: some View {
        VStack(alignment: .leading, spacing: Space.half) {
            Text("Set Up More").font(.display)
            Text("Talk through this Mac during calls, open phone apps in windows of their own, use them while the phone is locked, and show the screen without being asked each time.")
                .foregroundStyle(Ink.soft)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        VStack(spacing: 0) {
            line(1, "Connect the phone to this Mac with a cable.")
            Hairline()
            line(2, "On the phone, open AnyPhone and tap App windows and call sound. It leads you to USB debugging.")
            Hairline()
            line(3, "Turn it on, and allow this Mac when the phone asks.")
        }
        .padding(.horizontal, Space.inside)
        .background(Ink.module, in: .rect(cornerRadius: 16, style: .continuous))
        Text("This gives AnyPhone every permission in its list on the phone. You can take them back in Android's settings.")
            .font(.label)
            .foregroundStyle(Ink.soft)
            .frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
        Spacer(minLength: 0)
        button("Set Up") { setup.start() }
    }

    private func line(_ n: Int, _ text: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: Space.inside) {
            Text("\(n)").font(.meta).foregroundStyle(Ink.soft)
            Text(text).fixedSize(horizontal: false, vertical: true).frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.vertical, Space.gap)
    }

    private func button(_ title: String, _ act: @escaping () -> Void) -> some View {
        Button(action: act) { Text(title).font(.name).frame(maxWidth: .infinity, minHeight: 36) }.buttonStyle(Press(look: .solid, radius: Space.gap)).keyboardShortcut(.defaultAction)
    }
}
