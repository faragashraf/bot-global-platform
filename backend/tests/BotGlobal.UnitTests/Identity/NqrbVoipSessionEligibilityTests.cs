using System.Security.Claims;
using System.Security.Cryptography;
using System.Text;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using BotGlobal.Identity.Application;
using BotGlobal.Identity.Domain;
using BotGlobal.Identity.Infrastructure.Persistence;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;

namespace BotGlobal.UnitTests.Identity;

public sealed class NqrbVoipSessionEligibilityTests
{
    [Fact]
    public async Task Real_authentication_uses_mobile_session_not_global_user_sid()
    {
        await using var fixture = await NqrbVoipIdentityFixture.CreateAsync();
        var session = await fixture.AddAsync();
        await using var db = fixture.Context();
        var authenticated = await new MobileApplicationSessionAuthenticator(db, fixture.Clock).AuthenticateAsync(session.Token, default);
        Assert.Equal(session.Authority.SessionId, authenticated!.SessionId);
        var principal = session.Principal();
        Assert.NotEqual(session.Authority.SessionId.ToString(), principal.FindFirstValue(ClaimTypes.Sid));
        Assert.Equal(session.Authority, await fixture.Reader(db).AuthenticateAsync(principal, session.Credential(), default));
    }

    [Theory]
    [InlineData("wrong-app")]
    [InlineData("guest")]
    [InlineData("inactive")]
    [InlineData("revoked")]
    [InlineData("refresh-expired")]
    [InlineData("forged-session")]
    [InlineData("forged-member")]
    [InlineData("forged-subject")]
    [InlineData("forged-application")]
    [InlineData("inactive-app")]
    public async Task Eligibility_rechecks_exact_persisted_binding(string state)
    {
        await using var f = await NqrbVoipIdentityFixture.CreateAsync();
        var session = await f.AddAsync(state == "wrong-app" ? "family-games" : "nqrb", state == "guest");
        await using var db = f.Context();
        var row = await db.MobileApplicationSessions.Include(x => x.Membership).SingleAsync();
        if (state == "inactive") row.Membership.Deactivate();
        if (state == "revoked") row.Revoke(f.Clock.GetUtcNow());
        if (state == "refresh-expired") row.Rotate(row.AccessTokenHash, row.RefreshTokenHash,
            f.Clock.GetUtcNow().AddMinutes(5), f.Clock.GetUtcNow());
        await db.SaveChangesAsync();
        if (state == "inactive-app") f.Applications.Active = false;
        var authority = state switch
        {
            "forged-session" => session.Authority with { SessionId = Guid.NewGuid() },
            "forged-member" => session.Authority with { MembershipId = Guid.NewGuid() },
            "forged-subject" => session.Authority with { SubjectId = "different" },
            "forged-application" => session.Authority with { ApplicationId = Guid.NewGuid() },
            _ => session.Authority
        };
        Assert.False(await f.Reader(db).IsEligibleAsync(authority, default));
    }

    [Fact]
    public async Task Expired_access_does_not_disable_renewable_session_but_cannot_enroll_without_authentication()
    {
        await using var f = await NqrbVoipIdentityFixture.CreateAsync();
        var session = await f.AddAsync();
        f.Clock.Now = f.Clock.Now.AddHours(1);
        await using var db = f.Context();
        Assert.True(await f.Reader(db).IsEligibleAsync(session.Authority, default));
        Assert.Null(await new MobileApplicationSessionAuthenticator(db, f.Clock).AuthenticateAsync(session.Token, default));
        Assert.Null(await f.Reader(db).AuthenticateAsync(session.Principal(), session.Credential(), default));
        var row = await db.MobileApplicationSessions.SingleAsync();
        row.Revoke(f.Clock.Now);
        await db.SaveChangesAsync();
        Assert.False(await f.Reader(db).IsEligibleAsync(session.Authority, default));
    }

    [Fact]
    public async Task Refresh_rotation_preserves_dispatch_authority_but_old_request_credential_is_rejected()
    {
        await using var f = await NqrbVoipIdentityFixture.CreateAsync();
        var session = await f.AddAsync();
        await using var db = f.Context();
        var row = await db.MobileApplicationSessions.SingleAsync();
        row.Rotate(RandomNumberGenerator.GetBytes(32), RandomNumberGenerator.GetBytes(32),
            f.Clock.Now.AddMinutes(20), f.Clock.Now.AddDays(2));
        await db.SaveChangesAsync();
        Assert.True(await f.Reader(db).IsEligibleAsync(session.Authority, default));
        Assert.Null(await f.Reader(db).AuthenticateAsync(session.Principal(), session.Credential(), default));
    }

