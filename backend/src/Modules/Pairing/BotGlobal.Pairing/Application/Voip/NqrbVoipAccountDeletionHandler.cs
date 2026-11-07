using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using BotGlobal.Pairing.Domain;
using BotGlobal.Pairing.Infrastructure.Persistence;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using Microsoft.EntityFrameworkCore.Storage;
using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace BotGlobal.Pairing.Application.Voip;

internal sealed class NqrbVoipAccountDeletionHandler(PairingDbContext db,
    IPlatformClientApplicationResolver applications, IOptions<NqrbVoipRegistrationOptions> options)
    : IApplicationAccountDeletionHandler
{
    public string StepName => "nqrb-voip-deletion";
    public int Order => 60;
    public bool RevokesAccess => true;
    public async Task DeleteAsync(ApplicationAccountDeletionScope scope, CancellationToken ct)
    {
        if (scope.Identity.ApplicationKey != BotGlobalApplications.Nqrb || !options.Value.StorageProvisioned) return;
        var app = await applications.FindByClientKeyAsync(BotGlobalApplications.Nqrb, ct)
            ?? throw new InvalidOperationException("NQRB application scope unavailable.");
        // The same transaction lock fences enrollment, including when no registration exists yet.
        // Identity's durable session revocation precedes this step. Failure propagates: never mark
        // a database outage as a successful privacy purge. Cancellation rolls the transaction back.
        await using var transaction = await NqrbVoipAccountWrite.BeginAsync(db, app.PlatformClientId,
            scope.Identity.MembershipId, ct);
        // Exact account predicate is evaluated at the write, including concurrent same-install rebind.
        // Claims cascade only from these registrations. Identity revokes sessions before this step.
        await db.Set<NqrbVoipRegistration>().Where(x => x.ApplicationId == app.PlatformClientId &&
            x.MembershipId == scope.Identity.MembershipId && x.SubjectId == scope.Identity.SubjectId)
            .ExecuteDeleteAsync(ct);
        await transaction.CommitAsync(ct);
    }
}

internal static class NqrbVoipAccountWrite
{
    internal static async Task<IDbContextTransaction> BeginAsync(PairingDbContext db, Guid application,
        Guid membership, CancellationToken ct)
    {
        var transaction = await db.Database.BeginTransactionAsync(ct);
        try
        {
            if (db.Database.IsNpgsql())
            {
                // Stable namespaced 64-bit account mutex, held by PostgreSQL until commit/rollback.
                // Hash collisions only serialize unrelated work; they never authorize another account.
                var hash = SHA256.HashData(Encoding.UTF8.GetBytes($"NqrbVoip.Account.v1:{application:N}:{membership:N}"));
                var key = BinaryPrimitives.ReadInt64BigEndian(hash);
                await db.Database.ExecuteSqlInterpolatedAsync($"SELECT pg_advisory_xact_lock({key})", ct);
            }
            else if (db.Database.ProviderName != "Microsoft.EntityFrameworkCore.Sqlite")
                throw new NqrbVoipUnavailableException();
            // SQLite's immediate write transaction is used only by isolated local tests.
            return transaction;
        }
        catch { await transaction.DisposeAsync(); throw; }
    }
}
