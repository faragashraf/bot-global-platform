import Foundation

/// Owns one start until synchronous adoption. Effects always use the captured origin.
/// A deadline cannot prove remote termination: even a terminal send is not an ACK.
final class NqrbOutgoingStartObligation: @unchecked Sendable {
    typealias Cancel = () -> Void
    typealias Schedule = (TimeInterval, @escaping () -> Void) -> Cancel
    struct Key: Equatable { let attempt: String; let generation: Int64 }
    enum Outcome { case pending, claimed, unknown, idle }
    enum OriginDisposition { case usable, retired, unowned }

    // The SDK ignores cancellation. Keep a process-wide permit until its outstanding
    // start, terminal send AND stop have returned, including after the drain cap.
    private static let permitLock = NSLock()
    private static var occupied = false
    private static func acquirePermit() -> Bool {
        permitLock.lock(); defer { permitLock.unlock() }
        guard !occupied else { return false }; occupied = true; return true
    }
    private static func releasePermit() {
        permitLock.lock(); occupied = false; permitLock.unlock()
    }

    private final class Attempt {
        let key: Key
        var callback: ((String?) -> Void)?
        let quarantine: () -> Void
        let end: (String, String, @escaping () -> Void) -> Void
        let stop: (@escaping () -> Void) -> Void
        var callID: String?
        var resolved = false
        var dispatched = false
        var retired = false
        var claimed = false
        var abandoned = false
        var stopped = false
        var stopReturned = false
        var terminalStarted = false
        var terminalReturned = false
        var terminalReason = "cancelled"
        var deadline: Cancel?
        var drain: Cancel?
        init(key: Key, callback: @escaping (String?) -> Void,
             quarantine: @escaping () -> Void,
             end: @escaping (String, String, @escaping () -> Void) -> Void,
             stop: @escaping (@escaping () -> Void) -> Void) {
            self.key = key; self.callback = callback
            self.quarantine = quarantine; self.end = end; self.stop = stop
        }
    }
    private let lock = NSRecursiveLock()
    private let schedule: Schedule
    private var attempt: Attempt?
    private var invalidatedThroughGeneration: Int64 = -1
    init(schedule: @escaping Schedule) { self.schedule = schedule }

    /// Lifecycle cancellation also fences attempts not registered yet. Never reset
    /// this high-water mark when foreground resumes: admission needs a newer hub.
    func invalidateAdmission(throughGeneration: Int64) {
        var effects: [() -> Void] = []
        locked {
            invalidatedThroughGeneration = max(invalidatedThroughGeneration, throughGeneration)
            guard let a = attempt, a.key.generation <= invalidatedThroughGeneration else { return }
            if a.claimed {
                retireLocked(a, effects: &effects)
                if !a.abandoned {
                    a.abandoned = true
                    a.drain = schedule(45) { [weak self] in self?.expire(key: a.key) }
                }
            } else {
                abandonLocked(a, effects: &effects)
                cleanupLocked(a, effects: &effects)
            }
        }
        effects.forEach { $0() }
    }

    var outcome: Outcome {
        locked {
            guard let a = attempt else { return .idle }
            return a.abandoned ? .unknown : (a.claimed ? .claimed : .pending)
        }
    }

    /// The queued SDK task and abandonment compete on this same lock. A reserved
    /// attempt that loses here never invokes the SDK, even on a healthy socket.
    func tryBeginDispatch(key: Key) -> Bool {
        locked {
            guard key.generation > invalidatedThroughGeneration,
                  let a = attempt, a.key == key, !a.abandoned, !a.dispatched else { return false }
            a.dispatched = true
            return true
        }
    }

    func begin(key: Key, callback: @escaping (String?) -> Void,
               quarantine: @escaping () -> Void,
               end: @escaping (String, String, @escaping () -> Void) -> Void,
               stop: @escaping (@escaping () -> Void) -> Void) -> Bool {
        locked {
            guard key.generation > invalidatedThroughGeneration,
                  attempt == nil, Self.acquirePermit() else { return false }
            let a = Attempt(key: key, callback: callback, quarantine: quarantine, end: end, stop: stop)
            attempt = a
            a.deadline = schedule(7) { [weak self] in self?.abandon(key: key) }
            return true
        }
    }

    /// Offers only; a successful callback does not transfer ownership.
    func resolve(key: Key, callID: String?, payload: String?) {
        var effects: [() -> Void] = []
        locked {
            guard let a = attempt, a.key == key, !a.resolved else { return }
            a.resolved = true
            a.callID = callID
            if callID == nil || payload == nil {
                abandonLocked(a, effects: &effects)
            } else if !a.abandoned, let callback = a.callback {
                a.callback = nil
                effects.append { callback(payload) }
            }
            cleanupLocked(a, effects: &effects)
        }
        effects.forEach { $0() }
    }

    func claim(key: Key, callID: String) -> Bool {
        locked {
            guard key.generation > invalidatedThroughGeneration,
                  let a = attempt, a.key == key, a.resolved, !a.abandoned,
                  !a.claimed, a.callID == callID else { return false }
            a.claimed = true
            a.deadline?(); a.deadline = nil
            return true
        }
    }

