import AVFoundation
import Foundation

@main enum ChatDiskRegression {
    static func expect(_ value: Bool) { precondition(value) }
    static func main() {
        do { try run() }
        catch {
            let value = error as NSError
            // A codec failure is a failing regression, never an inferred PASS or
            // an automatically classified infrastructure exception.
            fputs("FAIL native disk/AAC regression domain=\(value.domain) code=\(value.code)\n", stderr)
            exit(1)
        }
    }
    static func run() throws {
        let temp = FileManager.default.temporaryDirectory.appendingPathComponent("nqrb-chat-tests-" + UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: temp) }
        let fixture = try Data(contentsOf: URL(fileURLWithPath: CommandLine.arguments[1]))
        let nativeDecoder = CommandLine.arguments.contains("--native-decoder")
        // Storage failure tests deliberately isolate disk behavior from the host's
        // codec/XPC availability. The separate native-decoder run has no substitute.
        let decoder: (URL) throws -> Int = { url in
            guard try Data(contentsOf: url) == fixture else { throw NqrbChatDiskError.invalid }; return 2024
        }
        let disk = try NqrbChatDisk(root: temp, testDecoder: nativeDecoder ? nil : decoder)
        let a = NqrbChatAccount(applicationId: "synthetic-nqrb", subjectId: "synthetic-a")
        let b = NqrbChatAccount(applicationId: "synthetic-nqrb", subjectId: "synthetic-b")
        let encoder = JSONEncoder()
        func object<T: Encodable>(_ value: T) throws -> Any { try JSONSerialization.jsonObject(with: encoder.encode(value)) }
        func request(_ op: String, _ value: [String: Any]) throws -> String? {
            try disk.perform(op, request: String(decoding: JSONSerialization.data(withJSONObject: value), as: UTF8.self))
        }
        let url = try disk.newDraft(account: a, conversation: "synthetic-thread")
        // Reuse the shared engine's bounded synthetic AAC fixture. No microphone,
        // user media, or encoder service is needed to exercise real native decoding.
        try fixture.write(to: url, options: .atomic)
        let draft = try disk.finalizedDraft(url: url, owner: a, conversation: "synthetic-thread", amplitudes: [])
        // The host run must exercise the production finalize -> inspect -> publish
        // -> verified local read chain through Apple's decoder, without injection.
        expect(draft.durationMilliseconds == (nativeDecoder ? 2000 : 2024))
        let bytes = try Data(contentsOf: url)
        expect(try disk.verifiedDraft(draft) == bytes)
        let inspection = try JSONDecoder().decode(NqrbChatDraftRead.self, from: Data(try request("readDraft", ["draft": object(draft)])!.utf8))
        expect(inspection.status == "available" && inspection.content == bytes.base64EncodedString())
        let wrongOwner = NqrbChatDraft(token: draft.token, durationMilliseconds: draft.durationMilliseconds,
            length: draft.length, amplitudes: [], owner: b, conversationId: draft.conversationId, sha256: draft.sha256)
        expect(try disk.verifiedDraft(wrongOwner) == nil)
        let traversal = NqrbChatDraft(token: "../escape.m4a", durationMilliseconds: 1,
            length: 1, amplitudes: [], owner: a, conversationId: "synthetic-thread", sha256: draft.sha256)
        var traversalRejected = false
        do { _ = try disk.draftURL(traversal) } catch { traversalRejected = true }
        expect(traversalRejected)
        let content: [String: Any] = ["scope": try object(a), "transferId": "synthetic-transfer", "length": bytes.count,
            "sha256": NqrbChatDisk.hash(bytes), "content": bytes.base64EncodedString()]
        let stored = try JSONDecoder().decode(NqrbChatStoredVoice.self, from: Data(try request("storeVoice", content)!.utf8))
        expect(try disk.verifiedVoice(a, key: stored.localKey) == bytes)
        if nativeDecoder {
            // An actual malformed AAC container must not publish a verified file.
            let corruptURL = try disk.newDraft(account: a, conversation: "corrupt")
            try Data(fixture.prefix(64)).write(to: corruptURL)
            var corruptRejected = false
            do { _ = try disk.finalizedDraft(url: corruptURL, owner: a, conversation: "corrupt", amplitudes: []) }
            catch { corruptRejected = true }
            expect(corruptRejected)
            print("PASS actual native AAC finalize, inspect, store, verified playback file; decoded 2000ms (shared canonical 2024ms)")
            return
        }
        expect(try disk.verifiedVoice(b, key: stored.localKey) == nil)
        expect(try disk.verifiedVoice(a, key: "../../escape.m4a") == nil)
        var wrong = content; wrong["sha256"] = String(repeating: "0", count: 64)
        expect(try request("storeVoice", wrong) == nil)
        wrong = content; wrong["length"] = bytes.count + 1
        expect(try request("storeVoice", wrong) == nil)
        wrong = content; let junk = Data("not audio".utf8)
        wrong["content"] = junk.base64EncodedString(); wrong["length"] = junk.count; wrong["sha256"] = NqrbChatDisk.hash(junk)
        expect(try request("storeVoice", wrong) == nil)
        // Shared serializer-shaped state survives another native store instance.
        let state: [String: Any] = ["textOutbox": [["conversationId": "synthetic-thread", "clientMessageId": "synthetic-id", "text": "pending"]]]
        _ = try request("save", ["scope": object(a), "state": state])
        let reloaded = try NqrbChatDisk(root: temp, testDecoder: decoder)
        let loaded = try reloaded.perform("load", request: String(decoding: JSONSerialization.data(withJSONObject: ["scope": object(a)]), as: UTF8.self))!
        expect(loaded.contains("synthetic-id"))
        _ = try request("remember", ["identityKey": "synthetic-identity-a", "scope": object(a)])
        expect(try request("remembered", ["identityKey": "synthetic-identity-a"]) != nil)
        // A metadata publication failure never acknowledges unindexed bytes. Retry repairs it.
        var failIndex = true
        let retryDisk = try NqrbChatDisk(root: temp.appendingPathComponent("retry"), writer: { data, url in
            if failIndex && url.lastPathComponent.hasSuffix(".m4a.json") { throw NqrbChatDiskError.unavailable }
            try data.write(to: url, options: .atomic)
        }, testDecoder: decoder)
        let encoded = String(decoding: try JSONSerialization.data(withJSONObject: content), as: UTF8.self)
        var rejected = false
        do { _ = try retryDisk.perform("storeVoice", request: encoded) } catch { rejected = true }
        expect(rejected)
        expect(try retryDisk.verifiedVoice(a, key: stored.localKey) == nil)
        failIndex = false
        expect(try retryDisk.perform("storeVoice", request: encoded) != nil)
        expect(try retryDisk.verifiedVoice(a, key: stored.localKey) == bytes)
        // Protected data / EACCES is retryable, preserving the original draft.
        var protected = true
        let protectedDisk = try NqrbChatDisk(root: temp, testDecoder: decoder, reader: { url in
            if protected { throw NSError(domain: NSCocoaErrorDomain, code: NSFileReadNoPermissionError) }
            return try Data(contentsOf: url)
        })
        let draftRequest = String(decoding: try JSONSerialization.data(withJSONObject: ["draft": object(draft)]), as: UTF8.self)
        let failedRead = try protectedDisk.perform("readDraft", request: draftRequest)!
        expect(try JSONDecoder().decode(NqrbChatDraftRead.self, from: Data(failedRead.utf8)).status == "temporary")
        expect(FileManager.default.fileExists(atPath: url.path))
        protected = false
        expect(try protectedDisk.verifiedDraft(draft) == bytes)
        // Removal needs only a scoped locator, including when the hash is absent.
        let otherConversation = try disk.newDraft(account: a, conversation: "other-thread")
        let otherAccount = try disk.newDraft(account: b, conversation: "synthetic-thread")
        try bytes.write(to: otherConversation); try bytes.write(to: otherAccount)
        var locator: [String: Any] = ["token": draft.token, "owner": try object(a), "conversationId": "other-thread"]
        _ = try request("deleteDraft", ["locator": locator])
        expect(FileManager.default.fileExists(atPath: url.path))
        locator["conversationId"] = draft.conversationId
        locator["owner"] = try object(b)
        _ = try request("deleteDraft", ["locator": locator])
        expect(FileManager.default.fileExists(atPath: url.path))
        locator["owner"] = try object(a); locator["token"] = "../escape.m4a"
        var badRemoval = false
        do { _ = try request("deleteDraft", ["locator": locator]) } catch { badRemoval = true }
        expect(badRemoval)
        locator["token"] = draft.token
        _ = try request("deleteDraft", ["locator": locator])
        _ = try request("deleteDraft", ["locator": locator]) // retry is idempotent
        expect(!FileManager.default.fileExists(atPath: url.path))
        expect(FileManager.default.fileExists(atPath: otherConversation.path))
        expect(FileManager.default.fileExists(atPath: otherAccount.path))
        // Corruption after publication is detected on local read/playback.
        let published = try disk.voiceURL(a, key: stored.localKey)
        try Data("corrupt".utf8).write(to: published, options: .atomic)
        expect(try disk.verifiedVoice(a, key: stored.localKey) == nil)
        let otherURL = try disk.newDraft(account: b, conversation: "synthetic-thread")
        try bytes.write(to: otherURL, options: .atomic)
        _ = try request("deleteAccount", ["scope": object(a)])
        expect(FileManager.default.fileExists(atPath: otherURL.path))
        expect(try request("remembered", ["identityKey": "synthetic-identity-a"]) == nil)
        print("PASS native disk hash, length, account/path boundaries, durable reload, corruption, atomic retry, protected-file recovery, hashless scoped deletion (fixture decoder)")
    }
}
