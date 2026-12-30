// mac/Sources/AnyPhone/Announcer.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import Network

/// Lets a paired phone find this Mac again after its address changed.
@MainActor
final class Announcer {
    private var service: NetService?
    private var code: NetService?
    private var monitor: NWPathMonitor?
    private var network: String?

    func start(id: String, port: Int32) {
        service?.stop()
        // A service name holds at most 63 bytes; the phone compares the beginning of the id.
        let s = NetService(domain: "", type: "_anyphone._tcp.", name: String(id.prefix(32)), port: port)
        s.publish()
        service = s
    }

    /// Only while this Mac shows a pairing code: whoever types it on the phone has to find the Mac that shows it.
    func showsCode(at port: Int?) {
        guard code?.port != port else { return }
        code?.stop()
        // An empty name stands for this Mac's own.
        code = port.map { NetService(domain: "", type: "_anyphone-code._tcp.", name: "", port: Int32($0)) }
        code?.publish()
    }

    /// Calls `changed` when this Mac joins another network or wakes up, so a dead connection is
    /// replaced at once instead of after a silence.
    func watchNetwork(_ changed: @escaping @MainActor () -> Void) {
        guard monitor == nil else { return }
        let m = NWPathMonitor()
        // On a phone's hotspot macOS reports the same network again every few seconds. Starting the
        // link anew each time would interrupt what is on it.
        m.pathUpdateHandler = { [weak self] path in
            let gateways = path.status == .satisfied ? "\(path.gateways)" : nil
            DispatchQueue.main.async { MainActor.assumeIsolated {
                guard let self else { return }
                let now = gateways.map { "\(Self.addresses()) \($0)" }
                defer { self.network = now }
                if now != self.network { changed() }
            } }
        }
        m.start(queue: .main)
        monitor = m
        for n in [NSWorkspace.didWakeNotification, NSWorkspace.screensDidWakeNotification] {
            NSWorkspace.shared.notificationCenter.addObserver(forName: n, object: nil, queue: .main) { _ in
                MainActor.assumeIsolated { changed() }
            }
        }
    }

    /// This Mac's addresses, Wi-Fi and Ethernet first.
    static func addresses() -> [String] {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        var found: [(String, String)] = []
        for i in sequence(first: list, next: { $0?.pointee.ifa_next }) {
            guard let a = i?.pointee, let sa = a.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET),
                  a.ifa_flags & UInt32(IFF_UP) != 0, a.ifa_flags & UInt32(IFF_LOOPBACK) == 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            guard getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
            let address = String(cString: host)
            if !address.hasPrefix("169.254.") { found.append((String(cString: a.ifa_name), address)) }
        }
        return found.sorted { ($0.0.hasPrefix("en") ? 0 : 1, $0.0) < ($1.0.hasPrefix("en") ? 0 : 1, $1.0) }.map(\.1)
    }
}
