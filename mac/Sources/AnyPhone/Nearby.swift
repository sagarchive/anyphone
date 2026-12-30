// mac/Sources/AnyPhone/Nearby.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import CoreBluetooth
import CoreWLAN
import CryptoKit
import Observation
import OSLog

/// Without a Wi-Fi both can use: finds the phone over Bluetooth and joins the small network it opens.
/// The phone's side, `Nearby.java`, says what is read and written. Only ever on request, because the Mac
/// has no internet meanwhile.
@MainActor @Observable
final class Nearby: NSObject {
    enum State: Equatable { case off, busy(String), on }

    private(set) var state = State.off
    /// Phones that said they can be found this way.
    private var ready = Set(UserDefaults.standard.stringArray(forKey: "nearbyReady") ?? [])

    @ObservationIgnored private var central: CBCentralManager?
    @ObservationIgnored private var peer: CBPeripheral?
    @ObservationIgnored private var item: CBCharacteristic?
    /// The network is known; Bluetooth only carries this Mac's address from now on.
    @ObservationIgnored private var isJoining = false
    @ObservationIgnored private var key: SymmetricKey?
    @ObservationIgnored private var target: UInt8 = 0
    @ObservationIgnored private var limit: Task<Void, Never>?
    @ObservationIgnored private var work: Task<Void, Never>?

    private static let log = Logger(subsystem: "app.anyphone.mac", category: "nearby")
    private static let service = CBUUID(string: "7A1C0001-5B7E-4A53-9D0E-2F6A3C9B1E55")
    /// The network joined last, until it is forgotten again.
    private static let joined = "nearbyNetwork"

    /// 2.4 GHz: shared with the neighbours, with Bluetooth, and far from the channels AirDrop uses.
    static var isSlow: Bool { CWWiFiClient.shared().interface()?.wlanChannel()?.channelBand == .band2GHz }

    func canReach(_ p: Phone) -> Bool { ready.contains(p.id) && Self.savedKey(p.id) != nil }

    // MARK: - While connected

    /// The phone gets the key over the encrypted link, so no stranger can make it open a network.
    func connected(_ p: Phone) {
        let key = Self.savedKey(p.id) ?? SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        UserDefaults.standard.set(key, forKey: "nearbyKey." + p.id)
        Model.shared.send(WireNearby(key: key, open: state != .off), to: p.number)
    }

    /// The window opens: a phone that left without a word is noticed by its missing answer.
    func look() {
        guard let p = Model.shared.phone, p.link == .connected else { return }
        connected(p)
    }

    func take(_ s: WireNearbyState, from p: Phone) {
        if s.on { ready.insert(p.id) } else { ready.remove(p.id) }
        UserDefaults.standard.set(Array(ready), forKey: "nearbyReady")
    }

    func forget(_ p: Phone) {
        ready.remove(p.id)
        UserDefaults.standard.set(Array(ready), forKey: "nearbyReady")
        UserDefaults.standard.removeObject(forKey: "nearbyKey." + p.id)
    }

    private static func savedKey(_ id: String) -> Data? { UserDefaults.standard.data(forKey: "nearbyKey." + id) }

    // MARK: - Finding it

    func start(_ phone: Phone? = nil) {
        guard state == .off, let p = phone ?? Model.shared.phone, let k = Self.savedKey(p.id) else { return }
        guard CWWiFiClient.shared().interface()?.powerOn() == true else { return fail("Turn on Wi-Fi on this Mac, then try again.") }
        key = SymmetricKey(data: k)
        target = p.number
        Model.shared.problem = nil
        state = .busy("Looking for the phone")
        wait(30, "The phone was not found. Keep it close, with Bluetooth on.")
        if let central { centralManagerDidUpdateState(central) } else { central = CBCentralManager(delegate: self, queue: .main) }
    }

    private func wait(_ seconds: Int, _ why: String) {
        limit?.cancel()
        limit = Task { [weak self] in
            try? await Task.sleep(for: .seconds(seconds))
            if !Task.isCancelled { self?.fail(why) }
        }
    }

