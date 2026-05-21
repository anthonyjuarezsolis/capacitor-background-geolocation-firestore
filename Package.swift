// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "CapacitorBackgroundGeolocationFirestore",
    platforms: [.iOS(.v14)],
    products: [
        .library(
            name: "CapacitorBackgroundGeolocationFirestore",
            targets: ["BackgroundGeolocationFirestorePlugin"]
        ),
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", branch: "main"),
        // Firebase iOS SDK — provides FirebaseFirestore for native writes
        .package(url: "https://github.com/firebase/firebase-ios-sdk.git", from: "10.0.0"),
    ],
    targets: [
        .target(
            name: "BackgroundGeolocationFirestorePlugin",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor-swift-pm"),
                .product(name: "Cordova", package: "capacitor-swift-pm"),
                .product(name: "FirebaseFirestore", package: "firebase-ios-sdk"),
                .product(name: "FirebaseAuth", package: "firebase-ios-sdk"),
            ],
            path: "ios/Sources/BackgroundGeolocationFirestorePlugin"
        ),
        .testTarget(
            name: "BackgroundGeolocationFirestorePluginTests",
            dependencies: ["BackgroundGeolocationFirestorePlugin"],
            path: "ios/Tests"
        ),
    ]
)
