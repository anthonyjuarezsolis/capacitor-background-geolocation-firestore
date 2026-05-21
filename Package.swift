// swift-tools-version: 5.9
import PackageDescription

// iOS implementation is a fork of @capgo/background-geolocation v8.0.35.
// No Firebase SDK dependency on iOS — the consumer writes to Firestore from JS
// (Capacitor bridge stays alive in iOS background while location updates run).
// Only Android needs FirebaseFirestore native — see android/build.gradle.

let package = Package(
    name: "AjuarezsoCapacitorBackgroundGeolocationFirestore",
    platforms: [.iOS(.v14)],
    products: [
        .library(
            name: "AjuarezsoCapacitorBackgroundGeolocationFirestore",
            targets: ["BackgroundGeolocationFirestorePlugin"]
        ),
    ],
    dependencies: [
        .package(url: "https://github.com/ionic-team/capacitor-swift-pm.git", branch: "main"),
    ],
    targets: [
        .target(
            name: "BackgroundGeolocationFirestorePlugin",
            dependencies: [
                .product(name: "Capacitor", package: "capacitor-swift-pm"),
                .product(name: "Cordova", package: "capacitor-swift-pm"),
            ],
            path: "ios/Sources/BackgroundGeolocationFirestorePlugin"
        ),
    ]
)
