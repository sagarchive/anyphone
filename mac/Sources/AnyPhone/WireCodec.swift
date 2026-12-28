// mac/Sources/AnyPhone/WireCodec.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import Foundation

/// The bytes do not match the contract in crates/core/src/codec.rs.
struct Malformed: Error { let why: String }

struct WireOut {
    private(set) var data = Data()

    mutating func byte(_ v: UInt8) { data.append(v) }
    mutating func raw(_ v: Data) { data.append(v) }

    mutating func number(_ value: UInt64) {
        var v = value
        while v >= 0x80 {
            data.append(UInt8(truncatingIfNeeded: v) | 0x80)
            v >>= 7
        }
        data.append(UInt8(v))
    }
}

struct WireIn {
    private let data: Data
    private var at: Data.Index

    init(_ data: Data) {
        self.data = data
        at = data.startIndex
    }

    var left: Int { data.endIndex - at }

    mutating func byte() throws -> UInt8 {
        guard at < data.endIndex else { throw Malformed(why: "too short") }
        defer { at += 1 }
        return data[at]
    }

    mutating func number() throws -> UInt64 {
        var v: UInt64 = 0
        for shift in stride(from: UInt64(0), to: 64, by: 7) {
            let b = try byte()
            if shift == 63 && b > 1 { break }
            v |= UInt64(b & 0x7f) << shift
            if b < 0x80 { return v }
        }
        throw Malformed(why: "number too long")
    }

    /// Length of a list. Every element takes a byte, so a false length cannot reserve memory.
    mutating func count() throws -> Int {
        let n = try number()
        guard n <= UInt64(left) else { throw Malformed(why: "list too long") }
        return Int(n)
    }

    mutating func bytes(_ n: Int) -> Data {
        defer { at += n }
        return data[at..<at + n]
    }
}

protocol WireField {
    init(_ i: inout WireIn) throws
    func put(_ o: inout WireOut)
}

/// Anything that can be sent. `kind` is 0 for records that only occur inside others.
protocol WireRecord: WireField, Sendable {
    static var kind: UInt8 { get }
}

extension WireRecord {
    func encoded() -> Data {
        var o = WireOut()
        put(&o)
        return o.data
    }
}

extension UInt64: WireField {
    init(_ i: inout WireIn) throws { self = try i.number() }
    func put(_ o: inout WireOut) { o.number(self) }
}

extension WireField where Self: FixedWidthInteger & UnsignedInteger {
    init(_ i: inout WireIn) throws {
        guard let v = Self(exactly: try i.number()) else { throw Malformed(why: "number out of range") }
        self = v
    }
    func put(_ o: inout WireOut) { o.number(UInt64(self)) }
}

extension UInt8: WireField {}
extension UInt16: WireField {}
extension UInt32: WireField {}

extension Int32: WireField {
    init(_ i: inout WireIn) throws {
        let v = try UInt32(&i)
        self = Int32(bitPattern: v >> 1) ^ -Int32(bitPattern: v & 1)
    }
    func put(_ o: inout WireOut) { UInt32(bitPattern: (self << 1) ^ (self >> 31)).put(&o) }
}

extension Bool: WireField {
    init(_ i: inout WireIn) throws {
        let b = try i.byte()
        guard b < 2 else { throw Malformed(why: "not a yes or no") }
        self = b == 1
    }
    func put(_ o: inout WireOut) { o.byte(self ? 1 : 0) }
}

extension Data: WireField {
    init(_ i: inout WireIn) throws {
        let n = try i.count()
        self = Data(i.bytes(n))
    }
    func put(_ o: inout WireOut) {
        o.number(UInt64(count))
        o.raw(self)
    }
}

extension String: WireField {
    init(_ i: inout WireIn) throws {
        guard let s = String(data: try Data(&i), encoding: .utf8) else { throw Malformed(why: "not text") }
        self = s
    }
    func put(_ o: inout WireOut) { Data(utf8).put(&o) }
}

extension Array: WireField where Element: WireField {
    init(_ i: inout WireIn) throws {
        self = []
        for _ in 0..<(try i.count()) { append(try Element(&i)) }
    }
    func put(_ o: inout WireOut) {
        o.number(UInt64(count))
        for e in self { e.put(&o) }
    }
}

/// A field an older sender left out counts as absent.
extension Optional: WireField where Wrapped: WireField {
    init(_ i: inout WireIn) throws {
        self = try i.left > 0 && Bool(&i) ? Wrapped(&i) : nil
    }
    func put(_ o: inout WireOut) {
        (self != nil).put(&o)
        self?.put(&o)
    }
}

extension WireField where Self: RawRepresentable, RawValue == UInt8 {
    init(_ i: inout WireIn) throws {
        guard let v = Self(rawValue: try UInt8(&i)) else { throw Malformed(why: "unknown choice") }
        self = v
    }
    func put(_ o: inout WireOut) { rawValue.put(&o) }
}
