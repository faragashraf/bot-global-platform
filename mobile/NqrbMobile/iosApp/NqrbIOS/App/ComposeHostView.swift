import Nqrb
import SwiftUI
import UIKit

final class NqrbNativeEnvironment: ObservableObject {
    static let shared = NqrbNativeEnvironment()
    @Published private(set) var preferredColorScheme: ColorScheme?

    func updateAppearancePreference(_ preference: String) {
        let next: ColorScheme?
        switch preference {
        case "Light": next = .light
        case "Dark": next = .dark
        default: next = nil
        }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.preferredColorScheme != next else { return }
            self.preferredColorScheme = next
        }
    }

    let googleCredentialHost = NqrbGoogleCredentialHost()
    let secureSessionStore = NqrbKeychainSessionStore()
    let callingHost = NqrbNativeCallingHost()
    lazy var chatHost = NqrbNativeChatHost()
    private(set) var voip: NqrbVoipCoordinator?
    func startVoipIfEnabled() {
        guard voip == nil, Bundle.main.object(forInfoDictionaryKey: "NqrbVoipEnabled") as? Bool == true,
              Bundle.main.bundleIdentifier == "com.botglobal.nqrb.local",
              let url = URL(string: Bundle.main.nqrbApiBaseUrl) else { return }
        callingHost.sceneEnteredBackground()
        voip = NqrbVoipCoordinator(callingHost: callingHost, baseURL: url) { [unowned self] events in
            NqrbIosProcessCore(apiBaseUrl: Bundle.main.nqrbApiBaseUrl, secureSessionStore: secureSessionStore,
                callingHost: callingHost, googleCredentialHost: googleCredentialHost, headless: true, voipEvents: events)
        }
    }
}

struct ComposeHostView: UIViewControllerRepresentable {
    @ObservedObject var nativeEnvironment: NqrbNativeEnvironment

    func makeCoordinator() -> Coordinator {
        Coordinator(nativeEnvironment: nativeEnvironment)
    }

    func makeUIViewController(context: Context) -> UIViewController {
        var rootController: UIViewController?
        let controller = IosAppFactoryKt.MainViewController(
            apiBaseUrl: Bundle.main.nqrbApiBaseUrl,
            currentVersion: Bundle.main.nqrbMarketingVersion,
            googleCredentialHost: context.coordinator.googleCredentialHost,
            secureSessionStore: context.coordinator.secureSessionStore,
            callingHost: context.coordinator.callingHost,
            chatHost: context.coordinator.chatHost,
            processCore: nativeEnvironment.voip?.attachCore(),
            onShareInvite: { message in
                DispatchQueue.main.async {
                    guard let rootController else { return }
                    let activity = UIActivityViewController(activityItems: [message], applicationActivities: nil)
                    rootController.present(activity, animated: true)
                }
                return true
            },
            onOpenNotificationSettings: {
                DispatchQueue.main.async {
                    guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
                    UIApplication.shared.open(url)
                }
            },
            onOpenStoreDestination: { destination in
                DispatchQueue.main.async {
                    guard let url = URL(string: destination) else { return }
                    UIApplication.shared.open(url)
                }
            },
            onAppearancePreferenceChanged: { [weak environment = nativeEnvironment] preference in
                environment?.updateAppearancePreference(preference)
            }
        )
        rootController = controller
        context.coordinator.googleCredentialHost.presentationController = controller
        return controller
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}

    final class Coordinator {
        let googleCredentialHost: NqrbGoogleCredentialHost
        let secureSessionStore: NqrbKeychainSessionStore
        let callingHost: NqrbNativeCallingHost
        let chatHost: NqrbNativeChatHost

        init(nativeEnvironment: NqrbNativeEnvironment) {
            googleCredentialHost = nativeEnvironment.googleCredentialHost
            secureSessionStore = nativeEnvironment.secureSessionStore
            callingHost = nativeEnvironment.callingHost
            chatHost = nativeEnvironment.chatHost
        }
    }
}

private extension Bundle {
    var nqrbApiBaseUrl: String {
        object(forInfoDictionaryKey: "NQRB_API_BASE_URL") as? String ?? "https://api.botglobalservice.com"
    }

    var nqrbMarketingVersion: String {
        object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.2.9"
    }
}
