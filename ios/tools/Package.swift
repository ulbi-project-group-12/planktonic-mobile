// swift-tools-version: 6.0
import PackageDescription

// Pins swift-openapi-generator for `npm run gen:mobile` (scripts/gen-mobile.mjs). The Placeholder
// target only exists so SwiftPM accepts a package that has dependencies but no code. Yams is a
// transitive dependency of the generator, pinned here because its newest release is younger than
// 14 days (STACK §15); Package.resolved holds every other transitive pin.
let package = Package(
    name: "mobile-tools",
    platforms: [.macOS(.v14)],
    dependencies: [
        .package(url: "https://github.com/apple/swift-openapi-generator", exact: "1.14.4"),
        .package(url: "https://github.com/jpsim/Yams", exact: "6.2.2"),
    ],
    targets: [
        .target(name: "Placeholder"),
    ]
)
