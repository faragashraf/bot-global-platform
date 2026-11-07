import Foundation

private final class VirtualClock {
    final class Entry {
        let at: Double; let action: () -> Void; var cancelled = false
        init(_ at: Double, _ action: @escaping () -> Void) { self.at = at; self.action = action }
    }
    var now = 0.0
    var entries: [Entry] = []
    func schedule(_ delay: Double, _ action: @escaping () -> Void) -> () -> Void {
        let e = Entry(now + delay, action); entries.append(e)
        return { e.cancelled = true }
    }
    func advance(_ delay: Double) {
        let target = now + delay
        while let next = entries.filter({ !$0.cancelled && $0.at <= target }).min(by: { $0.at < $1.at }) {
            entries.removeAll { $0 === next }; now = next.at; next.action()
        }
        entries.removeAll { $0.cancelled }; now = target
    }
}

private final class Fixture {
    let clock = VirtualClock()
    lazy var owner = NqrbOutgoingStartObligation(schedule: clock.schedule)
    let key = NqrbOutgoingStartObligation.Key(attempt: UUID().uuidString, generation: 1)
    var offers = 0, failures = 0, stopsA = 0, quarantinesA = 0, endsA = 0, endsB = 0
    var terminal: (() -> Void)?
    var stopReturn: (() -> Void)?
    var deferStop = false
    var onOffer: (() -> Void)?
    func begin(dispatch: Bool = true) -> Bool {
        let accepted = owner.begin(key: key, callback: { payload in
            if payload != nil { self.offers += 1; self.onOffer?() } else { self.failures += 1 }
        }, quarantine: { self.quarantinesA += 1 }, end: { id, reason, returned in
            precondition(id == "synthetic-A")
            precondition(reason == "cancelled")
            self.endsA += 1; self.terminal = returned
        }, stop: { returned in
            self.stopsA += 1
            if self.deferStop { self.stopReturn = returned } else { returned() }
        })
        if accepted && dispatch { precondition(owner.tryBeginDispatch(key: key)) }
        return accepted
    }
    func resolve() { owner.resolve(key: key, callID: "synthetic-A", payload: "synthetic-payload") }
    func finish() { terminal?(); terminal = nil }
}

