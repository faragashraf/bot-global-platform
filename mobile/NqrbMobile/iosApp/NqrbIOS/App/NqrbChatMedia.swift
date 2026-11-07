import AVFoundation
import Foundation

/// Native AAC media, independent of UI guards. All transitions run on the main
/// queue, including account/background invalidation and call preemption.
final class NqrbChatMedia: NSObject, AVAudioRecorderDelegate, AVAudioPlayerDelegate {
    private struct Recording {
        let recorder: AVAudioRecorder
        let url: URL
        let account: NqrbChatAccount
        let conversation: String
        let lease: NqrbAudioOwnership.Lease
        let started: TimeInterval
        var elapsed = 0
        var amplitudes: [Float] = []
    }
    private struct Playback {
        let player: AVAudioPlayer
        let key: String
        let lease: NqrbAudioOwnership.Lease
        var elapsed = 0
    }
    private let disk: NqrbChatDisk
    private let audio = AVAudioSession.sharedInstance()
    private let ownership: NqrbAudioOwnership
    private var recording: Recording?
    private var playback: Playback?
    private var timer: Timer?
    private var account: NqrbChatAccount?
    private var foreground = true
    private var contextRevision: UInt64 = 0
    private let eventIdentity = NqrbAudioEventIdentity()
    var event: (String, String) -> Void = { _, _ in }