    @discardableResult func abandon(key: Key) -> OriginDisposition {
        var effects: [() -> Void] = []
        let disposition = locked { () -> OriginDisposition in
            guard let a = attempt, a.key == key, !a.claimed else { return .unowned }
            abandonLocked(a, effects: &effects)
            let result: OriginDisposition = a.retired ? .retired : .usable
            cleanupLocked(a, effects: &effects)
            return result
        }
        effects.forEach { $0() }
        return disposition
    }

    /// Claimed IDs remain tied to their origin until JoinCall succeeds or EndCall
    /// is dispatched there. Disconnect may quarantine that origin in the interim.
    func quarantine(generation: Int64) -> Bool {
        var effects: [() -> Void] = []
        let owns = locked { () -> Bool in
            guard let a = attempt, a.key.generation == generation else { return false }
            retireLocked(a, effects: &effects)
            if a.claimed {
                if !a.abandoned {
                    a.abandoned = true
                    a.drain = schedule(45) { [weak self] in self?.expire(key: a.key) }
                }
            } else {
                abandonLocked(a, effects: &effects)
                cleanupLocked(a, effects: &effects)
            }
            return true
        }
        effects.forEach { $0() }
        return owns
    }

    func confirmJoined(key: Key, callID: String) -> Bool {
        locked {
            guard key.generation > invalidatedThroughGeneration,
                  let a = attempt, a.claimed, !a.abandoned,
                  a.key == key, a.callID == callID else { return false }
            releaseLocked(a)
            return true
        }
    }

    /// True means the exact original obligation consumed this terminal request.
    /// Its send is best effort; callers must report UNKNOWN rather than server ACK.
    func endClaimed(generation: Int64, callID: String, reason: String = "cancelled") -> Bool {
        var effects: [() -> Void] = []
        let owns = locked { () -> Bool in
            guard let a = attempt, a.claimed, a.key.generation == generation,
                  a.callID == callID else { return false }
            if !a.terminalStarted { a.terminalReason = reason }
            if !a.abandoned {
                a.abandoned = true; retireLocked(a, effects: &effects)
            }
            cleanupLocked(a, effects: &effects)
            return true
        }
        effects.forEach { $0() }
        return owns
    }

    private func abandonLocked(_ a: Attempt, effects: inout [() -> Void]) {
        guard !a.abandoned else { return }
        a.abandoned = true
        a.deadline?(); a.deadline = nil
        if a.dispatched {
            retireLocked(a, effects: &effects)
        } else {
            // Definitely unsent. Release the permit after any already committed
            // retirement completes; otherwise the healthy socket stays usable.
            a.resolved = true
        }
        if let callback = a.callback { a.callback = nil; effects.append { callback(nil) } }
        if a.retired { a.drain = schedule(45) { [weak self] in self?.expire(key: a.key) } }
    }

    private func retireLocked(_ a: Attempt, effects: inout [() -> Void]) {
        guard !a.retired else { return }
        a.retired = true
        effects.append(a.quarantine)
    }

    private func cleanupLocked(_ a: Attempt, effects: inout [() -> Void]) {
        guard a.abandoned, a.resolved else { return }
        if let id = a.callID {
            guard !a.terminalStarted else { return }
            a.terminalStarted = true
            a.drain?()
            a.drain = schedule(3) { [weak self] in self?.expire(key: a.key) }
            effects.append { [weak self] in
                a.end(id, a.terminalReason) { self?.terminalReturned(key: a.key) }
            }
        } else {
            if a.retired { stopLocked(a, effects: &effects) }
            else { a.stopReturned = true }
            releaseIfDrainedLocked(a)
        }
    }

    private func terminalReturned(key: Key) {
        var effects: [() -> Void] = []
        locked {
            guard let a = attempt, a.key == key else { return }
            a.terminalReturned = true
            stopLocked(a, effects: &effects)
            releaseIfDrainedLocked(a)
        }
        effects.forEach { $0() }
    }

    private func expire(key: Key) {
        var effects: [() -> Void] = []
        locked {
            guard let a = attempt, a.key == key else { return }
            // If a claimed start was never joined/ended, dispatch one terminal send.
            let startingTerminal = a.resolved && a.callID != nil && !a.terminalStarted
            cleanupLocked(a, effects: &effects)
            if !startingTerminal { stopLocked(a, effects: &effects) }
            // Do not release an unresolved SDK task/send. Its one retained permit
            // is the circuit breaker; removing a dictionary entry cannot cancel it.
        }
        effects.forEach { $0() }
    }
    private func stopLocked(_ a: Attempt, effects: inout [() -> Void]) {
        guard !a.stopped else { return }; a.stopped = true
        effects.append { [weak self] in a.stop { self?.stopReturned(key: a.key) } }
    }
    private func stopReturned(key: Key) {
        locked {
            guard let a = attempt, a.key == key else { return }
            a.stopReturned = true
            releaseIfDrainedLocked(a)
        }
    }
    private func releaseIfDrainedLocked(_ a: Attempt) {
        if a.resolved && a.stopReturned && (a.callID == nil || a.terminalReturned) { releaseLocked(a) }
    }
    private func releaseLocked(_ a: Attempt) {
        guard attempt === a else { return }
        a.deadline?(); a.drain?(); attempt = nil; Self.releasePermit()
    }
    private func locked<T>(_ work: () -> T) -> T {
        lock.lock(); defer { lock.unlock() }; return work()
    }
}