@main private enum OutgoingStartRegression {
    static func main() {
        successBeforeDeadline()
        for nativeFirst in [true, false] { deadlineThenLateResult(nativeFirst: nativeFirst) }
        offeredBeforeCancelledResume()
        for transition in ["disconnect", "background", "logout", "supersede"] {
            oldOriginOnly(transition)
        }
        claimedOriginSurvivesUntilJoinOrCompensation()
        unresolvedCircuitAndUnknown()
        unresolvedTerminalCircuit()
        unresolvedStopCircuit()
        failedStartAndEncodingFailure()
        abandonBeforeQueuedDispatch()
        lifecycleAdmissionWinnerOrderings()
        dispatchedAdmissionKeepsExactOrigin()
        claimedAdmissionRetainsTerminalOwnership()
        print("Outgoing start production-helper regression: PASS (virtual deadlines, admission/dispatch/claim races, origin isolation, circuit/UNKNOWN)")
    }
    private static func successBeforeDeadline() {
        let f = Fixture(); precondition(f.begin()); f.resolve()
        precondition(f.offers == 1 && f.owner.outcome == .pending)
        precondition(!f.owner.claim(key: .init(attempt: "wrong", generation: 1), callID: "synthetic-A"))
        precondition(f.owner.claim(key: f.key, callID: "synthetic-A"))
        f.owner.abandon(key: f.key); f.clock.advance(100)
        precondition(f.owner.outcome == .claimed && f.endsA == 0 && f.stopsA == 0)
        precondition(!f.owner.confirmJoined(key: .init(attempt: f.key.attempt, generation: 2), callID: "synthetic-A"))
        precondition(f.owner.outcome == .claimed)
        precondition(f.owner.confirmJoined(key: f.key, callID: "synthetic-A"))
        precondition(f.owner.outcome == .idle)
    }
    private static func deadlineThenLateResult(nativeFirst: Bool) {
        let f = Fixture(); precondition(f.begin())
        if nativeFirst { f.clock.advance(7) } else { f.owner.abandon(key: f.key) }
        precondition(f.failures == 1 && f.owner.outcome == .unknown)
        precondition(f.quarantinesA == 1 && f.stopsA == 0)
        f.resolve(); f.resolve(); f.owner.abandon(key: f.key)
        precondition(!f.owner.claim(key: f.key, callID: "synthetic-A"))
        precondition(f.endsA == 1 && f.offers == 0)
        f.finish(); f.clock.advance(100)
        precondition(f.stopsA == 1 && f.owner.outcome == .idle)
    }
    private static func offeredBeforeCancelledResume() {
        let f = Fixture(); precondition(f.begin())
        f.onOffer = { f.owner.abandon(key: f.key) }
        f.resolve()
        precondition(f.offers == 1 && f.endsA == 1)
        precondition(!f.owner.claim(key: f.key, callID: "synthetic-A"))
        f.finish()
    }
    private static func oldOriginOnly(_ transition: String) {
        let f = Fixture(); precondition(f.begin())
        precondition(f.owner.quarantine(generation: 1))
        precondition(f.owner.quarantine(generation: 1))
        precondition(!f.owner.quarantine(generation: 2))
        // New connection B may be active, but cannot start another SDK call until
        // the one process-wide unknown obligation resolves. No credential callback.
        let other = NqrbOutgoingStartObligation(schedule: f.clock.schedule)
        precondition(!other.begin(key: .init(attempt: transition, generation: 2), callback: { _ in },
            quarantine: {}, end: { _, _, _ in f.endsB += 1 }, stop: { $0() }))
        f.resolve(); f.finish(); f.clock.advance(100)
        precondition(f.endsA == 1 && f.endsB == 0 && f.stopsA == 1 && f.quarantinesA == 1)
        let b = NqrbOutgoingStartObligation.Key(attempt: transition, generation: 2)
        precondition(other.begin(key: b, callback: { _ in }, quarantine: {}, end: { _, _, _ in f.endsB += 1 }, stop: { $0() }))
        precondition(other.tryBeginDispatch(key: b))
        precondition(!other.quarantine(generation: 1))
        other.resolve(key: b, callID: "synthetic-B", payload: "payload")
        precondition(other.claim(key: b, callID: "synthetic-B"))
        f.owner.abandon(key: f.key); f.clock.advance(100)
        precondition(f.endsB == 0 && other.outcome == .claimed)
        precondition(other.confirmJoined(key: b, callID: "synthetic-B"))
    }
    private static func claimedOriginSurvivesUntilJoinOrCompensation() {
        let f = Fixture(); precondition(f.begin()); f.resolve()
        precondition(f.owner.claim(key: f.key, callID: "synthetic-A"))
        precondition(f.owner.quarantine(generation: 1))
        precondition(!f.owner.confirmJoined(key: f.key, callID: "synthetic-A"))
        precondition(!f.owner.endClaimed(generation: 2, callID: "synthetic-A"))
        precondition(!f.owner.endClaimed(generation: 1, callID: "synthetic-B"))
        precondition(f.owner.endClaimed(generation: 1, callID: "synthetic-A"))
        precondition(f.owner.endClaimed(generation: 1, callID: "synthetic-A"))
        precondition(f.endsA == 1 && f.stopsA == 0)
        f.finish(); precondition(f.stopsA == 1)
    }
    private static func unresolvedCircuitAndUnknown() {
        let f = Fixture(); precondition(f.begin()); f.clock.advance(7 + 45)
        precondition(f.owner.outcome == .unknown && f.stopsA == 1 && f.endsA == 0)
        for _ in 0..<100 { precondition(!f.begin()); f.owner.abandon(key: f.key) }
        precondition(f.failures == 1 && f.quarantinesA == 1)
        // A result after the cap still cannot be adopted. At most one best-effort
        // send on the stopped original transport; remote outcome remains UNKNOWN.
        f.resolve(); precondition(f.endsA == 1 && f.offers == 0)
        f.clock.advance(3); precondition(f.stopsA == 1 && f.owner.outcome == .unknown)
        f.finish()
    }
    private static func unresolvedTerminalCircuit() {
        let f = Fixture(); precondition(f.begin()); f.owner.abandon(key: f.key); f.resolve()
        f.clock.advance(3)
        precondition(f.stopsA == 1 && f.owner.outcome == .unknown)
        precondition(!f.begin()); f.finish()
        precondition(f.owner.outcome == .idle)
    }
    private static func failedStartAndEncodingFailure() {
        let f = Fixture(); precondition(f.begin())
        f.owner.resolve(key: f.key, callID: nil, payload: nil)
        precondition(f.failures == 1 && f.endsA == 0 && f.stopsA == 1 && f.owner.outcome == .idle)
        let encoded = Fixture(); precondition(encoded.begin())
        encoded.owner.resolve(key: encoded.key, callID: "synthetic-A", payload: nil)
        precondition(encoded.endsA == 1 && encoded.failures == 1)
        encoded.finish()
    }
    private static func unresolvedStopCircuit() {
        let f = Fixture(); f.deferStop = true
        precondition(f.begin()); f.owner.abandon(key: f.key); f.resolve(); f.finish()
        precondition(f.stopsA == 1 && f.owner.outcome == .unknown && !f.begin())
        f.stopReturn?(); f.stopReturn = nil
        precondition(f.owner.outcome == .idle)
    }

