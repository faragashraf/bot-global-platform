using System.Security.Claims;
using System.Text.Json.Serialization;
using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Communication;

namespace BotGlobal.Contracts.Mobile;

// This authority is internal server data, never a client-selected registration target.
public sealed record NqrbVoipSession(Guid SessionId, Guid MembershipId, Guid ApplicationId, string SubjectId);

public interface INqrbVoipSessionEligibility
{
    Task<NqrbVoipSession?> AuthenticateAsync(ClaimsPrincipal principal,
        PresenceConnectionCredential? credential, CancellationToken cancellationToken);
    Task<bool> IsEligibleAsync(NqrbVoipSession session, CancellationToken cancellationToken);
}

// Secrets are input-only. Do not use generated record ToString() for these DTOs.
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public sealed class PutNqrbVoipRegistration
{
    public Guid InstallationId { get; init; }
    public string PossessionSecret { get; init; } = ""; // 32 random bytes, canonical base64
    public string Token { get; init; } = ""; // PushKit bytes encoded as hex, NOT an FCM token
    public Guid OperationId { get; init; }
    public Guid? RegistrationId { get; init; }
    public long ExpectedGeneration { get; init; }
    public bool Rebind { get; init; }
    public override string ToString() => nameof(PutNqrbVoipRegistration);
}

[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public sealed class DeleteNqrbVoipRegistration
{
    public Guid InstallationId { get; init; }
    public string PossessionSecret { get; init; } = "";
    public Guid OperationId { get; init; }
    public Guid RegistrationId { get; init; }
    public long ExpectedGeneration { get; init; }
    public override string ToString() => nameof(DeleteNqrbVoipRegistration);
}

public sealed record NqrbVoipRegistrationReceipt(Guid RegistrationId, long Generation, DateTimeOffset ExpiresAtUtc);
public enum NqrbVoipRegistrationStatus { Success, Invalid, Ineligible, Conflict, Unavailable }
public sealed record NqrbVoipRegistrationResult(NqrbVoipRegistrationStatus Status, NqrbVoipRegistrationReceipt? Receipt = null);

// POST body, never a query string. Same authenticated session AND install possession are required.
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public sealed class ReconcileNqrbVoipRegistration
{
    public Guid InstallationId { get; init; }
    public Guid? RegistrationId { get; init; } // absent only when the first enrollment response was lost
    public string PossessionSecret { get; init; } = "";
    public override string ToString() => nameof(ReconcileNqrbVoipRegistration);
}
public sealed record NqrbVoipRegistrationState(NqrbVoipRegistrationReceipt Receipt, bool Active,
    bool TokenReplacementRequired, Guid? LastClientOperationId);
public sealed record NqrbVoipReconciliationResult(NqrbVoipRegistrationStatus Status, NqrbVoipRegistrationState? State = null);

// Prepare proves exactly one of at most two caller-known opaque anchors. It never changes
// binding/token/owner/generation. A single server reservation fences late writes to the source.
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public sealed class PrepareNqrbVoipTransfer
{
    public Guid InstallationId { get; init; }
    public string PossessionSecret { get; init; } = "";
    public Guid[] Candidates { get; init; } = [];
    public Guid OperationId { get; init; }
    public string Token { get; init; } = "";
    // Persist before sending. Replays cannot extend this absolute deadline (maximum 30 seconds).
    public long DeadlineUnixMs { get; init; }
    public override string ToString() => nameof(PrepareNqrbVoipTransfer);
}

public sealed class NqrbVoipTransferPreparation
{
    public Guid MatchedCandidate { get; init; } // only an anchor already supplied by this caller
    public string Capability { get; init; } = "";
    public override string ToString() => nameof(NqrbVoipTransferPreparation);
}
public sealed class NqrbVoipTransferPreparationResult(NqrbVoipRegistrationStatus status,
    NqrbVoipTransferPreparation? preparation = null)
{
    public NqrbVoipRegistrationStatus Status { get; } = status;
    public NqrbVoipTransferPreparation? Preparation { get; } = preparation;
    public override string ToString() => nameof(NqrbVoipTransferPreparationResult);
}

// POST /transfer commits ONLY a prepared exact body. The former direct-transfer protocol
// is closed. Operation/anchor IDs must be CSPRNG UUIDs, not numeric generation guesses.
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)]
public sealed class TransferNqrbVoipRegistration
{
    public Guid InstallationId { get; init; }
    public string PossessionSecret { get; init; } = "";
    public Guid PredecessorOperationId { get; init; }
    public Guid OperationId { get; init; }
    public string Token { get; init; } = "";
    public string PreparationCapability { get; init; } = "";
    public override string ToString() => nameof(TransferNqrbVoipRegistration);
}

