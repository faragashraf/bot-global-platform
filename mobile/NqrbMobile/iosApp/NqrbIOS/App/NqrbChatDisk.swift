import AVFoundation
import CryptoKit
import Foundation

struct NqrbChatAccount: Codable, Equatable {
    let applicationId: String
    let subjectId: String
    var key: String { NqrbChatDisk.hash(Data((applicationId + "\u{0}" + subjectId).utf8)) }
    var valid: Bool { !applicationId.isEmpty && !subjectId.isEmpty && subjectId.count <= 200 }
}

struct NqrbChatDraft: Codable {
    let token: String
    let durationMilliseconds: Int
    let length: Int64
    let amplitudes: [Float]
    let owner: NqrbChatAccount
    let conversationId: String
    let sha256: String
}

struct NqrbChatStoredVoice: Codable {
    let localKey: String
    let length: Int64
    let sha256: String
}

struct NqrbChatDraftLocator: Codable {
    let token: String
    let owner: NqrbChatAccount
    let conversationId: String
}

struct NqrbChatDraftRead: Codable {
    let status: String
    let content: String?
    static let temporary = NqrbChatDraftRead(status: "temporary", content: nil)
    var json: String {
        guard let bytes = try? JSONEncoder().encode(self) else { return "{\"status\":\"temporary\"}" }
        return String(decoding: bytes, as: UTF8.self)
    }
}

enum NqrbChatDiskError: Error { case invalid, unavailable }

/// Only opaque, account-owned paths reach the filesystem. Shared Kotlin serializers
/// own state contents; native code never persists identity credentials or tokens.
final class NqrbChatDisk {
    static let maxBytes = 10 * 1024 * 1024
    private let lock = NSRecursiveLock()
    private let root: URL
    private let files = FileManager.default
    private let encoder = JSONEncoder()
    private let decoder = JSONDecoder()
    // Injectable atomic writer allows deterministic disk-full/retry coverage.
    private let writer: (Data, URL) throws -> Void
    private let testDecoder: ((URL) throws -> Int)?
    private let reader: (URL) throws -> Data

    init(root: URL, writer: ((Data, URL) throws -> Void)? = nil,
         testDecoder: ((URL) throws -> Int)? = nil,
         reader: @escaping (URL) throws -> Data = { try Data(contentsOf: $0) }) throws {
        self.root = root
        self.testDecoder = testDecoder
        self.reader = reader
        self.writer = writer ?? { data, url in
            #if os(iOS)
            try data.write(to: url, options: [.atomic, .completeFileProtection])
            #else
            try data.write(to: url, options: .atomic)
            #endif
        }
        try directory(root)
    }

