// Makes the pictures and the silent clip the checks look at. The clip shows
// one colour a second, so a screenshot tells which second is on screen.
// Usage: swift scripts/make_test_media.swift   (from the project folder)
import AVFoundation
import AppKit

let colours: [(CGFloat, CGFloat, CGFloat)] = (0..<12).map { i in
    let c = NSColor(colorSpace: .sRGB, hue: CGFloat(i) / 12, saturation: 0.8, brightness: 0.85, alpha: 1)
    return (c.redComponent, c.greenComponent, c.blueComponent)
}
func draw(_ ctx: CGContext, _ w: Int, _ h: Int, _ colour: (CGFloat, CGFloat, CGFloat), _ text: String) {
    ctx.setFillColor(red: colour.0, green: colour.1, blue: colour.2, alpha: 1)
    ctx.fill(CGRect(x: 0, y: 0, width: w, height: h))
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(cgContext: ctx, flipped: false)
    (text as NSString).draw(at: NSPoint(x: 24, y: Double(h) - 100), withAttributes: [.font: NSFont.boldSystemFont(ofSize: 64), .foregroundColor: NSColor.white])
    NSGraphicsContext.restoreGraphicsState()
}
let rgb = CGColorSpace(name: CGColorSpace.sRGB)!
for i in 0..<3 {
    let ctx = CGContext(data: nil, width: 800, height: 800, bitsPerComponent: 8, bytesPerRow: 0, space: rgb, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
    draw(ctx, 800, 800, colours[i * 4], "图片 \(i + 1)")
    let data = NSBitmapImageRep(cgImage: ctx.makeImage()!).representation(using: .jpeg, properties: [.compressionFactor: 0.8])!
    try data.write(to: URL(fileURLWithPath: "probe/src/main/res/raw/pic\(i + 1).jpg"))
    if i == 1 { try data.write(to: URL(fileURLWithPath: "app/src/debug/assets/site/pic.jpg")) }
}
let url = URL(fileURLWithPath: "probe/src/main/res/raw/clip.mp4")
try? FileManager.default.removeItem(at: url)
let (w, h, fps) = (640, 360, 10)
let writer = try AVAssetWriter(outputURL: url, fileType: .mp4)
writer.shouldOptimizeForNetworkUse = true
let input = AVAssetWriterInput(mediaType: .video, outputSettings: [
    AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: w, AVVideoHeightKey: h,
    AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: 200_000, AVVideoMaxKeyFrameIntervalKey: fps, AVVideoProfileLevelKey: AVVideoProfileLevelH264BaselineAutoLevel],
])
let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA, kCVPixelBufferWidthKey as String: w, kCVPixelBufferHeightKey as String: h,
])
writer.add(input)
writer.startWriting()
writer.startSession(atSourceTime: .zero)
for frame in 0..<(12 * fps) {
    while !input.isReadyForMoreMediaData { usleep(2000) }
    var buffer: CVPixelBuffer?
    CVPixelBufferPoolCreatePixelBuffer(nil, adaptor.pixelBufferPool!, &buffer)
    CVPixelBufferLockBaseAddress(buffer!, [])
    let ctx = CGContext(data: CVPixelBufferGetBaseAddress(buffer!), width: w, height: h, bitsPerComponent: 8, bytesPerRow: CVPixelBufferGetBytesPerRow(buffer!), space: rgb,
                        bitmapInfo: CGImageAlphaInfo.noneSkipFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue)!
    draw(ctx, w, h, colours[frame / fps], "\(frame / fps) 秒")
    CVPixelBufferUnlockBaseAddress(buffer!, [])
    adaptor.append(buffer!, withPresentationTime: CMTime(value: CMTimeValue(frame), timescale: CMTimeScale(fps)))
}
input.markAsFinished()
let done = DispatchSemaphore(value: 0)
writer.finishWriting { done.signal() }
done.wait()
try? FileManager.default.removeItem(atPath: "app/src/debug/assets/site/clip.mp4")
try FileManager.default.copyItem(atPath: url.path, toPath: "app/src/debug/assets/site/clip.mp4")
print("ok", writer.status == .completed)