    [Theory]
    [InlineData("missing")]
    [InlineData("unbound")]
    [InlineData("validator")]
    [InlineData("membership")]
    [InlineData("session")]
    [InlineData("subject")]
    [InlineData("scheme")]
    [InlineData("guest")]
    [InlineData("app")]
    public async Task Request_context_rejects_forged_or_incomplete_identity(string state)
    {
        await using var f = await NqrbVoipIdentityFixture.CreateAsync();
        var session = await f.AddAsync();
        var other = await f.AddAsync();
        var principal = session.Principal();
        PresenceConnectionCredential? credential = session.Credential();
        if (state == "missing") credential = null;
        if (state == "unbound") credential = new(session.Authority.SessionId, (_, _) => ValueTask.FromResult(true));
        if (state == "validator") credential = session.Credential(false);
        if (state == "membership") credential = new(session.Authority.SessionId, other.Authority.MembershipId,
            "nqrb", credential!.CredentialRevision, (_, _) => ValueTask.FromResult(true));
        if (state == "session") credential = other.Credential();
        if (state == "scheme") principal = new(new ClaimsIdentity(principal.Claims, "cookie"));
        if (state is "subject" or "guest" or "app")
        {
            var identity = (ClaimsIdentity)principal.Identity!;
            var claim = state switch { "subject" => ClaimTypes.NameIdentifier, "guest" => ApplicationIdentityDefaults.GuestClaim,
                _ => ApplicationIdentityDefaults.ApplicationKeyClaim };
            identity.RemoveClaim(identity.FindFirst(claim));
            identity.AddClaim(new(claim, state == "guest" ? "true" : "different"));
        }
        await using var db = f.Context();
        Assert.Null(await f.Reader(db).AuthenticateAsync(principal, credential, default));
    }
}

// This fixture opens only its own SQLite memory connection. No host config, real account,
// provider, bearer, secrets or external database are used.
internal sealed class NqrbVoipIdentityFixture : IAsyncDisposable
{
    private readonly SqliteConnection connection = new("Data Source=:memory:");
    private readonly ServiceProvider services = new ServiceCollection().BuildServiceProvider();
    public NqrbVoipTestClock Clock { get; } = new();
    public NqrbVoipTestApplications Applications { get; } = new();
    public static async Task<NqrbVoipIdentityFixture> CreateAsync()
    {
        var f = new NqrbVoipIdentityFixture();
        await f.connection.OpenAsync();
        await using var db = f.Context();
        await db.Database.EnsureCreatedAsync();
        return f;
    }
    public IdentityDbContext Context() => new(new DbContextOptionsBuilder<IdentityDbContext>().UseSqlite(connection).Options);
    public NqrbVoipSessionEligibility Reader(IdentityDbContext db) => new(db, Applications, services, Clock);
    public async Task<NqrbVoipTestSession> AddAsync(string app = "nqrb", bool guest = false)
    {
        await using var db = Context();
        var user = new ApplicationUser(Guid.NewGuid(), Guid.NewGuid().ToString(), "fixture@example.invalid", "Fixture");
        db.Users.Add(user);
        var member = new ApplicationMembership(Guid.NewGuid(), app, Guid.NewGuid().ToString("N"), "Fixture",
            user.Id, guest, Clock.Now);
        var token = Guid.NewGuid().ToString("N");
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(token));
        var session = new MobileApplicationSession(Guid.NewGuid(), member.Id, hash, RandomNumberGenerator.GetBytes(32),
            Clock.Now.AddMinutes(10), Clock.Now.AddDays(2), Clock.Now);
        db.AddRange(member, session);
        await db.SaveChangesAsync();
        return new(new(session.Id, member.Id, Applications.ApplicationId, member.SubjectId), token, hash, user.Id, app, guest);
    }
    public async ValueTask DisposeAsync() { await connection.DisposeAsync(); await services.DisposeAsync(); }
}

internal sealed record NqrbVoipTestSession(NqrbVoipSession Authority, string Token, byte[] Hash, Guid UserId, string App, bool Guest)
{
    public ClaimsPrincipal Principal() => new(new ClaimsIdentity([
        new Claim(ClaimTypes.NameIdentifier, Authority.SubjectId), new Claim(ClaimTypes.Sid, UserId.ToString()),
        new Claim(ApplicationIdentityDefaults.MembershipIdClaim, Authority.MembershipId.ToString()),
        new Claim(ApplicationIdentityDefaults.ApplicationKeyClaim, App),
        new Claim(ApplicationIdentityDefaults.GuestClaim, Guest ? "true" : "false")], ApplicationIdentityDefaults.Scheme));
    public PresenceConnectionCredential Credential(bool valid = true) => new(Authority.SessionId, Authority.MembershipId,
        App, Convert.ToHexString(SHA256.HashData(Hash)), (_, _) => ValueTask.FromResult(valid));
}
internal sealed class NqrbVoipTestClock : TimeProvider
{
    public DateTimeOffset Now { get; set; } = DateTimeOffset.Parse("2026-11-05T10:00:00Z");
    public override DateTimeOffset GetUtcNow() => Now;
}
internal sealed class NqrbVoipTestApplications : IPlatformClientApplicationResolver
{
    public Guid ApplicationId { get; } = Guid.NewGuid();
    public bool Active { get; set; } = true;
    public Task<PlatformClientDescriptor?> FindByClientKeyAsync(string clientKey, CancellationToken cancellationToken) =>
        Task.FromResult<PlatformClientDescriptor?>(clientKey == "nqrb" ? new(ApplicationId, clientKey, "Fixture", Active) : null);
}