    static func hash(_ data: Data) -> String { SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined() }
    static func opaque(_ value: String) -> Bool {
        value.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    func perform(_ operation: String, request: String) throws -> String? {
        lock.lock(); defer { lock.unlock() }
        guard let data = request.data(using: .utf8),
              let object = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw NqrbChatDiskError.invalid }
        func scope() throws -> NqrbChatAccount {
            guard let value = object["scope"], !(value is NSNull) else { throw NqrbChatDiskError.invalid }
            let result = try decoder.decode(NqrbChatAccount.self, from: JSONSerialization.data(withJSONObject: value))
            guard result.valid else { throw NqrbChatDiskError.invalid }; return result
        }
        func text(_ key: String) throws -> String {
            guard let value = object[key] as? String, !value.isEmpty else { throw NqrbChatDiskError.invalid }; return value
        }
        func draft() throws -> NqrbChatDraft {
            guard let value = object["draft"] as? [String: Any] else { throw NqrbChatDiskError.invalid }
            return try decoder.decode(NqrbChatDraft.self, from: JSONSerialization.data(withJSONObject: value))
        }
        switch operation {
        case "remembered":
            let url = try binding(try text("identityKey"))
            let value: Data
            do { value = try checkedRead(url, limit: 4096) }
            catch { if Self.isMissing(error) { return nil }; throw error }
            _ = try decoder.decode(NqrbChatAccount.self, from: value)
            return String(data: value, encoding: .utf8)
        case "remember":
            try atomic(encoder.encode(try scope()), at: binding(try text("identityKey"))); return "{}"
        case "load":
            let url = try account(scope()).appendingPathComponent("chat-state.json")
            do { return String(data: try checkedRead(url, limit: 32 * 1024 * 1024), encoding: .utf8) }
            catch { if Self.isMissing(error) { return "{}" }; throw error }
        case "save":
            guard let state = object["state"] as? [String: Any] else { throw NqrbChatDiskError.invalid }
            let content = try JSONSerialization.data(withJSONObject: state, options: [.sortedKeys])
            guard content.count <= 32 * 1024 * 1024 else { throw NqrbChatDiskError.invalid }
            try atomic(content, at: account(scope()).appendingPathComponent("chat-state.json")); return "{}"
        case "storeVoice":
            let owner = try scope()
            guard let bytes = Data(base64Encoded: try text("content")),
                  let expected = object["length"] as? NSNumber,
                  bytes.count == expected.intValue, bytes.count > 0, bytes.count <= Self.maxBytes,
                  Self.hash(bytes) == (try text("sha256")) else { return nil }
            let key = Self.hash(Data(try text("transferId").utf8)) + ".m4a"
            let directory = try account(owner)
            let url = directory.appendingPathComponent(key)
            // Verify a protected temporary file before publication. An index failure
            // leaves valid bytes in place; a retry safely completes the same key.
            let temp = directory.appendingPathComponent(UUID().uuidString + ".pending")
            defer { try? files.removeItem(at: temp) }
            try atomic(bytes, at: temp)
            do { _ = try playableDuration(temp) }
            catch { if Self.missingOrCorrupt(error) { return nil }; throw error }
            try atomic(bytes, at: url)
            let entry = NqrbChatStoredVoice(localKey: key, length: Int64(bytes.count), sha256: Self.hash(bytes))
            try atomic(encoder.encode(entry), at: directory.appendingPathComponent(key + ".json"))
            guard try verifiedVoice(owner, key: key) != nil else { return nil }
            return String(data: try encoder.encode(entry), encoding: .utf8)
        case "readVoice":
            guard let value = try verifiedVoice(scope(), key: text("localKey")) else { return nil }
            return value.base64EncodedString()
        case "readDraft":
            do {
                let value = try verifiedDraft(draft())
                return NqrbChatDraftRead(status: value == nil ? "missing" : "available", content: value?.base64EncodedString()).json
            } catch { return NqrbChatDraftRead.temporary.json }
        case "deleteDraft":
            guard let value = object["locator"] else { throw NqrbChatDiskError.invalid }
            let locator = try decoder.decode(NqrbChatDraftLocator.self, from: JSONSerialization.data(withJSONObject: value))
            let url = try draftURL(locator)
            do { try files.removeItem(at: url) }
            catch { if !Self.isMissing(error) { throw error } }
            return "{}"
        case "deleteAccount":
            let owner = try scope()
            let directory = try account(owner)
            try files.removeItem(at: directory)
            let bindings = try directoryURL("bindings")
            for url in try files.contentsOfDirectory(at: bindings, includingPropertiesForKeys: nil) where url.pathExtension == "json" {
                if let value = try? decoder.decode(NqrbChatAccount.self, from: checkedRead(url, limit: 4096)), value == owner {
                    try files.removeItem(at: url)
                }
            }
            return "{}"
        default: throw NqrbChatDiskError.invalid
        }
    }

