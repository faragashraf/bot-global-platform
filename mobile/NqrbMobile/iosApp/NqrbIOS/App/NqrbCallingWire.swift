import Foundation
#if !NQRB_WIRE_HARNESS
import SignalRClient
#endif

/// The same typed registry drives native callbacks and the pinned-parser harness.
/// Register even intentionally ignored callbacks: SignalR 1.0 decodes whole batches.
enum NqrbCallingWire {
    struct Handler {
        let name: String
        let parameterType: Any.Type
        #if !NQRB_WIRE_HARNESS
        let install: (HubConnection, @escaping @Sendable (String, String) -> Void) async -> Void
        #endif
        init<T: Codable & Sendable>(_ name: String, _ type: T.Type) {
            self.name = name; parameterType = type
            #if !NQRB_WIRE_HARNESS
            install = { connection, event in
                await connection.on(name) { (value: T) in
                    guard let data = try? JSONEncoder().encode(value) else { return }
                    event(name, String(decoding: data, as: UTF8.self))
                }
            }
            #endif
        }
    }
    static let handlers = [
        Handler("CallOffered", CallOfferedDto.self),
        Handler("CallAnswered", CallStateDto.self),
        Handler("CallRejected", CallStateDto.self),
        Handler("CallDeliveryChanged", CallDeliveryStatusDto.self),
        Handler("CallEnded", CallEndedDto.self),
        Handler("CallPeerJoined", PeerEventDto.self),
        Handler("CallPeerLeft", PeerEventDto.self),
        Handler("CallOffer", DescriptionEventDto.self),
        Handler("CallAnswer", DescriptionEventDto.self),
        Handler("CallIceCandidate", IceCandidateEventDto.self),
        Handler("CallMuteState", MuteEventDto.self),
    ]
}
struct CallStateDto: Codable, Sendable { let callId: String; let state: String }
struct CallDeliveryStatusDto: Codable, Sendable {
    let callId: String; let state: String; let revision: Int64; let updatedAtUtc: String
    let terminal: Bool; let wasPresented: Bool; let terminalReason: String?
}
struct CallOfferedDto: Codable, Sendable {
    let callId: String; let applicationContext: String; let callerMembershipId: String; let callerDisplayName: String
}
struct CallEndedDto: Codable, Sendable { let callId: String; let reason: String }
struct PeerEventDto: Codable, Sendable {
    let callId: String; let receiverGeneration: Int64; let participantId: String
    let participantConnectionId: String; let receiverConnectionId: String
    let participantGeneration: Int64; let isInitiator: Bool
}
struct DescriptionEventDto: Codable, Sendable {
    let callId: String; let receiverGeneration: Int64; let participantId: String
    let participantConnectionId: String; let receiverConnectionId: String
    let participantGeneration: Int64; let sessionDescription: String
}
struct IceCandidateEventDto: Codable, Sendable {
    let callId: String; let receiverGeneration: Int64; let participantId: String
    let participantConnectionId: String; let receiverConnectionId: String
    let participantGeneration: Int64; let candidate: String; let sdpMid: String?; let sdpMLineIndex: Int32
}
struct MuteEventDto: Codable, Sendable {
    let callId: String; let receiverGeneration: Int64; let participantId: String
    let participantConnectionId: String; let receiverConnectionId: String
    let participantGeneration: Int64; let muted: Bool
}
