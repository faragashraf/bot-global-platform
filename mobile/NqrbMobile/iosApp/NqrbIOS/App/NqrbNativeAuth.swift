import Foundation
import GoogleSignIn
import Nqrb
import Security
import UIKit

final class NqrbGoogleCredentialHost: NSObject, NqrbIosGoogleCredentialHost {
    weak var presentationController: UIViewController?

    func acquireGoogleCredential(
        completion: @escaping (NqrbIosGoogleCredentialResult) -> Void
    ) {
        DispatchQueue.main.async { [weak self] in
            guard let self else {
                completion(NqrbIosGoogleCredentialResult(status: .unavailable, idToken: nil))
                return
            }
            self.beginSignIn(completion: completion)
        }
    }

    private func beginSignIn(
        completion: @escaping (NqrbIosGoogleCredentialResult) -> Void
    ) {
        guard
            let configuration = Bundle.main.nqrbGoogleConfiguration,
            let presentationController = presentationController?.nqrbTopmostController,
            presentationController.viewIfLoaded?.window != nil
        else {
            let status: NqrbIosGoogleCredentialStatus = Bundle.main.nqrbGoogleConfiguration == nil
                ? .configurationmissing
                : .unavailable
            completion(NqrbIosGoogleCredentialResult(status: status, idToken: nil))
            return
        }

        GIDSignIn.sharedInstance.configuration = GIDConfiguration(
            clientID: configuration.clientID,
            serverClientID: configuration.serverClientID
        )
        GIDSignIn.sharedInstance.signIn(withPresenting: presentationController) { result, error in
            if let error = error as NSError? {
                let status: NqrbIosGoogleCredentialStatus =
                    error.domain == kGIDSignInErrorDomain &&
                    error.code == GIDSignInError.canceled.rawValue
                    ? .cancelled
                    : .failed
                completion(NqrbIosGoogleCredentialResult(status: status, idToken: nil))
                return
            }
            guard let idToken = result?.user.idToken?.tokenString, !idToken.isEmpty else {
                completion(NqrbIosGoogleCredentialResult(status: .failed, idToken: nil))
                return
            }
            completion(NqrbIosGoogleCredentialResult(status: .success, idToken: idToken))
        }
    }

    static func handle(url: URL) {
        _ = GIDSignIn.sharedInstance.handle(url)
    }
}

final class NqrbKeychainSessionStore: NSObject, NqrbIosSecureSessionStore {
    private let service = "com.botglobal.nqrb.mobile.session"
    private let account = "active-session"

    func read() -> NqrbIosSessionReadResult {
        var item: CFTypeRef?
        var query = baseQuery
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        switch SecItemCopyMatching(query as CFDictionary, &item) {
        case errSecSuccess:
            guard
                let data = item as? Data,
                let value = String(data: data, encoding: .utf8),
                !value.isEmpty
            else {
                return NqrbIosSessionReadResult(status: .failed, value: nil)
            }
            return NqrbIosSessionReadResult(status: .found, value: value)
        case errSecItemNotFound:
            return NqrbIosSessionReadResult(status: .notfound, value: nil)
        case errSecInteractionNotAllowed:
            return NqrbIosSessionReadResult(status: .protecteddataunavailable, value: nil)
        default:
            return NqrbIosSessionReadResult(status: .failed, value: nil)
        }
    }

    func save(value: String) -> Bool {
        guard let data = value.data(using: .utf8), !data.isEmpty else { return false }
        let attributes: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let updateStatus = SecItemUpdate(baseQuery as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess { return true }
        guard updateStatus == errSecItemNotFound else { return false }

        var item = baseQuery
        attributes.forEach { item[$0.key] = $0.value }
        return SecItemAdd(item as CFDictionary, nil) == errSecSuccess
    }

    func clear() -> Bool {
        let status = SecItemDelete(baseQuery as CFDictionary)
        return status == errSecSuccess || status == errSecItemNotFound
    }

    private var baseQuery: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }
}

private struct NqrbGoogleConfiguration {
    let clientID: String
    let serverClientID: String
}

private extension Bundle {
    var nqrbGoogleConfiguration: NqrbGoogleConfiguration? {
        guard
            let clientID = nqrbString(forInfoKey: "GIDClientID"),
            let serverClientID = nqrbString(forInfoKey: "GIDServerClientID"),
            clientID.hasSuffix(".apps.googleusercontent.com"),
            serverClientID.hasSuffix(".apps.googleusercontent.com")
        else { return nil }

        let reversedClientID = clientID.split(separator: ".").reversed().joined(separator: ".")
        guard nqrbURLSchemes.contains(reversedClientID) else { return nil }
        return NqrbGoogleConfiguration(clientID: clientID, serverClientID: serverClientID)
    }

    private func nqrbString(forInfoKey key: String) -> String? {
        guard let value = object(forInfoDictionaryKey: key) as? String else { return nil }
        let normalized = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !normalized.isEmpty, !normalized.contains("$(") else { return nil }
        return normalized
    }

    private var nqrbURLSchemes: Set<String> {
        guard let urlTypes = object(forInfoDictionaryKey: "CFBundleURLTypes") as? [[String: Any]] else {
            return []
        }
        return Set(urlTypes.flatMap { ($0["CFBundleURLSchemes"] as? [String]) ?? [] })
    }
}

private extension UIViewController {
    var nqrbTopmostController: UIViewController {
        if let presentedViewController {
            return presentedViewController.nqrbTopmostController
        }
        if let navigationController = self as? UINavigationController,
           let visibleViewController = navigationController.visibleViewController {
            return visibleViewController.nqrbTopmostController
        }
        if let tabBarController = self as? UITabBarController,
           let selectedViewController = tabBarController.selectedViewController {
            return selectedViewController.nqrbTopmostController
        }
        return self
    }
}
