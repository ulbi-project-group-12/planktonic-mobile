// swift-tools-version: 6.0
import PackageDescription

// The app's logic that needs no screen (UL-498): build environments, the app version and the
// minimum-version gate, the headers every request carries. It lives in a package so `swift test`
// runs it on the Mac, without a simulator; the App target keeps only the SwiftUI views.
// Exact pins, the same as APIClient's (STACK §15): SwiftPM needs one version of each.
let package = Package(
    name: "AppCore",
    platforms: [.iOS(.v18), .macOS(.v15)],
    products: [
        .library(name: "AppCore", type: .static, targets: ["AppCore"]),
    ],
    dependencies: [
        .package(path: "../APIClient"),
        .package(url: "https://github.com/apple/swift-openapi-runtime", exact: "1.13.4"),
        .package(url: "https://github.com/apple/swift-openapi-urlsession", exact: "1.4.0"),
        .package(url: "https://github.com/apple/swift-http-types", exact: "1.8.0"),
    ],
    targets: [
        .target(
            name: "AppCore",
            dependencies: [
                .product(name: "APIClient", package: "APIClient"),
                .product(name: "OpenAPIRuntime", package: "swift-openapi-runtime"),
                .product(name: "OpenAPIURLSession", package: "swift-openapi-urlsession"),
                .product(name: "HTTPTypes", package: "swift-http-types"),
            ]
        ),
        .testTarget(name: "AppCoreTests", dependencies: ["AppCore"]),
    ]
)
