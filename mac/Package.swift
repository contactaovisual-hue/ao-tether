// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "AOTether",
    platforms: [.macOS(.v13)],
    targets: [
        .executableTarget(name: "AOTether", path: "Sources/AOTether")
    ]
)
