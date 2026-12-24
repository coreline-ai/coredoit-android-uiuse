// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "Coredoit",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "CoredoitMac"),
        .executableTarget(name: "Coredoit", dependencies: ["CoredoitMac"]),
        .testTarget(name: "CoredoitMacTests", dependencies: ["CoredoitMac"], path: "Tests"),
    ]
)