// U3 wire protocol (client implementation is a separate unit):
// Persist device-only Keychain installation ID + 32-byte possession secret BEFORE enrollment.
// Persist ONE atomic device-only state tagged Stable / PutUnknown / Preparing / CommitUnknown
// / LoggedOut. Preparing holds at most two possible anchors + one proposed request/deadline.
// A positive prepare replaces that entire request with CommitUnknown: matched source + target
// operation/body/capability/deadline and local session epoch. Discard the old candidate array;
// never retain both the old preparation and the new commit state. LoggedOut keeps only the
// at-most-two possible anchors and outstanding deadline, alongside the stable install proof.
// Same-owner uncertain PUT starts with acknowledged P0 + pending P1; revoke that session
// authoritatively before cross-session recovery (offline logout drops tickets/credentials NOW,
// retaining only install proof and bounded recovery state; recovery can wait).
// Before preparing another target, wait the previously persisted preparation deadline. The
// server refuses a competing live reservation, rejects expired prepare/commit packets and CAS
// fences an already-running old commit. Waiting does NOT prevent local logout. No old bearer
// is retained. Never renew a superseded preparation's deadline or dispatch from its local epoch.
// POST /transfer/prepare with both durable candidates in ONE request. On lost response there
// is still no new possible binding; keep the same candidates. Retry the identical request while
// live, or wait its deadline before a new attempt. Do not use a mutating probe or third anchor.
// On positive response, atomically persist matched source + proposed target + exact capability
// BEFORE POST /transfer. Lost commit now has exactly source/target outcomes. Another logout
// repeats this same machine, never appends history. Bound each recovery step to one prepare and
// one commit; timeouts leave that step pending for later explicit retry, no automatic retry loop.
// A stale response cannot replace a newer durable epoch or restore tickets after logout.
// Commit retry only recovers its own binding receipt (including after 410); it does not renew
// or reactivate anything. Reconcile under the current session to check active/replacement state.
// Provider rejection survives DELETE and preparation; wait for a real changed PushKit token.
// After purge/uncommitted initial enrollment, create-only PUT is a separate durable operation
// after old authority is fenced; an occupied install conflicts. No stable-key reset/counter probe.

// U2 must isolate this recoverable failure from the legacy calling path. No inner DB error or identifiers.
public sealed class NqrbVoipUnavailableException() : Exception("NQRB VoIP storage or eligibility temporarily unavailable.");

public interface INqrbVoipRegistrations
{
    Task<NqrbVoipRegistrationResult> PutAsync(NqrbVoipSession session, PutNqrbVoipRegistration request, CancellationToken cancellationToken);
    Task<NqrbVoipRegistrationResult> DeleteAsync(NqrbVoipSession session, DeleteNqrbVoipRegistration request, CancellationToken cancellationToken);
    Task<NqrbVoipReconciliationResult> ReconcileAsync(NqrbVoipSession session, ReconcileNqrbVoipRegistration request, CancellationToken cancellationToken);
    Task<NqrbVoipRegistrationResult> TransferAsync(NqrbVoipSession session, TransferNqrbVoipRegistration request, CancellationToken cancellationToken);
    Task<NqrbVoipTransferPreparationResult> PrepareTransferAsync(NqrbVoipSession session, PrepareNqrbVoipTransfer request, CancellationToken cancellationToken);
}

// U2 must pass the original server-authored Offered notification, never client recipient input.
public sealed record NqrbVoipTarget(Guid RegistrationId, long Generation);
public sealed record NqrbVoipClaim(Guid Id, Guid CallId, Guid RegistrationId, long Generation, DateTimeOffset DeadlineUtc);

// Never serialize/log this object. It exists only between one-shot send preparation and APNs HTTP.
public sealed class NqrbVoipSendTarget(string token, string environment, string topic, NqrbVoipClaim claim)
{
    [JsonIgnore] public string Token { get; } = token;
    [JsonIgnore] public string Environment { get; } = environment;
    [JsonIgnore] public string Topic { get; } = topic;
    [JsonIgnore] public NqrbVoipClaim Claim { get; } = claim;
    public override string ToString() => nameof(NqrbVoipSendTarget);
}

public interface INqrbVoipOffers
{
    Task<IReadOnlyList<NqrbVoipTarget>> ResolveAsync(IncomingCallNotification offer, CancellationToken cancellationToken);
    Task<NqrbVoipClaim?> TryClaimAsync(IncomingCallNotification offer, NqrbVoipTarget target, CancellationToken cancellationToken);
    // At most one caller receives token material. An uncertain send is never retryable.
    // Call immediately before HTTP; no database lock is retained across HTTP.
    Task<NqrbVoipSendTarget?> PrepareSendAsync(NqrbVoipClaim claim, CancellationToken cancellationToken);
    Task<bool> InvalidateAsync(NqrbVoipClaim sentClaim, DateTimeOffset? providerInvalidatedAtUtc, CancellationToken cancellationToken);
    Task<int> PruneClaimsAsync(CancellationToken cancellationToken);
}

// Local capability snapshot only: no network, key loading, token reads or storage access.
// True describes a usable server-configured route, never APNs delivery or presentation.
public interface INqrbVoipDeliveryReadiness
{
    bool IsReady(string deploymentProfile);
}

// Server-only coarse enrollment/profile check, before constructing any optional store,
// Identity adapter or secret-bearing delivery service. No queries or credential material.
public interface INqrbVoipEnrollmentReadiness
{
    bool IsEnabledFor(string deploymentProfile);
}

public sealed class UnavailableNqrbVoipDeliveryReadiness : INqrbVoipDeliveryReadiness
{
    public bool IsReady(string deploymentProfile) => false;
}

public sealed class NqrbVoipRegistrationOptions
{
    public const string SectionName = "NqrbVoip:Registration";
    public bool Enabled { get; set; }
    // Deployment latch: set only after schema provisioning; retain true on feature rollback.
    // Never-provisioned installations leave this false and make no new-table cleanup queries.
    public bool StorageProvisioned { get; set; }
    // Only these server-selected profiles exist: Development / Production.
    public string DeploymentProfile { get; set; } = "";
    // Deployment must verify the API's existing DataProtection durable, protected keyring first.
    public bool DurableKeyRingReady { get; set; }
    // Stable 32-byte HMAC key supplied by the approved external secret provider at rollout.
    // Never commit it; rotation requires a separately reviewed fingerprint migration.
    [JsonIgnore] public string FingerprintKeyBase64 { get; set; } = "";
    public override string ToString() => nameof(NqrbVoipRegistrationOptions);
}
