// swift-tools-version: 6.0
// OpenFiido: native macOS client for the Fiido T2 e-bike.
// FiidoKit is the protocol/transport/safety core (no SwiftUI); OpenFiido is the app.
import PackageDescription

let package = Package(
    name: "OpenFiido",
    platforms: [.macOS(.v15)],
    products: [
        .library(name: "FiidoKit", targets: ["FiidoKit"]),
        .executable(name: "OpenFiido", targets: ["OpenFiido"]),
    ],
    targets: [
        .target(
            name: "FiidoKit",
            // fiido.json is generated from ../protocol/fiido.yaml by build.sh
            // (`./build.sh protocol`). Never edit it by hand.
            resources: [.copy("Resources/fiido.json")]
        ),
        .executableTarget(name: "OpenFiido", dependencies: ["FiidoKit"]),
        .testTarget(name: "FiidoKitTests", dependencies: ["FiidoKit"]),
    ],
    swiftLanguageModes: [.v6]
)