    private func fail(_ why: String) {
        Model.shared.problem = why
        stop()
    }

    private func hangUp() {
        limit?.cancel()
        central?.stopScan()
        let was = peer
        (peer, item, isJoining) = (nil, nil, false)
        if let was { central?.cancelPeripheralConnection(was) }
    }

    private func read(_ d: Data, _ c: CBCharacteristic) {
        guard let peer, let key else { return }
        let rest = d.dropFirst()
        switch d.first {
        case 0:
            let m = HMAC<SHA256>.authenticationCode(for: Data("open".utf8) + rest, using: key)
            peer.writeValue(Data(m).prefix(16), for: c, type: .withResponse)
        case 1: DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in self?.peer?.readValue(for: c) }
        case 2:
            guard let box = try? AES.GCM.SealedBox(combined: Data(rest)), let open = try? AES.GCM.open(box, using: key) else { return fail("The phone answered with another key. Connect both to the same Wi-Fi once.") }
            let all = String(decoding: open, as: UTF8.self).components(separatedBy: "\n")
            guard all.count >= 3 else { return fail("The phone's answer was incomplete.") }
            limit?.cancel()
            isJoining = true
            join(all[0], all[1], Array(all.dropFirst(2)))
        default: fail("The phone could not open its network. If its hotspot is on, choose that in this Mac's Wi-Fi menu.")
        }
    }

    // MARK: - Its network

    private func join(_ name: String, _ password: String, _ at: [String]) {
        state = .busy("Joining the phone")
        let device = CWWiFiClient.shared().interface()?.interfaceName ?? "en0"
        UserDefaults.standard.set(name, forKey: Self.joined)
        work = Task { [weak self] in
            // CoreWLAN would want to know this Mac's location. The password is good for this one time only.
            var said = ""
            // A network this young is easily missed by the first search.
            for i in 1...4 {
                said = await Self.networksetup("-setairportnetwork", device, name, password)
                if said.isEmpty || Task.isCancelled { break }
                Self.log.info("joining, try \(i): \(said.replacingOccurrences(of: password, with: "*"), privacy: .public)")
                try? await Task.sleep(for: .milliseconds(500))
            }
            guard let self, !Task.isCancelled else { return }
            guard said.isEmpty else { return self.fail("This Mac could not join the phone's network. Try again.") }
            self.state = .busy("Connecting")
            for _ in 0..<30 {
                if Model.shared.isConnected, self.address(at) != nil { break }
                if let mine = self.address(at) {
                    self.tell(mine)
                    // Quicker where Bluetooth has gone, and the phone still listens where it did.
                    Model.shared.send(WireAddresses(addrs: at.map { "\($0):1" }), to: target)
                }
                try? await Task.sleep(for: .milliseconds(700))
                if Task.isCancelled { return }
            }
            guard Model.shared.isConnected else { return self.fail("The phone's network is there, but AnyPhone on the phone did not answer.") }
            self.hangUp()
            self.state = .on
            // Never leave the Mac in a network that leads nowhere.
            var gone = 0
            while !Task.isCancelled, gone < 30 {
                try? await Task.sleep(for: .seconds(1))
                gone = Model.shared.isConnected ? 0 : gone + 1
            }
            if !Task.isCancelled { self.stop() }
        }
    }

    private func tell(_ mine: String) {
        guard let peer, let item, let key, peer.state == .connected,
              let sealed = try? AES.GCM.seal(Data("\(mine):\(Model.shared.port)".utf8), using: key).combined else { return }
        peer.writeValue(sealed, for: item, type: .withResponse)
    }

    /// This Mac's address in the phone's network, once it has one.
    private func address(_ at: [String]) -> String? {
        func net(_ a: String) -> String { a.split(separator: ".").prefix(3).joined(separator: ".") }
        let theirs = Set(at.map(net))
        return Announcer.addresses().first { theirs.contains(net($0)) }
    }

    /// Back to the Wi-Fi this Mac knows.
    func stop() {
        guard state != .off else { return }
        hangUp()
        work?.cancel()
        if Model.shared.isConnected, let p = Model.shared.phone, let k = Self.savedKey(p.id) { Model.shared.send(WireNearby(key: k, open: false), to: p.number) }
        state = .off
        // The message needs a moment to leave.
        Task {
            try? await Task.sleep(for: .milliseconds(300))
            await Self.leave()
        }
    }

    /// Also at the start, should the app have ended in the middle of it.
    static func leave() async {
        guard let name = UserDefaults.standard.string(forKey: joined) else { return }
        UserDefaults.standard.removeObject(forKey: joined)
        let device = CWWiFiClient.shared().interface()?.interfaceName ?? "en0"
        _ = await networksetup("-removepreferredwirelessnetwork", device, name)
        // Only a fresh start makes macOS choose among the networks it knows.
        _ = await networksetup("-setairportpower", device, "off")
        _ = await networksetup("-setairportpower", device, "on")
    }

    /// Without waiting for anything: the app is about to end.
    func quit() {
        guard UserDefaults.standard.string(forKey: Self.joined) != nil else { return }
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            await Self.leave()
            done.signal()
        }
        _ = done.wait(timeout: .now() + 4)
    }

    /// What it says; nothing when all went well.
    private nonisolated static func networksetup(_ arguments: String...) async -> String {
        await withCheckedContinuation { then in
            DispatchQueue.global().async {
                let p = Process(), o = Pipe()
                p.executableURL = URL(filePath: "/usr/sbin/networksetup")
                p.arguments = arguments
                (p.standardOutput, p.standardError) = (o, o)
                do { try p.run() } catch { return then.resume(returning: error.localizedDescription) }
                let d = o.fileHandleForReading.readDataToEndOfFile()
                p.waitUntilExit()
                then.resume(returning: String(decoding: d, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines))
            }
        }
    }
}

