import SwiftUI

@main
struct NqrbIOSApp: App {
    @UIApplicationDelegateAdaptor(NqrbApplicationDelegate.self) private var appDelegate
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var nativeEnvironment = NqrbNativeEnvironment.shared

    var body: some Scene {
        WindowGroup {
            ComposeHostView(nativeEnvironment: nativeEnvironment)
                .ignoresSafeArea(.container)
                .ignoresSafeArea(.keyboard)
                .preferredColorScheme(nativeEnvironment.preferredColorScheme)
                .onOpenURL(perform: NqrbGoogleCredentialHost.handle)
                .onChange(of: scenePhase) { phase in
                    switch phase {
                    case .active:
                        nativeEnvironment.voip?.foreground()
                        nativeEnvironment.chatHost.setChatForeground(allowed: true)
                        nativeEnvironment.callingHost.sceneBecameActive()
                    case .background:
                        nativeEnvironment.chatHost.setChatForeground(allowed: false)
                        nativeEnvironment.callingHost.sceneEnteredBackground()
                    case .inactive:
                        break // Microphone and Google prompts temporarily make the scene inactive.
                    @unknown default:
                        break
                    }
                }
        }
    }
}

final class NqrbApplicationDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        NqrbNativeEnvironment.shared.startVoipIfEnabled()
        return true
    }
}