    init(disk: NqrbChatDisk, ownership: NqrbAudioOwnership = .shared) {
        self.disk = disk; self.ownership = ownership
        super.init()
        NotificationCenter.default.addObserver(self, selector: #selector(interrupted), name: AVAudioSession.interruptionNotification, object: audio)
    }
    deinit {
        NotificationCenter.default.removeObserver(self); timer?.invalidate()
        let recording = recording, playback = playback, ownership = ownership
        // Capture only retiring objects, never deinitializing self or new owners.
        DispatchQueue.main.async {
            if let recording {
                recording.recorder.stop(); ownership.finish(recording.lease)
                try? FileManager.default.removeItem(at: recording.url)
            }
            if let playback { playback.player.stop(); ownership.finish(playback.lease) }
        }
    }
    func updateAccount(_ value: NqrbChatAccount?) {
        nqrbOnMain {
            if account != value { contextRevision += 1; account = value; shutdown() }
        }
    }
    func setForeground(_ allowed: Bool) { nqrbOnMain { contextRevision += 1; foreground = allowed; if !allowed { shutdown() } } }
    func shutdown() {
        nqrbOnMain {
            let oldRecording = recording?.lease, oldPlayback = playback?.lease
            if let oldRecording { cancel(notify: true, expected: oldRecording) }
            if let oldPlayback { stopPlayback(expected: oldPlayback) }
        }
    }

    func perform(_ operation: String, request: String) -> String? {
        nqrbOnMain {
            do {
                let object = (try JSONSerialization.jsonObject(with: Data(request.utf8))) as? [String: Any] ?? [:]
                func scope() throws -> NqrbChatAccount {
                    guard let value = object["scope"] as? [String: Any] else { throw NqrbChatDiskError.invalid }
                    return try JSONDecoder().decode(NqrbChatAccount.self, from: JSONSerialization.data(withJSONObject: value))
                }
                switch operation {
                case "record":
                    let owner = try scope()
                    guard let conversation = object["conversationId"] as? String, !conversation.isEmpty,
                          account == owner, foreground, recording == nil,
                          audio.recordPermission == .granted else { return nil }
                    let revision = contextRevision
                    stopPlayback()
                    guard revision == contextRevision, account == owner, foreground, recording == nil else { return nil }
                    let lease = try ownership.acquire("voice-record:" + UUID().uuidString, kind: .voice) { [weak self] old in
                        self?.cancel(notify: true, expected: old)
                    }
                    var target: URL?
                    var transientRecorder: AVAudioRecorder?
                    do {
                        guard revision == contextRevision, account == owner, foreground, recording == nil else { throw NqrbChatDiskError.unavailable }
                        eventIdentity.publish(lease)
                        try ownership.activate(lease, profile: .record)
                        let url = try disk.newDraft(account: owner, conversation: conversation); target = url
                        let recorder = try AVAudioRecorder(url: url, settings: [
                            AVFormatIDKey: kAudioFormatMPEG4AAC,
                            AVSampleRateKey: 16_000,
                            AVNumberOfChannelsKey: 1,
                            AVEncoderBitRateKey: 32_000,
                            AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue,
                        ])
                        transientRecorder = recorder
                        recorder.delegate = self; recorder.isMeteringEnabled = true
                        guard recorder.prepareToRecord(), recorder.record() else { throw NqrbChatDiskError.unavailable }
                        guard ownership.owns(lease), revision == contextRevision, account == owner, foreground else { throw NqrbChatDiskError.unavailable }
                        recording = Recording(recorder: recorder, url: url, account: owner, conversation: conversation,
                            lease: lease, started: ProcessInfo.processInfo.systemUptime)
                        startTimer()
                        return "{}"
                    } catch {
                        transientRecorder?.stop(); release(lease)
                        if let target { try? FileManager.default.removeItem(at: target) }
                        throw error
                    }
                case "finish": return finish(automatic: false)
                case "cancel": cancel(notify: false); return "{}"
                case "shutdown": shutdown(); return "{}"
                case "play", "playDraft":
                    guard foreground else { return nil }
                    let url: URL
                    let key: String
                    if operation == "playDraft" {
                        guard let object = object["draft"] as? [String: Any] else { return nil }
                        let draft = try JSONDecoder().decode(NqrbChatDraft.self, from: JSONSerialization.data(withJSONObject: object))
                        guard draft.owner == account, try disk.verifiedDraft(draft) != nil else { return nil }
                        url = try disk.draftURL(draft); key = draft.token
                    } else {
                        let owner = try scope()
                        guard owner == account, let value = object["localKey"] as? String else { return nil }
                        url = try disk.voiceURL(owner, key: value); key = value
                    }
                    guard recording == nil else { return nil }
                    let revision = contextRevision
                    let owner = account
                    stopPlayback()
                    guard revision == contextRevision, account == owner, foreground, recording == nil else { return nil }
                    let lease = try ownership.acquire("voice-play:" + UUID().uuidString, kind: .voice) { [weak self] old in
                        self?.stopPlayback(expected: old)
                    }
                    var transientPlayer: AVAudioPlayer?
                    do {
                        guard revision == contextRevision, account == owner, foreground, recording == nil else { throw NqrbChatDiskError.unavailable }
                        eventIdentity.publish(lease)
                        try ownership.activate(lease, profile: .playback)
                        let player = try AVAudioPlayer(contentsOf: url)
                        transientPlayer = player
                        player.delegate = self
                        guard player.prepareToPlay(), player.play() else { throw NqrbChatDiskError.unavailable }
                        guard ownership.owns(lease), revision == contextRevision, account == owner, foreground else { throw NqrbChatDiskError.unavailable }
                        playback = Playback(player: player, key: key, lease: lease)
                        startTimer(); publishPlayback("Playing"); return "{}"
                    } catch { transientPlayer?.stop(); release(lease); throw error }
                case "stop": stopPlayback(); return "{}"
                case "pause":
                    guard let current = playback, ownership.owns(current.lease) else { return nil }
                    current.player.pause()
                    // Retain the lease/cleanup while paused so a call also clears
                    // suspended playback. Only the current owner can deactivate.
                    guard ownership.pause(current.lease) == .succeeded else { stopPlayback(failed: true, expected: current.lease); return nil }
                    publishPlayback("Paused"); return "{}"
                case "resume":
                    guard foreground, account != nil, let current = playback, !current.player.isPlaying else { return nil }
                    do {
                        guard ownership.owns(current.lease) else { throw NqrbChatDiskError.unavailable }
                        try ownership.activate(current.lease, profile: .playback)
                        guard current.player.play() else { throw NqrbChatDiskError.unavailable }
                        guard ownership.owns(current.lease), playback?.lease === current.lease else { throw NqrbChatDiskError.unavailable }
                        playback = current; publishPlayback("Playing"); return "{}"
                    } catch { stopPlayback(failed: true, expected: current.lease); throw error }
                default: return nil
                }
            } catch { NqrbSafeDiagnostics.record(.audio, error: error); return nil }
        }
    }
    private func startTimer() {
        timer?.invalidate()
        timer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in self?.tick() }
    }
    private func tick() {
        if var current = recording {
            current.recorder.updateMeters()
            current.elapsed = max(current.elapsed, Int((ProcessInfo.processInfo.systemUptime - current.started) * 1000))
            let level = min(1, max(0, pow(10, current.recorder.averagePower(forChannel: 0) / 20)))
            if current.amplitudes.count < 3000 { current.amplitudes.append(level) }
            recording = current
            emit("progress", ["elapsedMilliseconds": current.elapsed, "level": level])
            let bytes = (try? current.url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            // Leave room for the AAC encoder's final packet/container overhead.
            if current.elapsed >= 299_000 || bytes >= NqrbChatDisk.maxBytes - 65_536 { _ = finish(automatic: true, expected: current.lease) }
        }
        if var current = playback, current.player.isPlaying {
            current.elapsed = max(current.elapsed, Int(current.player.currentTime * 1000))
            playback = current; publishPlayback("Playing")
        }
    }
    private func finish(automatic: Bool, expected: NqrbAudioOwnership.Lease? = nil) -> String? {
        guard let current = recording, expected == nil || current.lease === expected else { return nil }
        recording = nil
        timer?.invalidate(); timer = nil
        current.recorder.stop()
        release(current.lease)
        do {
            let draft = try disk.finalizedDraft(url: current.url, owner: current.account, conversation: current.conversation, amplitudes: current.amplitudes)
            let payload = String(decoding: try JSONEncoder().encode(draft), as: UTF8.self)
            if automatic { event("automaticStop", payload) }
            return payload
        } catch {
            try? FileManager.default.removeItem(at: current.url)
            NqrbSafeDiagnostics.record(.audio, error: error)
            if automatic { event("automaticStop", "null") }
            return nil
        }
    }
    private func cancel(notify: Bool, expected: NqrbAudioOwnership.Lease? = nil) {
        guard let current = recording, expected == nil || current.lease === expected else { return }
        recording = nil; timer?.invalidate(); timer = nil
        current.recorder.stop(); release(current.lease)
        try? FileManager.default.removeItem(at: current.url)
        if notify { event("automaticStop", "null") }
    }
    private func stopPlayback(failed: Bool = false, expected: NqrbAudioOwnership.Lease? = nil) {
        guard let current = playback, expected == nil || current.lease === expected else { return }
        playback = nil
        current.player.stop()
        let cleanup = release(current.lease)
        if recording == nil { timer?.invalidate(); timer = nil }
        publishPlayback(failed || cleanup == .unknown ? "Failed" : "Idle", current: current)
    }
    @discardableResult private func release(_ lease: NqrbAudioOwnership.Lease) -> NqrbAudioOwnership.Cleanup {
        eventIdentity.clear(lease)
        return ownership.finish(lease)
    }
    private func publishPlayback(_ phase: String) {
        guard let current = playback else { return }
        publishPlayback(phase, current: current)
    }
    private func publishPlayback(_ phase: String, current: Playback) {
        emit("playback", ["key": current.key, "phase": phase, "elapsedMilliseconds": current.elapsed,
            "durationMilliseconds": Int(ceil(current.player.duration * 1000))])
    }
    private func emit(_ name: String, _ value: [String: Any]) {
        guard let bytes = try? JSONSerialization.data(withJSONObject: value) else { return }
        event(name, String(decoding: bytes, as: UTF8.self))
    }
    @objc private func interrupted(_ notification: Notification) {
        guard let type = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
              type == AVAudioSession.InterruptionType.began.rawValue else { return }
        guard let lease = eventIdentity.snapshot() else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.cancel(notify: true, expected: lease)
            self.stopPlayback(expected: lease)
        }
    }
    func audioRecorderEncodeErrorDidOccur(_ recorder: AVAudioRecorder, error: Error?) {
        guard let lease = eventIdentity.snapshot() else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.recording?.recorder === recorder else { return }
            self.cancel(notify: true, expected: lease)
        }
    }
    func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        guard let lease = eventIdentity.snapshot() else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.recording?.recorder === recorder else { return }
            if flag { _ = self.finish(automatic: true, expected: lease) } else { self.cancel(notify: true, expected: lease) }
        }
    }
    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        guard let lease = eventIdentity.snapshot() else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, let current = self.playback, current.player === player, current.lease === lease else { return }
            self.playback = nil
            let cleanup = self.release(current.lease)
            self.timer?.invalidate(); self.timer = nil
            self.publishPlayback(flag && cleanup == .succeeded ? "Completed" : "Failed", current: current)
        }
    }
    func audioPlayerDecodeErrorDidOccur(_ player: AVAudioPlayer, error: Error?) {
        guard let lease = eventIdentity.snapshot() else { return }
        DispatchQueue.main.async { [weak self] in
            guard let self, self.playback?.player === player else { return }
            self.stopPlayback(failed: true, expected: lease)
        }
    }
}
