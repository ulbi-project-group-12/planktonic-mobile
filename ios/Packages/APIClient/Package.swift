// swift-tools-version: 6.0
import PackageDescription

// The generated API client. Sources/APIClient/Generated is produced by `npm run gen:mobile`
// (swift-openapi-generator, scripts/gen-mobile.mjs) and never hand-edited. Static product: the app
// links it once and hosted unit tests inherit that linkage. HTTPTypes is declared because the
// generated Client.swift imports it. Exact pins, none younger than 14 days (STACK §15);
// swift-collections is transitive (swift-openapi-urlsession) and pinned here for that rule.
let package = Package(
    name: "APIClient",
    platforms: [.iOS(.v18), .macOS(.v15)],
    products: [
        .library(name: "APIClient", type: .static, targets: ["APIClient"]),
    ],
    dependencies: [
        .package(url: "https://github.com/apple/swift-openapi-runtime", exact: "1.13.4"),
        .package(url: "https://github.com/apple/swift-openapi-urlsession", exact: "1.4.0"),
        .package(url: "https://github.com/apple/swift-http-types", exact: "1.8.0"),
        .package(url: "https://github.com/apple/swift-collections", exact: "1.7.6"),
    ],
    targets: [
        .target(
            name: "APIClient",
            dependencies: [
                .product(name: "OpenAPIRuntime", package: "swift-openapi-runtime"),
                .product(name: "OpenAPIURLSession", package: "swift-openapi-urlsession"),
                .product(name: "HTTPTypes", package: "swift-http-types"),
            ]
        ),
        .testTarget(name: "APIClientTests", dependencies: ["APIClient"]),
    ]
)
