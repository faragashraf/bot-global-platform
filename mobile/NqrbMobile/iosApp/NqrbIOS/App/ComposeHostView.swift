import Nqrb
import SwiftUI
import UIKit

struct ComposeHostView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        var rootController: UIViewController?
        let controller = IosAppFactoryKt.MainViewController(
            apiBaseUrl: Bundle.main.nqrbApiBaseUrl,
            currentVersion: Bundle.main.nqrbMarketingVersion,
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
            }
        )
        rootController = controller
        return controller
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

private extension Bundle {
    var nqrbApiBaseUrl: String {
        object(forInfoDictionaryKey: "NQRB_API_BASE_URL") as? String ?? "https://api.botglobalservice.com"
    }

    var nqrbMarketingVersion: String {
        object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.2.9"
    }
}