extension Nearby: @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ m: CBCentralManager) {
        guard case .busy = state, peer == nil else { return }
        switch m.state {
        case .poweredOn: m.scanForPeripherals(withServices: [Self.service])
        case .poweredOff: fail("Turn on Bluetooth on this Mac, then try again.")
        case .unauthorized: fail("Allow AnyPhone in System Settings, Privacy & Security, Bluetooth. Then try again.")
        case .unsupported: fail("This Mac has no Bluetooth that can do this.")
        default: break
        }
    }

    func centralManager(_ m: CBCentralManager, didDiscover p: CBPeripheral, advertisementData: [String: Any], rssi: NSNumber) {
        guard peer == nil, case .busy = state else { return }
        peer = p
        p.delegate = self
        m.stopScan()
        m.connect(p)
        state = .busy("Asking the phone")
    }

    func centralManager(_ m: CBCentralManager, didConnect p: CBPeripheral) { p.discoverServices([Self.service]) }

    func centralManager(_ m: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) { again(p) }

    func centralManager(_ m: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) { again(p) }

    /// Lost before it answered: look again until the time is up.
    private func again(_ p: CBPeripheral) {
        guard p == peer else { return }
        item = nil
        if isJoining { return central?.connect(p) ?? () }
        peer = nil
        if case .busy = state { central?.scanForPeripherals(withServices: [Self.service]) }
    }

    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        p.services?.first { $0.uuid == Self.service }.map { p.discoverCharacteristics(nil, for: $0) }
    }

    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor s: CBService, error: Error?) {
        item = s.characteristics?.first
        if !isJoining, let item { p.readValue(for: item) }
    }

    func peripheral(_ p: CBPeripheral, didWriteValueFor c: CBCharacteristic, error: Error?) {
        guard !isJoining else { return }
        // The phone needs a moment to look at the proof.
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) { [weak self] in self?.peer?.readValue(for: c) }
    }

    func peripheral(_ p: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
        if p == peer, !isJoining, let d = c.value { read(d, c) }
    }
}
