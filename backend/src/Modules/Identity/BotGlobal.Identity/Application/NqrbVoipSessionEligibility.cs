using System.Security.Claims;
using System.Security.Cryptography;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using BotGlobal.Identity.Infrastructure.Persistence;
using Microsoft.EntityFrameworkCore;

namespace BotGlobal.Identity.Application;

internal sealed class NqrbVoipSessionEligibility(IdentityDbContext db,
    IPlatformClientApplicationResolver applications, IServiceProvider services, TimeProvider clock)
    : INqrbVoipSessionEligibility
{
    public async Task<NqrbVoipSession?> AuthenticateAsync(ClaimsPrincipal principal,
        PresenceConnectionCredential? credential, CancellationToken cancellationToken)
    {
        var identities = principal.Identities.Where(x =>
            x.IsAuthenticated && x.AuthenticationType == ApplicationIdentityDefaults.Scheme).ToArray();
        var identity = identities.Length == 1 ? identities[0] : null;
        if (identity is null || credential is null || credential.SessionId == Guid.Empty ||
            credential.ApplicationKey != BotGlobalApplications.Nqrb ||
            identity.FindFirst(ApplicationIdentityDefaults.ApplicationKeyClaim)?.Value != BotGlobalApplications.Nqrb ||
            identity.FindFirst(ApplicationIdentityDefaults.GuestClaim)?.Value != "false" ||
            !Guid.TryParse(identity.FindFirst(ApplicationIdentityDefaults.MembershipIdClaim)?.Value, out var member) ||
            member != credential.MembershipId || !await credential.ValidateAsync(services, cancellationToken)) return null;

        var session = await db.MobileApplicationSessions.AsNoTracking().Include(x => x.Membership)
            .SingleOrDefaultAsync(x => x.Id == credential.SessionId, cancellationToken);
        if (session is null || session.MembershipId != member ||
            session.Membership.SubjectId != identity.FindFirst(ClaimTypes.NameIdentifier)?.Value ||
            !session.IsAccessValid(clock.GetUtcNow()) ||
            Convert.ToHexString(SHA256.HashData(session.AccessTokenHash)) != credential.CredentialRevision) return null;
        var app = await applications.FindByClientKeyAsync(BotGlobalApplications.Nqrb, cancellationToken);
        if (app is not { IsActive: true }) return null;
        var authority = new NqrbVoipSession(session.Id, member, app.PlatformClientId, session.Membership.SubjectId);
        return await IsEligibleAsync(authority, cancellationToken) ? authority : null;
    }

    public async Task<bool> IsEligibleAsync(NqrbVoipSession authority, CancellationToken cancellationToken)
    {
        if (authority.SessionId == Guid.Empty || authority.MembershipId == Guid.Empty ||
            authority.ApplicationId == Guid.Empty || string.IsNullOrWhiteSpace(authority.SubjectId)) return false;
        var app = await applications.FindByClientKeyAsync(BotGlobalApplications.Nqrb, cancellationToken);
        if (app is not { IsActive: true } || app.PlatformClientId != authority.ApplicationId) return false;
        // Read after application lookup; no tracked stale membership/session and no access-token retention.
        var session = await db.MobileApplicationSessions.AsNoTracking().Include(x => x.Membership)
            .SingleOrDefaultAsync(x => x.Id == authority.SessionId, cancellationToken);
        return session is not null && session.IsRefreshValid(clock.GetUtcNow()) &&
            session.MembershipId == authority.MembershipId && session.Membership.IsActive &&
            !session.Membership.IsGuest && session.Membership.ApplicationKey == BotGlobalApplications.Nqrb &&
            session.Membership.SubjectId == authority.SubjectId;
    }
}