    private static func abandonBeforeQueuedDispatch() {
        let f = Fixture(); precondition(f.begin(dispatch: false))
        // This entrypoint is the production task's dispatch guard, deferred by
        // the test rather than a shadow state model.
        var sdkStarts = 0
        let queuedTask = { if f.owner.tryBeginDispatch(key: f.key) { sdkStarts += 1 } }
        precondition(f.owner.abandon(key: f.key) == .usable)
        queuedTask(); f.clock.advance(100)
        precondition(sdkStarts == 0 && f.endsA == 0 && f.stopsA == 0 && f.failures == 1)
        precondition(f.owner.outcome == .idle && f.begin(dispatch: false))
        precondition(f.owner.quarantine(generation: 1))
        queuedTask()
        precondition(sdkStarts == 0 && f.endsA == 0 && f.stopsA == 1 && f.owner.outcome == .idle)

        let dispatched = Fixture(); precondition(dispatched.begin(dispatch: false))
        if dispatched.owner.tryBeginDispatch(key: dispatched.key) { sdkStarts += 1 }
        precondition(dispatched.owner.abandon(key: dispatched.key) == .retired)
        precondition(!dispatched.owner.tryBeginDispatch(key: dispatched.key))
        dispatched.resolve(); dispatched.finish()
        precondition(sdkStarts == 1 && dispatched.endsA == 1 && dispatched.stopsA == 1)

        let deadline = Fixture(); precondition(deadline.begin(dispatch: false))
        deadline.clock.advance(7)
        precondition(!deadline.owner.tryBeginDispatch(key: deadline.key))
        precondition(deadline.failures == 1 && deadline.endsA == 0 && deadline.stopsA == 0)
        precondition(deadline.owner.outcome == .idle)
    }

    private static func lifecycleAdmissionWinnerOrderings() {
        // Cancellation before publication and between publication/registration
        // have no Attempt yet. The generation fence must remember both cases.
        for publicationAlreadyHappened in [false, true] {
            let f = Fixture()
            var rejectedCallbacks = 0, sdkStarts = 0
            let delayedRegistration = {
                if f.begin(dispatch: false) {
                    if f.owner.tryBeginDispatch(key: f.key) { sdkStarts += 1 }
                } else {
                    // Native host's once.fail seam on rejected registration.
                    rejectedCallbacks += 1
                }
            }
            if publicationAlreadyHappened { precondition(f.owner.abandon(key: f.key) == .unowned) }
            f.owner.invalidateAdmission(throughGeneration: 1)
            delayedRegistration()
            f.owner.invalidateAdmission(throughGeneration: 0) // monotonic, never reopened
            precondition(!f.owner.tryBeginDispatch(key: f.key))
            precondition(rejectedCallbacks == 1 && sdkStarts == 0 && f.endsA == 0 && f.stopsA == 0)
            verifyFreshGeneration(f)
        }
        // Registered, but actual production SDK dispatch guard has not run.
        let f = Fixture(); precondition(f.begin(dispatch: false))
        f.owner.invalidateAdmission(throughGeneration: 1)
        f.owner.invalidateAdmission(throughGeneration: 1)
        precondition(!f.owner.tryBeginDispatch(key: f.key))
        f.clock.advance(100)
        precondition(f.failures == 1 && f.endsA == 0 && f.stopsA == 0 && f.owner.outcome == .idle)
        precondition(!f.begin(dispatch: false))
        verifyFreshGeneration(f)
    }

    private static func verifyFreshGeneration(_ f: Fixture) {
        let b = NqrbOutgoingStartObligation.Key(attempt: "foreground-B", generation: 2)
        var startsB = 0, callbacksB = 0
        precondition(f.owner.begin(key: b, callback: { _ in callbacksB += 1 }, quarantine: {},
            end: { _, _, returned in f.endsB += 1; returned() }, stop: { $0() }))
        if f.owner.tryBeginDispatch(key: b) { startsB += 1 }
        precondition(!f.owner.tryBeginDispatch(key: b))
        f.owner.resolve(key: b, callID: "synthetic-B", payload: "payload")
        precondition(f.owner.claim(key: b, callID: "synthetic-B"))
        f.owner.invalidateAdmission(throughGeneration: 1)
        f.clock.advance(100)
        precondition(startsB == 1 && callbacksB == 1 && f.endsB == 0)
        precondition(f.owner.confirmJoined(key: b, callID: "synthetic-B"))
    }

    private static func dispatchedAdmissionKeepsExactOrigin() {
        let f = Fixture(); precondition(f.begin())
        f.owner.invalidateAdmission(throughGeneration: 1)
        precondition(f.owner.outcome == .unknown && f.failures == 1 && f.endsA == 0)
        f.clock.advance(45)
        precondition(f.stopsA == 1 && !f.begin(dispatch: false))
        f.resolve(); precondition(f.endsA == 1 && f.offers == 0)
        f.finish()
        verifyFreshGeneration(f)
        precondition(f.endsA == 1 && f.endsB == 0)
    }

    private static func claimedAdmissionRetainsTerminalOwnership() {
        let f = Fixture(); precondition(f.begin()); f.resolve()
        precondition(f.owner.claim(key: f.key, callID: "synthetic-A"))
        f.owner.invalidateAdmission(throughGeneration: 1)
        precondition(!f.owner.confirmJoined(key: f.key, callID: "synthetic-A"))
        precondition(!f.owner.endClaimed(generation: 2, callID: "synthetic-A"))
        precondition(f.owner.endClaimed(generation: 1, callID: "synthetic-A"))
        precondition(f.owner.endClaimed(generation: 1, callID: "synthetic-A"))
        precondition(f.endsA == 1)
        f.finish(); verifyFreshGeneration(f)
        precondition(f.endsA == 1 && f.endsB == 0)
    }
}
