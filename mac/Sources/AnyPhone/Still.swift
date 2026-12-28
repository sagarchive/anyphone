// mac/Sources/AnyPhone/Still.swift
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
import AppKit
import CoreImage
import CoreImage.CIFilterBuiltins
import Vision

/// One picture out of a live window, or the sheet of paper in it, ready to be pasted into any app.
enum Still {
    enum Kind { case photo, scan }

    /// A picture that several threads may read, because nobody changes it any more.
    private struct Fixed: @unchecked Sendable { let image: CIImage }

    /// `turn`: how far the phone was turned, clockwise.
    static func take(_ picture: CVPixelBuffer, turn: CGFloat, _ kind: Kind) async -> CGImage? {
        let source = Fixed(image: CIImage(cvPixelBuffer: picture).transformed(by: CGAffineTransform(rotationAngle: -turn * .pi / 180)))
        return await Task.detached(priority: .userInitiated) {
            // Copied first: the decoder paints its next pictures into the same memory.
            guard let whole = render(source.image) else { return nil }
            return kind == .photo ? whole : page(in: whole)
        }.value
    }

    /// A finished picture on its way between threads.
    struct Page: @unchecked Sendable { let image: CGImage }

    /// Upright, however the phone was held.
    static func read(_ d: Data) -> CGImage? {
        CIImage(data: d, options: [.applyOrientationProperty: true]).flatMap(render)
    }

    private static func render(_ i: CIImage) -> CGImage? { CIContext().createCGImage(i, from: i.extent.integral) }

    /// Finds the paper and makes it flat, as if seen from straight above.
    static func page(in image: CGImage) -> CGImage? {
        guard let r = corners(image) else { return nil }
        let w = CGFloat(image.width), h = CGFloat(image.height)
        func point(_ p: CGPoint) -> CGPoint { CGPoint(x: p.x * w, y: p.y * h) }
        let f = CIFilter.perspectiveCorrection()
        f.inputImage = CIImage(cgImage: image)
        f.topLeft = point(r.topLeft)
        f.topRight = point(r.topRight)
        f.bottomLeft = point(r.bottomLeft)
        f.bottomRight = point(r.bottomRight)
        return f.outputImage.flatMap(render)
    }

    private static func corners(_ image: CGImage) -> VNRectangleObservation? {
        // The first was made for paper, but cannot run on every Mac.
        let paper = VNDetectDocumentSegmentationRequest()
        if (try? VNImageRequestHandler(cgImage: image).perform([paper])) != nil, let r = paper.results?.first, r.confidence > 0.5 { return r }
        let shapes = VNDetectRectanglesRequest()
        shapes.minimumSize = 0.2
        shapes.minimumAspectRatio = 0.3
        try? VNImageRequestHandler(cgImage: image).perform([shapes])
        return shapes.results?.first
    }
}
