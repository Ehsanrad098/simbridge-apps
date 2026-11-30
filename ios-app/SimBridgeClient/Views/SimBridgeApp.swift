import SwiftUI

@main
struct SimBridgeApp: App {
    @StateObject private var coordinator = BridgeCoordinator()

    var body: some Scene {
        WindowGroup {
            RootTabView()
                .environmentObject(coordinator)
                .environment(\.layoutDirection, .rightToLeft)
                .preferredColorScheme(.dark)
        }
    }
}
