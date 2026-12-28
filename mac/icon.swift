// mac/icon.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
// Draws the app icon: a laptop in one line, and the phone that belongs to it. swift icon.swift OUTPUT.iconset
import AppKit

let folder = URL(filePath: CommandLine.arguments[1])
try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)

func draw(_ px: Int) -> Data {
    let b = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: b)
    let t = NSAffineTransform()
    t.scale(by: CGFloat(px) / 1024)
    t.concat()
    NSColor(srgbRed: 0.071, green: 0.067, blue: 0.059, alpha: 1).setFill()
    NSBezierPath(roundedRect: NSRect(x: 100, y: 100, width: 824, height: 824), xRadius: 186, yRadius: 186).fill()
    let white = NSColor(srgbRed: 0.961, green: 0.953, blue: 0.933, alpha: 1)
    white.setStroke()
    white.setFill()
    // The numbers are the ones of ic_front.xml. Thin lines vanish in the smallest sizes.
    let line: CGFloat = px <= 32 ? 68 : 48
    let screen = NSBezierPath()
    screen.move(to: NSPoint(x: 724, y: 648))
    screen.appendArc(from: NSPoint(x: 724, y: 708), to: NSPoint(x: 664, y: 708), radius: 44)
    screen.appendArc(from: NSPoint(x: 268, y: 708), to: NSPoint(x: 268, y: 648), radius: 44)
    screen.appendArc(from: NSPoint(x: 268, y: 412), to: NSPoint(x: 328, y: 412), radius: 44)
    screen.line(to: NSPoint(x: 608, y: 412))
    screen.lineWidth = line
    screen.stroke()
    NSBezierPath(roundedRect: NSRect(x: 188, y: 292, width: 420, height: line), xRadius: 22, yRadius: 22).fill()
    NSBezierPath(roundedRect: NSRect(x: 648, y: 292, width: 188, height: 316), xRadius: 44, yRadius: 44).fill()
    return b.representation(using: .png, properties: [:])!
}

for size in [16, 32, 128, 256, 512] {
    try draw(size).write(to: folder.appending(path: "icon_\(size)x\(size).png"))
    try draw(size * 2).write(to: folder.appending(path: "icon_\(size)x\(size)@2x.png"))
}
