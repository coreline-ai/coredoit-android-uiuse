// swift icon.swift folder.iconset: the app's logo (the paths of the device app's ic_coredoit_logo.xml) on the grid of macOS
// icons, in every size.
import AppKit

let svg = """
<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64" viewBox="0 0 64 64">
<rect width="64" height="64" rx="14" fill="#FFD400"/>
<path fill="#000000" fill-opacity="0.92" d="M18 32a14 14 0 0 1 14-14h14v10H32a4 4 0 0 0 0 8h14v10H32A14 14 0 0 1 18 32Z"/>
</svg>
"""
let logo = NSImage(data: Data(svg.utf8))!, folder = CommandLine.arguments[1]
for size in [16, 32, 128, 256, 512] {
    for scale in [1, 2] {
        let edge = size * scale
        let bits = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: edge, pixelsHigh: edge, bitsPerSample: 8, samplesPerPixel: 4,
                                    hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: bits)
        let side = CGFloat(edge)
        logo.draw(in: NSRect(x: 0, y: 0, width: side, height: side).insetBy(dx: side * 100 / 1024, dy: side * 100 / 1024))
        try bits.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: "\(folder)/icon_\(size)x\(size)\(scale == 2 ? "@2x" : "").png"))
    }
}
