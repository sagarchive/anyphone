// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
// android/test/qr.swift FOLDER: draws codes as the Mac app does, for QrTest. The contents are made up.
import AppKit
import CoreImage.CIFilterBuiltins

let folder = URL(fileURLWithPath: CommandLine.arguments[1])
try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
let letters = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")
for (i, length) in [8, 60, 110, 116, 150, 210, 300].enumerated() {
    var seed = UInt64(i + 1)
    let code = String((0..<length).map { _ in
        seed = seed &* 6364136223846793005 &+ 1442695040888963407
        return letters[Int(seed >> 59)]
    })
    let text = "http://192.168.1.20:47801/#ANYPHONE1:" + code
    let f = CIFilter.qrCodeGenerator()
    f.message = Data(text.utf8)
    f.correctionLevel = "M"
    let o = f.outputImage!.transformed(by: .init(scaleX: 12, y: 12))
    // The white edge the Mac app leaves around it.
    let paper = CIImage(color: .white).cropped(to: o.extent.insetBy(dx: -36, dy: -36))
    let whole = o.composited(over: paper)
    let c = CIContext().createCGImage(whole, from: whole.extent)!
    try NSBitmapImageRep(cgImage: c).representation(using: .png, properties: [:])!.write(to: folder.appending(path: "\(i).png"))
    try text.write(to: folder.appending(path: "\(i).txt"), atomically: true, encoding: .utf8)
}
