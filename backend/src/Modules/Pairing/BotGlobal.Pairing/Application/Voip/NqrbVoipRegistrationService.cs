using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Data.Common;
using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using BotGlobal.Pairing.Domain;
using BotGlobal.Pairing.Infrastructure.Persistence;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using Npgsql;

namespace BotGlobal.Pairing.Application.Voip;

internal sealed class NqrbVoipRegistrationService(PairingDbContext db,
    INqrbVoipSessionEligibility eligibility, IPlatformClientApplicationResolver applications,
    IDataProtectionProvider protection, IOptions<NqrbVoipRegistrationOptions> options, TimeProvider clock)
    : INqrbVoipRegistrations, INqrbVoipOffers
{
    private const int MaxTargets = 8;
    private const int ScanPageSize = 16;
    private const int MaxScanned = 128;
    private static readonly TimeSpan RegistrationLifetime = TimeSpan.FromDays(30);
    private static readonly TimeSpan MaxOfferLifetime = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan ServerOfferLifetime = TimeSpan.FromSeconds(45);
    private IQueryable<NqrbVoipRegistration> Registrations => db.Set<NqrbVoipRegistration>().AsNoTracking();
    private IQueryable<NqrbVoipOfferClaim> Claims => db.Set<NqrbVoipOfferClaim>().AsNoTracking();
    private long Now => clock.GetUtcNow().ToUnixTimeMilliseconds();

    public async Task<NqrbVoipRegistrationResult> PutAsync(NqrbVoipSession session,
        PutNqrbVoipRegistration request, CancellationToken ct)
    {
        try { return await PutCoreAsync(session, request, ct); }
        catch (DbUpdateConcurrencyException) { return Conflict(); }
        catch (DbUpdateException error) when (ExpectedUnique(error, registration: true)) { return Conflict(); }
        catch (Exception error) when (StorageError(error)) { return Result(NqrbVoipRegistrationStatus.Unavailable); }
    }

    private async Task<NqrbVoipRegistrationResult> PutCoreAsync(NqrbVoipSession session,
        PutNqrbVoipRegistration request, CancellationToken ct)
    {
        if (!TryProfile(out var profile)) return Result(NqrbVoipRegistrationStatus.Unavailable);
        if (!ValidOperation(request.InstallationId, request.OperationId, request.ExpectedGeneration) ||
            !TryProof(request.PossessionSecret, out var proof) || !TryToken(request.Token, out var token) ||
            (request.RegistrationId is null ? request.ExpectedGeneration != 0 || request.Rebind :
                request.RegistrationId == Guid.Empty || request.ExpectedGeneration < 1))
            return Result(NqrbVoipRegistrationStatus.Invalid);
        if (!await eligibility.IsEligibleAsync(session, ct)) return Result(NqrbVoipRegistrationStatus.Ineligible);

        var row = await Registrations.SingleOrDefaultAsync(x => x.InstallationId == request.InstallationId &&
            x.Environment == profile.Environment && x.Topic == profile.Topic, ct);
        var fingerprint = Digest(profile, "token", token);
        var operation = Digest(profile, "put", request.InstallationId, session.SessionId, session.MembershipId,
            session.ApplicationId, session.SubjectId, request.RegistrationId, request.ExpectedGeneration, request.Rebind, fingerprint);
        if (row is not null)
        {
            if (!CryptographicOperations.FixedTimeEquals(row.ProofDigest, proof)) return Conflict();
            if (row.LastOperationId == request.OperationId)
                return row.Active && row.ExpiresAtUnixMs > Now && SameOwner(row, session) && row.LastOperationDigest == operation
                    ? Success(row) : Conflict();
            // Numeric CAS is concurrency control, never ownership authority. All session/owner
            // changes use prepare/commit, even Rebind=true and same-account fresh logins.
            if (row.Id != request.RegistrationId || row.Generation != request.ExpectedGeneration ||
                !SameOwner(row, session) || row.BindingSealed) return Conflict();
            // A provider-invalidated token cannot be renewed just by reconciling its version.
            if (row.TokenRejected && row.TokenFingerprint == fingerprint) return Conflict();
        }
        else
        {
            if (request.RegistrationId is not null) return Conflict();
            row = new NqrbVoipRegistration { Id = Guid.NewGuid(), InstallationId = request.InstallationId,
                ProofDigest = proof, Environment = profile.Environment, Topic = profile.Topic };
        }

        // Serialize against account purge before validating Identity again. The lock survives all
        // awaits through commit. A crash/cancel rolls back; deletion either precedes this check or
        // waits and purges the committed row. No durable identifying tombstone is necessary.
        await using var transaction = await NqrbVoipAccountWrite.BeginAsync(db, session.ApplicationId, session.MembershipId, ct);
        if (!await eligibility.IsEligibleAsync(session, ct)) return Result(NqrbVoipRegistrationStatus.Ineligible);
        if (row.Generation == 0) db.Add(row); else db.Attach(row);
        Bind(row, session, profile, token, fingerprint, request.OperationId, operation);
        try { await db.SaveChangesAsync(ct); }
        finally { db.Entry(row).State = EntityState.Detached; }
        // Do not let an aborted HTTP request suppress the post-persistence authority check.
        // Ineligible or failed checks roll back the entire exact write (including first insert).
        if (!await eligibility.IsEligibleAsync(session, CancellationToken.None)) return Result(NqrbVoipRegistrationStatus.Ineligible);
        ct.ThrowIfCancellationRequested();
        await transaction.CommitAsync(ct);
        return Success(row);
    }

    public async Task<NqrbVoipTransferPreparationResult> PrepareTransferAsync(NqrbVoipSession session,
        PrepareNqrbVoipTransfer request, CancellationToken ct)
    {
        try { return await PrepareTransferCoreAsync(session, request, ct); }
        catch (DbUpdateConcurrencyException) { return new(NqrbVoipRegistrationStatus.Conflict); }
        catch (Exception error) when (StorageError(error)) { return new(NqrbVoipRegistrationStatus.Unavailable); }
    }

    private async Task<NqrbVoipTransferPreparationResult> PrepareTransferCoreAsync(NqrbVoipSession session,
        PrepareNqrbVoipTransfer request, CancellationToken ct)
    {
        if (!TryProfile(out var profile)) return new(NqrbVoipRegistrationStatus.Unavailable);
        if (!ValidOperation(request.InstallationId, request.OperationId, 0) ||
            request.Candidates is not { Length: >= 1 and <= 2 } ||
            request.Candidates.Any(x => x == Guid.Empty || x == request.OperationId) ||
            request.Candidates.Distinct().Count() != request.Candidates.Length ||
            request.DeadlineUnixMs <= Now || request.DeadlineUnixMs > Now + 30_000 ||
            !TryProof(request.PossessionSecret, out var proof) || !TryToken(request.Token, out var token))
            return new(NqrbVoipRegistrationStatus.Invalid);
        if (!await eligibility.IsEligibleAsync(session, ct)) return new(NqrbVoipRegistrationStatus.Ineligible);
        var row = await Registrations.SingleOrDefaultAsync(x => x.InstallationId == request.InstallationId &&
            x.Environment == profile.Environment && x.Topic == profile.Topic, ct);
        if (row is null || !CryptographicOperations.FixedTimeEquals(row.ProofDigest, proof) || SameOwner(row, session))
            return new(NqrbVoipRegistrationStatus.Conflict);
        var matched = request.Candidates.FirstOrDefault(x => row.BindingOperationDigest == BindingDigest(profile, row.InstallationId, x));
        var fingerprint = Digest(profile, "token", token);
        if (matched == Guid.Empty || row.Generation == long.MaxValue || row.PreparationVersion == long.MaxValue ||
            (row.TokenRejected && row.TokenFingerprint == fingerprint)) return new(NqrbVoipRegistrationStatus.Conflict);
        var operation = TransferDigest(profile, session, row.InstallationId, matched, fingerprint);
        // Include the complete prepare request: retries cannot change candidates, deadline or body.
        var prepareDigest = Digest(profile, "prepare", operation, request.OperationId, request.DeadlineUnixMs,
            string.Join(",", request.Candidates));
        await using var transaction = await NqrbVoipAccountWrite.BeginAsync(db, session.ApplicationId, session.MembershipId, ct);
        if (!await eligibility.IsEligibleAsync(session, ct)) return new(NqrbVoipRegistrationStatus.Ineligible);
        if (!row.HolderReleased && await eligibility.IsEligibleAsync(Authority(row), ct)) return new(NqrbVoipRegistrationStatus.Conflict);
        if (row.BindingSealed && row.PreparationDeadlineUnixMs > Now)
        {
            // Even an ineligible current source does not authorize replacing a different uncertain
            // target. Its fixed deadline fences delayed commits AND delayed prepare retries.
            var pending = ReadPreparation(row.ProtectedPreparation, profile);
            if (pending is null || pending.PrepareDigest != prepareDigest || pending.Generation != row.Generation ||
                pending.Target != TargetDigest(profile, session) || pending.DeadlineUnixMs <= Now)
                return new(NqrbVoipRegistrationStatus.Conflict);
            return new(NqrbVoipRegistrationStatus.Success, new() { MatchedCandidate = matched, Capability = row.ProtectedPreparation });
        }
        var capsule = new PreparationCapsule(row.Id, row.Generation, row.PreparationVersion + 1,
            row.BindingOperationDigest, TargetDigest(profile, session), operation, prepareDigest, request.OperationId,
            Convert.ToHexString(proof), request.DeadlineUnixMs);
        var capability = PreparationProtector(profile).Protect(JsonSerializer.Serialize(capsule));
        db.Attach(row);
        row.PreparationVersion++;
        row.BindingSealed = true;
        row.PreparationDeadlineUnixMs = request.DeadlineUnixMs;
        row.ProtectedPreparation = capability;
        try { await db.SaveChangesAsync(ct); }
        finally { db.Entry(row).State = EntityState.Detached; }
        if (!await eligibility.IsEligibleAsync(session, CancellationToken.None)) return new(NqrbVoipRegistrationStatus.Ineligible);
        if (Now >= request.DeadlineUnixMs) return new(NqrbVoipRegistrationStatus.Conflict);
        ct.ThrowIfCancellationRequested();
        await transaction.CommitAsync(ct);
        return new(NqrbVoipRegistrationStatus.Success, new() { MatchedCandidate = matched, Capability = capability });
    }

    public async Task<NqrbVoipRegistrationResult> TransferAsync(NqrbVoipSession session,
        TransferNqrbVoipRegistration request, CancellationToken ct)
    {
        try { return await TransferCoreAsync(session, request, ct); }
        catch (DbUpdateConcurrencyException) { return Conflict(); }
        catch (DbUpdateException error) when (ExpectedUnique(error, registration: true)) { return Conflict(); }
        catch (Exception error) when (StorageError(error)) { return Result(NqrbVoipRegistrationStatus.Unavailable); }
    }

    private async Task<NqrbVoipRegistrationResult> TransferCoreAsync(NqrbVoipSession session,
        TransferNqrbVoipRegistration request, CancellationToken ct)
    {
        if (!TryProfile(out var profile)) return Result(NqrbVoipRegistrationStatus.Unavailable);
        if (!ValidOperation(request.InstallationId, request.OperationId, 0) ||
            request.PredecessorOperationId == Guid.Empty || request.PredecessorOperationId == request.OperationId ||
            !TryProof(request.PossessionSecret, out var proof) || !TryToken(request.Token, out var token))
            return Result(NqrbVoipRegistrationStatus.Invalid);
        if (!await eligibility.IsEligibleAsync(session, ct)) return Result(NqrbVoipRegistrationStatus.Ineligible);
        var capsule = ReadPreparation(request.PreparationCapability, profile);
        if (capsule is null || capsule.Target != TargetDigest(profile, session) || capsule.DeadlineUnixMs <= Now ||
            capsule.OperationId != request.OperationId || capsule.Proof != Convert.ToHexString(proof)) return Conflict();
        var row = await Registrations.SingleOrDefaultAsync(x => x.InstallationId == request.InstallationId &&
            x.Environment == profile.Environment && x.Topic == profile.Topic, ct);
        if (row is null || !CryptographicOperations.FixedTimeEquals(row.ProofDigest, proof)) return Conflict();
        var fingerprint = Digest(profile, "token", token);
        var operation = TransferDigest(profile, session, request.InstallationId, request.PredecessorOperationId, fingerprint);
        if (capsule.OperationDigest != operation || capsule.Id != row.Id ||
            row.ProtectedPreparation != request.PreparationCapability || row.PreparationVersion != capsule.Version) return Conflict();
        // A lost commit followed by DELETE/410 may recover the same binding receipt without
        // reactivating it or erasing token rejection. No other session can read this receipt.
        if (SameOwner(row, session) && row.BindingOperationDigest == BindingDigest(profile, row.InstallationId, request.OperationId))
            return Success(row);
        if (row.BindingOperationDigest != BindingDigest(profile, request.InstallationId, request.PredecessorOperationId) ||
            row.BindingOperationDigest != capsule.Source || row.Generation != capsule.Generation || !row.BindingSealed ||
            row.Generation == long.MaxValue || SameOwner(row, session) ||
            (row.TokenRejected && row.TokenFingerprint == fingerprint)) return Conflict();

        // Same new-account transaction/eligibility fence as PUT and account purge. The snapshot
        // carries the true server generation; EF's concurrency predicate is one exact CAS. Any
        // provider/logout/rebind/purge after the read loses the CAS, without deleting its successor.
        await using var transaction = await NqrbVoipAccountWrite.BeginAsync(db, session.ApplicationId, session.MembershipId, ct);
        if (!await eligibility.IsEligibleAsync(session, ct)) return Result(NqrbVoipRegistrationStatus.Ineligible);
        if (!row.HolderReleased && await eligibility.IsEligibleAsync(Authority(row), ct)) return Conflict();
        db.Attach(row);
        Bind(row, session, profile, token, fingerprint, request.OperationId, operation);
        try { await db.SaveChangesAsync(ct); }
        finally { db.Entry(row).State = EntityState.Detached; }
        if (!await eligibility.IsEligibleAsync(session, CancellationToken.None)) return Result(NqrbVoipRegistrationStatus.Ineligible);
        if (Now >= capsule.DeadlineUnixMs) return Conflict();
        ct.ThrowIfCancellationRequested();
        await transaction.CommitAsync(ct);
        return Success(row);
    }

    private void Bind(NqrbVoipRegistration row, NqrbVoipSession session, Profile profile, string token,
        string fingerprint, Guid operationId, string operation)
    {
        row.ApplicationId = session.ApplicationId;
        row.MembershipId = session.MembershipId;
        row.SessionId = session.SessionId;
        row.SubjectId = session.SubjectId;
        row.Generation++;
        row.TokenGeneration = row.Generation;
        row.BindingOperationDigest = BindingDigest(profile, row.InstallationId, operationId);
        row.HolderReleased = false;
        row.BindingSealed = false;
        row.TokenFingerprint = fingerprint;
        row.ProtectedToken = Protector(row).Protect(token);
        row.RegisteredAtUnixMs = Now;
        row.ExpiresAtUnixMs = clock.GetUtcNow().Add(RegistrationLifetime).ToUnixTimeMilliseconds();
        row.Active = true;
        row.TokenRejected = false;
        row.LastOperationId = operationId;
        row.LastOperationDigest = operation;
    }

    private static string BindingDigest(Profile profile, Guid installation, Guid operation) =>
        Digest(profile, "binding", installation, operation);

    private static string TransferDigest(Profile profile, NqrbVoipSession session, Guid installation,
        Guid predecessor, string fingerprint) => Digest(profile, "transfer", installation, session.SessionId,
        session.MembershipId, session.ApplicationId, session.SubjectId, predecessor, fingerprint);
    private static string TargetDigest(Profile profile, NqrbVoipSession session) => Digest(profile, "target",
        session.SessionId, session.MembershipId, session.ApplicationId, session.SubjectId);
    private IDataProtector PreparationProtector(Profile profile) => protection.CreateProtector(
        "BotGlobal.NqrbVoip.Preparation.v1", profile.Environment, profile.Topic);
    private PreparationCapsule? ReadPreparation(string? value, Profile profile)
    {
        if (value is null || value.Length is < 1 or > 4096) return null;
        try { return JsonSerializer.Deserialize<PreparationCapsule>(PreparationProtector(profile).Unprotect(value)); }
        catch (Exception error) when (error is CryptographicException or FormatException or JsonException) { return null; }
    }
    private sealed record PreparationCapsule(Guid Id, long Generation, long Version, string Source,
        string Target, string OperationDigest, string PrepareDigest, Guid OperationId, string Proof, long DeadlineUnixMs)
    {
        public override string ToString() => nameof(PreparationCapsule);
    }

    public async Task<NqrbVoipRegistrationResult> DeleteAsync(NqrbVoipSession session,
        DeleteNqrbVoipRegistration request, CancellationToken ct)
    {
        try { return await DeleteCoreAsync(session, request, ct); }
        catch (Exception error) when (StorageError(error)) { return Result(NqrbVoipRegistrationStatus.Unavailable); }
    }

    private async Task<NqrbVoipRegistrationResult> DeleteCoreAsync(NqrbVoipSession session,
        DeleteNqrbVoipRegistration request, CancellationToken ct)
    {
        if (!TryProfile(out var profile)) return Result(NqrbVoipRegistrationStatus.Unavailable);
        if (!ValidOperation(request.InstallationId, request.OperationId, request.ExpectedGeneration) ||
            request.RegistrationId == Guid.Empty || request.ExpectedGeneration < 1 ||
            !TryProof(request.PossessionSecret, out var proof)) return Result(NqrbVoipRegistrationStatus.Invalid);
        if (!await eligibility.IsEligibleAsync(session, ct)) return Result(NqrbVoipRegistrationStatus.Ineligible);
        var row = await Registrations.SingleOrDefaultAsync(x => x.Id == request.RegistrationId &&
            x.InstallationId == request.InstallationId && x.Environment == profile.Environment && x.Topic == profile.Topic, ct);
        if (row is null || !SameOwner(row, session) || !CryptographicOperations.FixedTimeEquals(row.ProofDigest, proof))
            return Conflict();
        var operation = Digest(profile, "delete", request.InstallationId, session.SessionId, session.MembershipId,
            session.ApplicationId, session.SubjectId, request.RegistrationId, request.ExpectedGeneration);
        if (row.LastOperationId == request.OperationId)
            return !row.Active && row.LastOperationDigest == operation ? Success(row) : Conflict();
        if (row.Generation != request.ExpectedGeneration) return Conflict();
        var changed = await db.Set<NqrbVoipRegistration>().Where(x => x.Id == row.Id && x.Generation == row.Generation)
            .ExecuteUpdateAsync(s => s.SetProperty(x => x.Active, false).SetProperty(x => x.ProtectedToken, "")
                .SetProperty(x => x.HolderReleased, true)
                .SetProperty(x => x.Generation, x => x.Generation + 1)
                .SetProperty(x => x.LastOperationId, request.OperationId).SetProperty(x => x.LastOperationDigest, operation), ct);
        row.Generation++;
        return changed == 1 ? Success(row) : Conflict();
    }

    public async Task<NqrbVoipReconciliationResult> ReconcileAsync(NqrbVoipSession session,
        ReconcileNqrbVoipRegistration request, CancellationToken ct)
    {
        try
        {
            if (!TryProfile(out var profile)) return new(NqrbVoipRegistrationStatus.Unavailable);
            if (request.InstallationId == Guid.Empty || request.RegistrationId == Guid.Empty ||
                !TryProof(request.PossessionSecret, out var proof)) return new(NqrbVoipRegistrationStatus.Invalid);
            if (!await eligibility.IsEligibleAsync(session, ct)) return new(NqrbVoipRegistrationStatus.Ineligible);
            var row = await Registrations.SingleOrDefaultAsync(x => (!request.RegistrationId.HasValue || x.Id == request.RegistrationId) &&
                x.InstallationId == request.InstallationId && x.Environment == profile.Environment && x.Topic == profile.Topic, ct);
            if (row is null || !SameOwner(row, session) || !CryptographicOperations.FixedTimeEquals(row.ProofDigest, proof))
                return new(NqrbVoipRegistrationStatus.Conflict);
            // This is read-only recovery, never reactivation or a write authority token.
            return new(NqrbVoipRegistrationStatus.Success, new(Success(row).Receipt!, row.Active && row.ExpiresAtUnixMs > Now,
                row.TokenRejected, row.LastOperationId == Guid.Empty ? null : row.LastOperationId));
        }
        catch (Exception error) when (StorageError(error)) { return new(NqrbVoipRegistrationStatus.Unavailable); }
    }

    // U2 read-only admission seam. Reuse the send path's exact binding/session filter;
    // never manufacture an offer/claim or decrypt a token to answer reachability.
    internal async Task<IReadOnlySet<Guid>> FindReachableMembershipsAsync(
        IReadOnlyCollection<CallingParticipantDescriptor> participants, CancellationToken ct)
    {
        if (participants.Count == 0 || !TryProfile(out var profile)) return new HashSet<Guid>();
        var app = await applications.FindByClientKeyAsync(BotGlobalApplications.Nqrb, ct);
        if (app is not { IsActive: true, ClientKey: BotGlobalApplications.Nqrb }) return new HashSet<Guid>();
        var result = new HashSet<Guid>();
        // Bound grouping memory, but give every subject its own send-discovery budget.
        // A different recipient's rows must never consume this recipient's scan.
        foreach (var batch in participants.Where(p => p.ApplicationKey == BotGlobalApplications.Nqrb && p.IsActive &&
            p.MembershipId != Guid.Empty && !string.IsNullOrWhiteSpace(p.SubjectId) && p.SubjectId.Length <= 160)
            .DistinctBy(p => (p.MembershipId, p.SubjectId)).Chunk(64))
        {
            ct.ThrowIfCancellationRequested();
            foreach (var recipient in batch.GroupBy(p => p.SubjectId, StringComparer.Ordinal))
            {
                var rows = await DiscoverRecipientAsync(app.PlatformClientId, recipient.Key, profile, ct);
                // Partial positives are not authoritative when real Resolve would exhaust.
                // Only this subject is unavailable; independent completed proofs survive.
                if (rows is null) continue;
                var members = recipient.Select(p => p.MembershipId).ToHashSet();
                foreach (var row in rows)
                    if (members.Contains(row.MembershipId) && row.SubjectId == recipient.Key)
                        result.Add(row.MembershipId);
            }
        }
        return result;
    }

    public async Task<IReadOnlyList<NqrbVoipTarget>> ResolveAsync(IncomingCallNotification offer, CancellationToken ct)
    {
        try { return await ResolveCoreAsync(offer, ct); }
        catch (Exception error) when (StorageError(error)) { throw new NqrbVoipUnavailableException(); }
    }

    private async Task<IReadOnlyList<NqrbVoipTarget>> ResolveCoreAsync(IncomingCallNotification offer, CancellationToken ct)
    {
        if (!ValidOffer(offer) || !TryProfile(out var profile)) return [];
        var app = await applications.FindByClientKeyAsync(BotGlobalApplications.Nqrb, ct);
        if (app is not { IsActive: true }) return [];
        var rows = await DiscoverRecipientAsync(app.PlatformClientId, offer.RecipientSubjectId, profile, ct);
        if (rows is null) throw new NqrbVoipUnavailableException();
        return rows.Select(row => new NqrbVoipTarget(row.Id, row.Generation)).ToList();
    }

    // Same ordered, read-only proof for directory admission and actual send resolution.
    // null means incomplete discovery, not absence and not usable partial targets.
    private async Task<List<NqrbVoipRegistration>?> DiscoverRecipientAsync(Guid applicationId,
        string subjectId, Profile profile, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var now = Now;
        var query = Registrations.Where(x => x.ApplicationId == applicationId &&
            x.SubjectId == subjectId && x.Environment == profile.Environment && x.Topic == profile.Topic &&
            x.Active && x.ExpiresAtUnixMs > now);
        var result = new List<NqrbVoipRegistration>();
        long? lastTime = null;
        var lastId = Guid.Empty;
        for (var scanned = 0; scanned < MaxScanned; scanned += ScanPageSize)
        {
            var page = await query.Where(x => !lastTime.HasValue || x.RegisteredAtUnixMs < lastTime.Value ||
                    (x.RegisteredAtUnixMs == lastTime.Value && x.Id.CompareTo(lastId) > 0))
                .OrderByDescending(x => x.RegisteredAtUnixMs).ThenBy(x => x.Id).Take(ScanPageSize).ToListAsync(ct);
            foreach (var row in page)
            {
                var eligible = await EligibleRowAsync(row.Id, row.Generation, profile, ct);
                if (eligible is not null) result.Add(eligible);
                if (result.Count == MaxTargets) return result;
            }
            if (page.Count < ScanPageSize) return result;
            lastTime = page[^1].RegisteredAtUnixMs;
            lastId = page[^1].Id;
        }
        if (await query.AnyAsync(x => x.RegisteredAtUnixMs < lastTime ||
            (x.RegisteredAtUnixMs == lastTime && x.Id.CompareTo(lastId) > 0), ct))
            return null; // Incomplete scan is not authoritative absence.
        return result;
    }

    public async Task<NqrbVoipClaim?> TryClaimAsync(IncomingCallNotification offer, NqrbVoipTarget target, CancellationToken ct)
    {
        try { return await TryClaimCoreAsync(offer, target, ct); }
        catch (DbUpdateException error) when (ExpectedUnique(error, registration: false) || ExpectedClaimForeignKey(error)) { return null; }
        catch (Exception error) when (StorageError(error)) { throw new NqrbVoipUnavailableException(); }
    }

    private async Task<NqrbVoipClaim?> TryClaimCoreAsync(IncomingCallNotification offer, NqrbVoipTarget target, CancellationToken ct)
    {
        if (!ValidOffer(offer) || !TryProfile(out var profile)) return null;
        var row = await EligibleRowAsync(target.RegistrationId, target.Generation, profile, ct);
        if (row is null || row.SubjectId != offer.RecipientSubjectId || !ValidOffer(offer)) return null;
        var deadline = Math.Min(offer.ExpiresAtUtc.ToUnixTimeMilliseconds(), clock.GetUtcNow().Add(MaxOfferLifetime).ToUnixTimeMilliseconds());
        var claim = new NqrbVoipOfferClaim { Id = Guid.NewGuid(), CallId = offer.CallId,
            RegistrationId = row.Id, Generation = row.Generation, DeadlineUnixMs = deadline,
            PruneAfterUnixMs = offer.ExpiresAtUtc.AddDays(1).ToUnixTimeMilliseconds() };
        db.Add(claim);
        try { await db.SaveChangesAsync(ct); }
        finally { db.Entry(claim).State = EntityState.Detached; }
        // Even if registration changed during insertion, the unique tombstone stays: no ambiguous resend.
        if (await EligibleRowAsync(row.Id, row.Generation, profile, ct) is null || !ValidOffer(offer)) return null;
        return Handle(claim);
    }

    public async Task<NqrbVoipSendTarget?> PrepareSendAsync(NqrbVoipClaim handle, CancellationToken ct)
    {
        try { return await PrepareSendCoreAsync(handle, ct); }
        catch (Exception error) when (StorageError(error)) { throw new NqrbVoipUnavailableException(); }
    }

    private async Task<NqrbVoipSendTarget?> PrepareSendCoreAsync(NqrbVoipClaim handle, CancellationToken ct)
    {
        if (!TryProfile(out var profile) || handle.DeadlineUtc.ToUnixTimeMilliseconds() <= Now) return null;
        var claim = await ExactClaim(handle).SingleOrDefaultAsync(ct);
        if (claim is null || claim.SendStarted) return null;
        var row = await EligibleRowAsync(claim.RegistrationId, claim.Generation, profile, ct);
        if (row is null) return null;
        var now = Now;
        var changed = await db.Set<NqrbVoipOfferClaim>().Where(x => x.Id == claim.Id && !x.SendStarted &&
            x.DeadlineUnixMs > now && db.Set<NqrbVoipRegistration>().Any(r => r.Id == x.RegistrationId &&
                r.Generation == x.Generation && r.Active && r.ExpiresAtUnixMs > now))
            .ExecuteUpdateAsync(s => s.SetProperty(x => x.SendStarted, true), ct);
        if (changed != 1 || await EligibleRowAsync(row.Id, row.Generation, profile, ct) is null || Now >= claim.DeadlineUnixMs)
            return null;
        try { return new(Protector(row).Unprotect(row.ProtectedToken), row.Environment, row.Topic, handle); }
        catch (Exception error) when (error is CryptographicException or FormatException)
        { return null; } // Burned claim: never retry an uncertain preparation.
    }

    public async Task<bool> InvalidateAsync(NqrbVoipClaim handle, DateTimeOffset? providerInvalidatedAtUtc, CancellationToken ct)
    {
        try { return await InvalidateCoreAsync(handle, providerInvalidatedAtUtc, ct); }
        catch (Exception error) when (StorageError(error)) { throw new NqrbVoipUnavailableException(); }
    }

    private async Task<bool> InvalidateCoreAsync(NqrbVoipClaim handle, DateTimeOffset? providerInvalidatedAtUtc, CancellationToken ct)
    {
        if (!TryProfile(out var profile)) return false;
        if (!await ExactClaim(handle).AnyAsync(x => x.SendStarted, ct)) return false;
        var invalidated = providerInvalidatedAtUtc?.ToUnixTimeMilliseconds();
        // A future or older 410 timestamp is not evidence against the current registration.
        if (invalidated > Now) return false;
        return await db.Set<NqrbVoipRegistration>().Where(x => x.Id == handle.RegistrationId &&
                x.TokenGeneration == handle.Generation && x.Environment == profile.Environment && x.Topic == profile.Topic &&
                !x.TokenRejected && x.Generation < long.MaxValue &&
                (!invalidated.HasValue || x.RegisteredAtUnixMs <= invalidated.Value))
            .ExecuteUpdateAsync(s => s.SetProperty(x => x.Active, false).SetProperty(x => x.ProtectedToken, "")
                .SetProperty(x => x.TokenRejected, true)
                .SetProperty(x => x.Generation, x => x.Generation + 1)
                .SetProperty(x => x.LastOperationId, Guid.Empty).SetProperty(x => x.LastOperationDigest, ""), ct) == 1;
    }

    public async Task<int> PruneClaimsAsync(CancellationToken ct)
    {
        try { return await PruneClaimsCoreAsync(ct); }
        catch (Exception error) when (StorageError(error)) { throw new NqrbVoipUnavailableException(); }
    }

    private async Task<int> PruneClaimsCoreAsync(CancellationToken ct)
    {
        if (!TryProfile(out _)) return 0;
        var now = Now;
        var ids = await Claims.Where(x => x.PruneAfterUnixMs <= now).OrderBy(x => x.PruneAfterUnixMs)
            .Take(256).Select(x => x.Id).ToArrayAsync(ct);
        return await db.Set<NqrbVoipOfferClaim>().Where(x => ids.Contains(x.Id) && x.PruneAfterUnixMs <= now)
            .ExecuteDeleteAsync(ct);
    }

    private async Task<NqrbVoipRegistration?> EligibleRowAsync(Guid id, long generation, Profile profile, CancellationToken ct)
    {
        var now = Now;
        var row = await Registrations.SingleOrDefaultAsync(x => x.Id == id && x.Generation == generation && x.Active &&
            x.ExpiresAtUnixMs > now && x.Environment == profile.Environment && x.Topic == profile.Topic, ct);
        if (row is null || !await eligibility.IsEligibleAsync(Authority(row), ct)) return null;
        // Identity was an authority-changing await. Recheck the exact Pairing generation afterwards.
        return await Registrations.AnyAsync(x => x.Id == id && x.Generation == generation && x.Active &&
            x.ExpiresAtUnixMs > Now, ct) ? row : null;
    }

    private IQueryable<NqrbVoipOfferClaim> ExactClaim(NqrbVoipClaim h) => Claims.Where(x => x.Id == h.Id &&
        x.CallId == h.CallId && x.RegistrationId == h.RegistrationId && x.Generation == h.Generation &&
        x.DeadlineUnixMs == h.DeadlineUtc.ToUnixTimeMilliseconds());

    private IDataProtector Protector(NqrbVoipRegistration row) => protection.CreateProtector(
        "BotGlobal.NqrbVoip.Token.v1", row.Environment, row.Topic, row.Id.ToString("N"),
        row.Generation.ToString(System.Globalization.CultureInfo.InvariantCulture));
    private bool ValidOffer(IncomingCallNotification offer) => offer.ApplicationKey == BotGlobalApplications.Nqrb &&
        offer.Kind == IncomingCallNotificationKind.Offered && offer.CallId != Guid.Empty &&
        !string.IsNullOrWhiteSpace(offer.RecipientSubjectId) && offer.RecipientSubjectId.Length <= 160 &&
        offer.ExpiresAtUtc > clock.GetUtcNow() && offer.ExpiresAtUtc <= clock.GetUtcNow().Add(ServerOfferLifetime);
    private static bool ValidOperation(Guid install, Guid operation, long generation) =>
        install != Guid.Empty && operation != Guid.Empty && generation >= 0 && generation < long.MaxValue;
    private static bool SameOwner(NqrbVoipRegistration row, NqrbVoipSession s) => row.ApplicationId == s.ApplicationId &&
        row.MembershipId == s.MembershipId && row.SubjectId == s.SubjectId && row.SessionId == s.SessionId;
    private static NqrbVoipSession Authority(NqrbVoipRegistration r) => new(r.SessionId, r.MembershipId, r.ApplicationId, r.SubjectId);
    private static NqrbVoipClaim Handle(NqrbVoipOfferClaim c) => new(c.Id, c.CallId, c.RegistrationId, c.Generation,
        DateTimeOffset.FromUnixTimeMilliseconds(c.DeadlineUnixMs));
    private static NqrbVoipRegistrationResult Success(NqrbVoipRegistration r) => new(NqrbVoipRegistrationStatus.Success,
        new(r.Id, r.Generation, DateTimeOffset.FromUnixTimeMilliseconds(r.ExpiresAtUnixMs)));
    private static NqrbVoipRegistrationResult Result(NqrbVoipRegistrationStatus status) => new(status);
    private static NqrbVoipRegistrationResult Conflict() => Result(NqrbVoipRegistrationStatus.Conflict);

    private static bool TryProof(string? secret, out byte[] proof)
    {
        proof = [];
        if (secret is null || secret.Length != 44) return false;
        Span<byte> bytes = stackalloc byte[32];
        if (!Convert.TryFromBase64String(secret, bytes, out var length) || length != 32 ||
            Convert.ToBase64String(bytes) != secret) return false;
        proof = SHA256.HashData(bytes);
        CryptographicOperations.ZeroMemory(bytes);
        return true;
    }
    private static bool TryToken(string? value, out string token)
    {
        token = "";
        if (value is null || value.Length is < 32 or > 512 || value.Length % 2 != 0 ||
            !value.All(Uri.IsHexDigit)) return false;
        token = value.ToUpperInvariant();
        return true;
    }
    private bool TryProfile(out Profile profile)
    {
        profile = null!;
        var o = options.Value;
        if (!o.Enabled || !o.StorageProvisioned || !o.DurableKeyRingReady || o.FingerprintKeyBase64 is not { Length: 44 }) return false;
        var pair = o.DeploymentProfile switch
        {
            "Development" => ("sandbox", "com.botglobal.nqrb.local.voip"),
            "Production" => ("production", "com.botglobal.nqrb.voip"),
            _ => ("", "")
        };
        if (pair.Item1 == "") return false;
        var key = new byte[32];
        if (!Convert.TryFromBase64String(o.FingerprintKeyBase64, key, out var size) || size != 32) return false;
        profile = new(pair.Item1, pair.Item2, key);
        return true;
    }
    private static string Digest(Profile p, params object?[] parts)
    {
        // Length framing prevents delimiter collisions in subject identifiers.
        var values = new object?[] { "NqrbVoip.v1", p.Environment, p.Topic }.Concat(parts);
        var text = string.Concat(values.Select(x => { var s = Convert.ToString(x, System.Globalization.CultureInfo.InvariantCulture) ?? ""; return $"{s.Length}:{s}"; }));
        return Convert.ToHexString(HMACSHA256.HashData(p.Key, Encoding.UTF8.GetBytes(text)));
    }
    private sealed record Profile(string Environment, string Topic, byte[] Key);

    private static bool StorageError(Exception error) => error is DbUpdateException or DbException or NqrbVoipUnavailableException;
    private static bool ExpectedUnique(DbUpdateException error, bool registration)
    {
        if (error.InnerException is PostgresException pg)
            return pg.SqlState == PostgresErrorCodes.UniqueViolation && pg.SchemaName == "pairing" &&
                (registration ? pg.TableName == "NqrbVoipRegistrations" &&
                    pg.ConstraintName is "UX_NqrbVoip_Installation" or "UX_NqrbVoip_Token" :
                    pg.TableName == "NqrbVoipOfferClaims" && pg.ConstraintName == "UX_NqrbVoip_Offer");
        // SQLite is an isolated test provider, not a production dependency. Match its exact
        // known unique-column diagnostics; do not classify all SQLITE_CONSTRAINT as a conflict.
        if (error.InnerException is not DbException sqlite || sqlite.GetType().FullName != "Microsoft.Data.Sqlite.SqliteException") return false;
        var columns = registration ? new[] {
            "NqrbVoipRegistrations.Environment, NqrbVoipRegistrations.Topic, NqrbVoipRegistrations.InstallationId",
            "NqrbVoipRegistrations.Environment, NqrbVoipRegistrations.Topic, NqrbVoipRegistrations.TokenFingerprint" } :
            ["NqrbVoipOfferClaims.CallId, NqrbVoipOfferClaims.RegistrationId, NqrbVoipOfferClaims.Generation"];
        return columns.Any(c => sqlite.Message == $"SQLite Error 19: 'UNIQUE constraint failed: {c}'.");
    }
    private static bool ExpectedClaimForeignKey(DbUpdateException error) =>
        error.InnerException is PostgresException { SqlState: PostgresErrorCodes.ForeignKeyViolation,
            SchemaName: "pairing", TableName: "NqrbVoipOfferClaims",
            ConstraintName: "FK_NqrbVoipOfferClaims_NqrbVoipRegistrations_RegistrationId" };
}
