import Foundation

private struct NativeBinder: InvocationBinder {
    let omitAnswered: Bool
    func getReturnType(invocationId: String) -> Any.Type? { nil }
    func getStreamItemType(streamId: String) -> Any.Type? { nil }
    func getParameterTypes(methodName: String) -> [Any.Type] {
        if omitAnswered && methodName == "CallAnswered" { return [] }
        return NqrbCallingWire.handlers.first { $0.name == methodName }.map { [$0.parameterType] } ?? []
    }
}

@main enum SignalRBatchRegression {
    static func main() throws {
        let answered = #"{"type":1,"target":"CallAnswered","arguments":[{"callId":"synthetic-call","state":"answered"}]}"#
        let delivered = #"{"type":1,"target":"CallDeliveryChanged","arguments":[{"callId":"synthetic-call","state":"answered","revision":3,"updatedAtUtc":"2026-11-04T00:00:00Z","terminal":false,"wasPresented":true,"terminalReason":null}]}"#
        let completion = #"{"type":3,"invocationId":"synthetic-answer"}"#
        let batch = [answered, delivered, completion].joined(separator: "\u{1e}") + "\u{1e}"
        let parser = JsonHubProtocol()
        var rejected = false
        do { _ = try parser.parseMessages(input: .string(batch), binder: NativeBinder(omitAnswered: true)) }
        catch { rejected = true }
        precondition(rejected, "Regression control: missing registration must reproduce batch loss")
        let parsed = try parser.parseMessages(input: .string(batch), binder: NativeBinder(omitAnswered: false))
        precondition(parsed.count == 3)
        precondition((parsed[0] as? InvocationMessage)?.target == "CallAnswered")
        precondition((parsed[1] as? InvocationMessage)?.target == "CallDeliveryChanged")
        precondition((parsed[2] as? CompletionMessage)?.invocationId == "synthetic-answer")
        precondition(Set(NqrbCallingWire.handlers.map(\.name)).count == 11)
        print("PASS pinned SignalR parser: missing-handler control, coalesced answered + delivery + completion")
    }
}
