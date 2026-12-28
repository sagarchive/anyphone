// mac/Sources/AnyPhone/Alarm.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import AudioToolbox

/// Lets this Mac be found: a sound, also when its volume is down, until someone answers.
@MainActor
final class Alarm {
    static let shared = Alarm()
    private var sound: NSSound?
    private var before: Float32?
    private var end: Task<Void, Never>?
    private(set) var isOn = false

    func set(_ on: Bool) {
        guard on != isOn else { return }
        isOn = on
        if on { start() } else { stop() }
    }

    private func start() {
        before = volume
        volume = max(before ?? 0, 0.7)
        sound = NSSound(named: "Submarine")
        sound?.loops = true
        sound?.play()
        let a = NSAlert()
        a.messageText = "Your phone is looking for this Mac"
        a.addButton(withTitle: "Stop Sound")
        end = Task {
            try? await Task.sleep(for: .seconds(60))
            if !Task.isCancelled { set(false) }
        }
        #if !SELFTEST
        NSApp.activate()
        a.window.level = .floating
        // Not modal for the rest: calls and messages go on meanwhile.
        a.layout()
        a.buttons.first?.target = self
        a.buttons.first?.action = #selector(stopped)
        a.window.center()
        a.window.makeKeyAndOrderFront(nil)
        window = a
        #endif
    }

    private var window: NSAlert?
    @objc private func stopped() { set(false) }

    private func stop() {
        end?.cancel()
        sound?.stop()
        sound = nil
        if let before { volume = before }
        before = nil
        window?.window.orderOut(nil)
        window = nil
    }

    /// Of whatever plays sound now; nil for outputs without a volume.
    private var volume: Float32? {
        get {
            var a = Self.address(kAudioHardwareServiceDeviceProperty_VirtualMainVolume), v = Float32(0), n = UInt32(MemoryLayout<Float32>.size)
            return AudioObjectGetPropertyData(Self.device, &a, 0, nil, &n, &v) == noErr ? v : nil
        }
        set {
            guard var v = newValue else { return }
            var a = Self.address(kAudioHardwareServiceDeviceProperty_VirtualMainVolume)
            AudioObjectSetPropertyData(Self.device, &a, 0, nil, UInt32(MemoryLayout<Float32>.size), &v)
        }
    }

    private static func address(_ what: AudioObjectPropertySelector) -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: what, mScope: kAudioDevicePropertyScopeOutput, mElement: kAudioObjectPropertyElementMain)
    }

    private static var device: AudioDeviceID {
        var a = AudioObjectPropertyAddress(mSelector: kAudioHardwarePropertyDefaultOutputDevice, mScope: kAudioObjectPropertyScopeGlobal, mElement: kAudioObjectPropertyElementMain)
        var d = AudioDeviceID(0), n = UInt32(MemoryLayout<AudioDeviceID>.size)
        AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &a, 0, nil, &n, &d)
        return d
    }
}