    func newDraft(account owner: NqrbChatAccount, conversation: String) throws -> URL {
        lock.lock(); defer { lock.unlock() }
        guard owner.valid, !conversation.isEmpty else { throw NqrbChatDiskError.invalid }
        let directory = try draftDirectory(owner, conversation)
        let key = Self.hash(Data(UUID().uuidString.utf8))
        return directory.appendingPathComponent(key + ".m4a")
    }
    func finalizedDraft(url: URL, owner: NqrbChatAccount, conversation: String, amplitudes: [Float]) throws -> NqrbChatDraft {
        lock.lock(); defer { lock.unlock() }
        let duration = try playableDuration(url)
        let bytes = try checkedRead(url, limit: Self.maxBytes)
        return NqrbChatDraft(token: url.lastPathComponent, durationMilliseconds: duration,
            length: Int64(bytes.count), amplitudes: amplitudes, owner: owner, conversationId: conversation, sha256: Self.hash(bytes))
    }
    func verifiedDraft(_ draft: NqrbChatDraft) throws -> Data? {
        lock.lock(); defer { lock.unlock() }
        do {
            let url = try draftURL(draft)
            let bytes = try checkedRead(url, limit: Self.maxBytes)
            guard bytes.count == draft.length, Self.hash(bytes) == draft.sha256 else { return nil }
            _ = try playableDuration(url)
            return bytes
        } catch { if Self.missingOrCorrupt(error) { return nil }; throw error }
    }
    func verifiedVoice(_ owner: NqrbChatAccount, key: String) throws -> Data? {
        lock.lock(); defer { lock.unlock() }
        guard validKey(key) else { return nil }
        let directory = try account(owner)
        do {
            let entryData = try checkedRead(directory.appendingPathComponent(key + ".json"), limit: 4096)
            let entry = try decoder.decode(NqrbChatStoredVoice.self, from: entryData)
            let bytes = try checkedRead(directory.appendingPathComponent(key), limit: Self.maxBytes)
            guard entry.localKey == key, bytes.count == entry.length, Self.hash(bytes) == entry.sha256 else { return nil }
            _ = try playableDuration(directory.appendingPathComponent(key))
            return bytes
        } catch { if Self.missingOrCorrupt(error) { return nil }; throw error }
    }
    func draftURL(_ draft: NqrbChatDraft) throws -> URL {
        try draftURL(NqrbChatDraftLocator(token: draft.token, owner: draft.owner, conversationId: draft.conversationId))
    }
    func draftURL(_ locator: NqrbChatDraftLocator) throws -> URL {
        guard validKey(locator.token), locator.owner.valid, !locator.conversationId.isEmpty else { throw NqrbChatDiskError.invalid }
        return try draftDirectory(locator.owner, locator.conversationId).appendingPathComponent(locator.token)
    }
    func voiceURL(_ owner: NqrbChatAccount, key: String) throws -> URL {
        guard try verifiedVoice(owner, key: key) != nil else { throw NqrbChatDiskError.invalid }
        return try account(owner).appendingPathComponent(key)
    }
    /// Reads PCM through Apple's AAC decoder, rather than trusting a suffix or header.
    func playableDuration(_ url: URL) throws -> Int {
        _ = try checkedRead(url, limit: Self.maxBytes)
        if let testDecoder { return try testDecoder(url) }
        let audio = try AVAudioFile(forReading: url)
        let rate = audio.processingFormat.sampleRate
        guard audio.fileFormat.streamDescription.pointee.mFormatID == kAudioFormatMPEG4AAC,
              rate.isFinite, rate > 0, audio.length > 0,
              let buffer = AVAudioPCMBuffer(pcmFormat: audio.processingFormat, frameCapacity: 8192) else { throw NqrbChatDiskError.invalid }
        var frames: Int64 = 0
        let length = audio.length
        guard Double(length) / rate <= 300 else { throw NqrbChatDiskError.invalid }
        while frames < length {
            let count = AVAudioFrameCount(min(Int64(buffer.frameCapacity), length - frames))
            try audio.read(into: buffer, frameCount: count)
            let progress = Int64(buffer.frameLength)
            guard progress > 0, progress <= Int64(count) else {
                throw NqrbChatDiskError.invalid
            }
            frames += progress
        }
        guard frames == length else { throw NqrbChatDiskError.invalid }
        return Int(ceil(Double(frames) * 1000 / rate))
    }
    private func validKey(_ key: String) -> Bool { key.hasSuffix(".m4a") && Self.opaque(String(key.dropLast(4))) }
    private func account(_ scope: NqrbChatAccount) throws -> URL {
        guard scope.valid else { throw NqrbChatDiskError.invalid }
        let value = try directoryURL("accounts").appendingPathComponent(scope.key, isDirectory: true)
        try directory(value); return value
    }
    private func draftDirectory(_ owner: NqrbChatAccount, _ conversation: String) throws -> URL {
        let drafts = try account(owner).appendingPathComponent("drafts", isDirectory: true); try directory(drafts)
        let value = drafts.appendingPathComponent(Self.hash(Data(conversation.utf8)), isDirectory: true)
        try directory(value); return value
    }
    private func binding(_ identity: String) throws -> URL {
        try directoryURL("bindings").appendingPathComponent(Self.hash(Data(identity.utf8)) + ".json")
    }
    private func directoryURL(_ name: String) throws -> URL {
        let value = root.appendingPathComponent(name, isDirectory: true); try directory(value); return value
    }
    private func directory(_ url: URL) throws {
        try files.createDirectory(at: url, withIntermediateDirectories: true)
        guard try url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else { throw NqrbChatDiskError.invalid }
        var excluded = url
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try excluded.setResourceValues(values)
        #if os(iOS)
        try files.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: url.path)
        #endif
    }
    private func checkedRead(_ url: URL, limit: Int) throws -> Data {
        let values = try url.resourceValues(forKeys: [.isSymbolicLinkKey, .isRegularFileKey, .fileSizeKey])
        guard values.isSymbolicLink != true, values.isRegularFile == true,
              let size = values.fileSize, size > 0, size <= limit else { throw NqrbChatDiskError.invalid }
        return try reader(url)
    }
    private static func isMissing(_ error: Error) -> Bool {
        let value = error as NSError
        return (value.domain == NSCocoaErrorDomain && [NSFileNoSuchFileError, NSFileReadNoSuchFileError].contains(value.code)) ||
            (value.domain == NSPOSIXErrorDomain && value.code == Int(ENOENT))
    }
    private static func missingOrCorrupt(_ error: Error) -> Bool {
        if case NqrbChatDiskError.invalid = error { return true }
        let value = error as NSError
        let corruptAudioCodes: [OSStatus] = [kAudioFileInvalidFileError, kAudioFileUnsupportedFileTypeError,
            kAudioFileUnsupportedDataFormatError, kAudioFileInvalidPacketOffsetError, kAudioFileEndOfFileError]
        return isMissing(error) || error is DecodingError ||
            (value.domain == NSCocoaErrorDomain && value.code == NSFileReadCorruptFileError) ||
            (value.domain == NSOSStatusErrorDomain && corruptAudioCodes.contains { Int($0) == value.code })
    }
    private func atomic(_ data: Data, at url: URL) throws {
        if files.fileExists(atPath: url.path), try url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink == true {
            throw NqrbChatDiskError.invalid
        }
        try writer(data, url)
        var excluded = url
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try excluded.setResourceValues(values)
    }
}
