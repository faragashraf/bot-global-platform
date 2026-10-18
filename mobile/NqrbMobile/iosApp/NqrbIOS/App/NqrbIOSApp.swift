import SwiftUI

@main
struct NqrbIOSApp: App {
    var body: some Scene {
        WindowGroup {
            ComposeHostView()
                .ignoresSafeArea(.keyboard)
        }
    }
}
