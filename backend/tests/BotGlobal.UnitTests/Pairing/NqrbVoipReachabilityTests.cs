using System.Collections.Concurrent;
using System.Data.Common;
using System.Net;
using System.Security.Cryptography;
using System.Text.Json;
using BotGlobal.Calling;
using BotGlobal.Calling.Infrastructure;
using BotGlobal.Calling.Application;
using BotGlobal.Calling.Domain;
using BotGlobal.Calling.Realtime;
using BotGlobal.Communication;
using BotGlobal.Communication.Application.MobileNotifications;
using BotGlobal.Communication.Application.MobileNotifications.Voip;
using BotGlobal.Communication.Contracts.MobileNotifications;
using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using BotGlobal.Identity.Application;
using BotGlobal.Identity.Infrastructure;
using BotGlobal.Identity.Infrastructure.Persistence;
using BotGlobal.Pairing;
using BotGlobal.Pairing.Application.Voip;
using BotGlobal.Pairing.Domain;
using BotGlobal.Pairing.Infrastructure.Persistence;
using BotGlobal.UnitTests.Identity;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.RateLimiting;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;

namespace BotGlobal.UnitTests.Pairing;

public sealed class NqrbVoipReachabilityTests
{
    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Actual_DI_skips_throwing_optional_factories_for_all_legacy_and_disabled_paths(bool communicationFirst)
    {
        var keys = 0; var transports = 0; var stores = 0; var identities = 0;
        await using var f = await VoipU2Fixture.CreateAsync(communicationFirst: communicationFirst, customize: s =>
        {
            s.AddSingleton<NqrbApnsSigningKey>(_ => { keys++; throw new InvalidOperationException("optional key"); });
            s.AddSingleton<NqrbApnsTransport>(_ => { transports++; throw new InvalidOperationException("optional transport"); });
            s.AddScoped<NqrbVoipRegistrationService>(_ => { stores++; throw new InvalidOperationException("optional store"); });
            s.AddScoped<INqrbVoipSessionEligibility>(_ => { identities++; throw new InvalidOperationException("optional identity"); });
        });
        await using (var db = f.Context())
        {
            var device = new MobileDevice(Guid.NewGuid(), f.Owner.Authority.ApplicationId, f.Owner.Authority.SubjectId,
                "android-fixture", "android", "Fixture", "1", [1, 2, 3, 4], f.Identity.Clock.Now);
            db.Add(device); db.Add(new MobilePushRegistration(device.Id, "fcm", "fixture-fcm", f.Identity.Clock.Now));
            await db.SaveChangesAsync();
        }
        foreach (var mode in new[] { "enpo", "other", "empty", "registration-disabled", "delivery-disabled", "profile" })
        {
            f.Registration.Enabled = mode != "registration-disabled";
            f.Delivery.Enabled = mode != "delivery-disabled";
            f.Delivery.DeploymentProfile = mode == "profile" ? "Production" : "Development";
            using var scope = f.Services.CreateScope();
            var resolver = scope.ServiceProvider.GetRequiredService<ICallingReachabilityResolver>();
            var app = mode == "enpo" ? "enpo" : mode == "other" ? "familygames" : "nqrb";
            var participants = mode == "empty" ? Array.Empty<CallingParticipantDescriptor>() : [f.Participant];
            var expected = await scope.ServiceProvider.GetRequiredService<BotGlobal.Pairing.Application.Calling.PairingCallingReachabilityResolver>()
                .FindReachableMembershipsAsync(app, participants, default);
            Assert.Equal(expected, await resolver.FindReachableMembershipsAsync(app, participants, default));
            if (mode is "registration-disabled" or "delivery-disabled" or "profile") Assert.Single(expected);
            if (mode is "enpo" or "other")
                Assert.Equal("incoming_call_application_unavailable", (await Assert.ThrowsAsync<InvalidOperationException>(() =>
                    f.DispatchAsync(f.Offer() with { ApplicationKey = app }))).Message);
            else if (mode != "empty") await f.DispatchAsync(f.Offer());
            // Even enabled NQRB terminal bookkeeping cannot initialize any optional service.
            await f.DispatchAsync(f.Offer() with { Kind = IncomingCallNotificationKind.Cancelled });
        }
        Assert.Equal(0, keys); Assert.Equal(0, transports); Assert.Equal(0, stores); Assert.Equal(0, identities);
        Assert.Equal(0, f.Sql.NewTableReads); Assert.Empty(f.Http.Requests);
        f.Registration.Enabled = false; f.Sql.FailLegacyReads = true;
        using (var scope = f.Services.CreateScope())
        {
            var resolver = scope.ServiceProvider.GetRequiredService<ICallingReachabilityResolver>();
            var error = await Assert.ThrowsAsync<InvalidOperationException>(() => resolver.FindReachableMembershipsAsync("nqrb", [f.Participant], default));
            Assert.Equal("legacy-read-fixture", error.Message);
        }
        f.Sql.FailLegacyReads = false; f.Legacy.Fail = true;
        Assert.Equal("legacy_fixture_failure", (await Assert.ThrowsAsync<InvalidOperationException>(() => f.DispatchAsync(f.Offer()))).Message);
        Assert.Equal(0, keys + transports + stores + identities);
    }

    [Theory]
    [InlineData(false, "key")]
    [InlineData(false, "transport")]
    [InlineData(false, "store")]
    [InlineData(false, "identity")]
    [InlineData(true, "key")]
    [InlineData(true, "transport")]
    [InlineData(true, "store")]
    [InlineData(true, "identity")]
    public async Task Enabled_optional_factory_failure_is_inside_isolation_boundary(bool communicationFirst, string failure)
    {
        var calls = 0;
        await using var f = await VoipU2Fixture.CreateAsync(communicationFirst: communicationFirst, customize: s =>
        {
            if (failure == "key") s.AddSingleton<NqrbApnsSigningKey>(_ => { calls++; throw new InvalidOperationException(); });
            if (failure == "transport") s.AddSingleton<NqrbApnsTransport>(_ => { calls++; throw new InvalidOperationException(); });
            if (failure == "store") s.AddScoped<NqrbVoipRegistrationService>(_ => { calls++; throw new InvalidOperationException(); });
            if (failure == "identity") s.AddScoped<INqrbVoipSessionEligibility>(_ => { calls++; throw new InvalidOperationException(); });
        });
        using var scope = f.Services.CreateScope();
        var resolver = scope.ServiceProvider.GetRequiredService<ICallingReachabilityResolver>();
        Assert.Equal(0, calls);
        Assert.Empty(await resolver.FindReachableMembershipsAsync("nqrb", [f.Participant], default));
        Assert.Equal(1, calls);
        await f.DispatchAsync(f.Offer()); Assert.Single(f.Legacy.Requests);
        Assert.Equal(2, calls); Assert.Empty(f.Http.Requests); Assert.Equal(0, f.Sql.NewTableReads);
    }

    [Fact]
    public async Task Real_saved_contact_directory_above_64_retains_first_and_later_VoIP_members_and_legacy_Android()
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var people = new List<NqrbVoipTestSession> { f.Owner };
        for (var i = 1; i < 129; i++) people.Add(await f.Identity.AddAsync());
        people = people.OrderBy(x => x.Authority.MembershipId).ToList();
        using var scope = f.Services.CreateScope(); var p = scope.ServiceProvider;
        await using var calls = new CallingDbContext(new DbContextOptionsBuilder<CallingDbContext>()
            .UseInMemoryDatabase("u2-large-directory-" + Guid.NewGuid()).Options);
        var contacts = new NqrbContactBookService(calls, p.GetRequiredService<ICallingAccountDirectory>(), f.Identity.Clock);
        foreach (var person in people) await contacts.AddAsync(f.Caller.Authority.MembershipId, person.Authority.MembershipId, default);
        // Both sides of the actual saved-contact ordering/batch boundary.
        await f.EnrollAsync(people[0]); await f.EnrollAsync(people[64]); await f.EnrollAsync(people[128]);
        await f.EnrollAsync(people[1]); var (_, wrong) = await f.EnrollAsync(people[2]);
        await using (var identity = f.Identity.Context())
        {
            (await identity.MobileApplicationSessions.SingleAsync(x => x.Id == people[1].Authority.SessionId)).Revoke(f.Identity.Clock.Now);
            await identity.SaveChangesAsync();
        }
        await using (var db = f.Context())
        {
            await db.Set<NqrbVoipRegistration>().Where(x => x.Id == wrong.RegistrationId)
                .ExecuteUpdateAsync(s => s.SetProperty(x => x.SubjectId, "wrong-subject"));
            // Read-only admission cannot decrypt even when ciphertext is deliberately unusable.
            await db.Set<NqrbVoipRegistration>().ExecuteUpdateAsync(s => s.SetProperty(x => x.ProtectedToken, "not-ciphertext"));
            var android = people[66];
            var device = new MobileDevice(Guid.NewGuid(), android.Authority.ApplicationId, android.Authority.SubjectId,
                "android-fixture", "android", "Fixture", "1", [1, 2, 3, 4], f.Identity.Clock.Now);
            db.Add(device); db.Add(new MobilePushRegistration(device.Id, "fcm", "fixture-fcm", f.Identity.Clock.Now));
            await db.SaveChangesAsync();
        }
        var participants = await contacts.ListCallableContactsAsync(f.Caller.Authority.MembershipId, default);
        Assert.Equal(129, participants.Count);
        var resolver = p.GetRequiredService<ICallingReachabilityResolver>();
        var adapter = new CallingPresenceAdapter(new DisconnectedPresence(), p.GetRequiredService<IPresenceSessionDirectory>(),
            new AllowObservation(), p.GetServices<ICallingReachabilityResolver>());
        foreach (var index in new[] { 0, 64, 128 })
        {
            Assert.False((await adapter.EvaluateAsync(f.Caller.Credential(), f.CallerIdentity, participants[index], default)).AuthoritativelyUnavailable);
        }
        f.Sql.ResetDiscovery();
        var builder = WebApplication.CreateEmptyBuilder(new WebApplicationOptions { EnvironmentName = "Testing" });
        builder.WebHost.UseTestServer(); builder.Services.AddRouting(); builder.Services.AddLogging(); builder.Logging.ClearProviders();
        builder.Services.AddSignalR();
        builder.Services.AddSingleton(p.GetRequiredService<ICallingParticipantDirectory>());
        builder.Services.AddSingleton(resolver); builder.Services.AddSingleton<INqrbContactBookService>(contacts);
        builder.Services.AddSingleton<IPresenceDecisionReader>(new DisconnectedPresence());
        builder.Services.AddSingleton<TimeProvider>(f.Identity.Clock); builder.Services.AddScoped(_ => f.Identity.Context());
        builder.Services.AddScoped<IMobileApplicationSessionAuthenticator, MobileApplicationSessionAuthenticator>();
        builder.Services.AddAuthentication(ApplicationIdentityDefaults.Scheme)
            .AddScheme<AuthenticationSchemeOptions, MobileApplicationAuthenticationHandler>(ApplicationIdentityDefaults.Scheme, _ => { });
        builder.Services.AddAuthorizationBuilder().AddPolicy(ApplicationIdentityPolicies.For("nqrb"), policy =>
            policy.AddAuthenticationSchemes(ApplicationIdentityDefaults.Scheme).RequireAuthenticatedUser()
                .RequireClaim(ApplicationIdentityDefaults.ApplicationKeyClaim, "nqrb"));
        builder.Services.AddRateLimiter(o => o.AddFixedWindowLimiter(CallingModule.NqrbContactInviteRateLimitPolicy,
            l => { l.PermitLimit = 100; l.Window = TimeSpan.FromMinutes(1); }));
        await using var app = builder.Build(); app.UseAuthentication(); app.UseAuthorization(); app.UseRateLimiter(); app.MapCallingModule(); await app.StartAsync();
        using var client = app.GetTestClient();
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/mobile/calling/participants?savedOnly=true")).StatusCode);
        client.DefaultRequestHeaders.Authorization = new("Bearer", f.Caller.Token);
        using var response = await client.GetAsync("/api/mobile/calling/participants?savedOnly=true"); response.EnsureSuccessStatusCode();
        using var json = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        var rows = json.RootElement.EnumerateArray().ToArray(); Assert.Equal(129, rows.Length);
        var reachable = rows.Where(x => x.GetProperty("availability").GetString() == "Reachable")
            .Select(x => x.GetProperty("membershipId").GetGuid()).ToHashSet();
        Assert.True(reachable.SetEquals(new[] { people[0], people[64], people[66], people[128] }.Select(x => x.Authority.MembershipId)));
        Assert.Equal(129, f.Sql.PageSubjects.Count);
        Assert.Equal(129, f.Sql.PageSubjects.Distinct().Count());
        // Actual EF10 commands now bind one subject, so no padded member IN parameters.
        Assert.Empty(f.Sql.MemberParameterCounts);
        Assert.All(f.Sql.ParameterCounts, n => Assert.InRange(n, 1, 12));
        Assert.NotEmpty(f.Sql.PageLimits); Assert.All(f.Sql.PageLimits, n => Assert.InRange(n, 1, 16));
        var service = p.GetRequiredService<NqrbVoipRegistrationService>();
        var expectedVoip = new[] { 0, 64, 128 }.Select(i => people[i].Authority.MembershipId).ToHashSet();
        var actualVoip = new HashSet<Guid>();
        foreach (var participant in participants)
            if ((await service.ResolveAsync(f.Offer() with { RecipientSubjectId = participant.SubjectId }, default)).Count > 0)
                actualVoip.Add(participant.MembershipId);
        Assert.True(actualVoip.SetEquals(expectedVoip));
        // Duplicates on both sides of grouping boundaries must not multiply discovery.
        f.Sql.ResetDiscovery();
        var repeated = participants.Concat(participants).Append(participants[0] with { IsActive = false })
            .Append(participants[0] with { ApplicationKey = "enpo" }).ToArray();
        Assert.True((await service.FindReachableMembershipsAsync(repeated, default)).SetEquals(expectedVoip));
        Assert.Equal(129, f.Sql.PageSubjects.Count);
        Assert.Empty(f.Http.Requests);
        await using var finalDb = f.Context(); Assert.Empty(await finalDb.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Fact]
    public async Task Actual_authenticated_directory_endpoint_uses_composite_and_reverts_to_offline_after_revocation()
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        using var scope = f.Services.CreateScope(); var p = scope.ServiceProvider;
        await using var calls = new CallingDbContext(new DbContextOptionsBuilder<CallingDbContext>()
            .UseInMemoryDatabase("u2-directory-" + Guid.NewGuid()).Options);
        var builder = WebApplication.CreateEmptyBuilder(new WebApplicationOptions { EnvironmentName = "Testing" });
        builder.WebHost.UseTestServer(); builder.Services.AddRouting(); builder.Services.AddLogging(); builder.Logging.ClearProviders();
        builder.Services.AddSignalR();
        builder.Services.AddSingleton(p.GetRequiredService<ICallingParticipantDirectory>());
        builder.Services.AddSingleton(p.GetRequiredService<ICallingReachabilityResolver>());
        builder.Services.AddSingleton<IPresenceDecisionReader>(new DisconnectedPresence());
        builder.Services.AddSingleton<INqrbContactBookService>(new NqrbContactBookService(calls,
            p.GetRequiredService<ICallingAccountDirectory>(), f.Identity.Clock));
        builder.Services.AddSingleton<TimeProvider>(f.Identity.Clock);
        builder.Services.AddScoped(_ => f.Identity.Context());
        builder.Services.AddScoped<IMobileApplicationSessionAuthenticator, MobileApplicationSessionAuthenticator>();
        builder.Services.AddAuthentication(ApplicationIdentityDefaults.Scheme)
            .AddScheme<AuthenticationSchemeOptions, MobileApplicationAuthenticationHandler>(ApplicationIdentityDefaults.Scheme, _ => { });
        builder.Services.AddAuthorizationBuilder().AddPolicy(ApplicationIdentityPolicies.For("nqrb"), policy =>
            policy.AddAuthenticationSchemes(ApplicationIdentityDefaults.Scheme).RequireAuthenticatedUser()
                .RequireClaim(ApplicationIdentityDefaults.ApplicationKeyClaim, "nqrb"));
        builder.Services.AddRateLimiter(o => o.AddFixedWindowLimiter(CallingModule.NqrbContactInviteRateLimitPolicy,
            l => { l.PermitLimit = 100; l.Window = TimeSpan.FromMinutes(1); }));
        await using var app = builder.Build();
        app.UseAuthentication(); app.UseAuthorization(); app.UseRateLimiter(); app.MapCallingModule(); await app.StartAsync();
        using var client = app.GetTestClient();
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/mobile/calling/participants")).StatusCode);
        client.DefaultRequestHeaders.Authorization = new("Bearer", f.Caller.Token);
        foreach (var expected in new[] { "Reachable", "Offline" })
        {
            using var response = await client.GetAsync("/api/mobile/calling/participants");
            response.EnsureSuccessStatusCode();
            using var json = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
            var row = Assert.Single(json.RootElement.EnumerateArray());
            Assert.Equal(f.Owner.Authority.MembershipId, row.GetProperty("membershipId").GetGuid());
            Assert.Equal(expected, row.GetProperty("availability").GetString());
            Assert.Equal("Disconnected", row.GetProperty("presenceEvidence").GetString());
            Assert.False(row.TryGetProperty("subjectId", out _));
            if (expected == "Reachable") await f.RevokeAsync();
        }
        Assert.Empty(f.Http.Requests);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Both_module_orders_register_one_composite_for_FirstOrDefault_and_GetService(bool communicationFirst)
    {
        await using var f = await VoipU2Fixture.CreateAsync(communicationFirst: communicationFirst);
        await f.EnrollAsync();
        using var scope = f.Services.CreateScope();
        var p = scope.ServiceProvider;
        var resolver = Assert.Single(p.GetServices<ICallingReachabilityResolver>());
        Assert.Same(resolver, p.GetService<ICallingReachabilityResolver>());
        Assert.IsType<NqrbVoipCallingReachabilityResolver>(resolver);
        Assert.Single(p.GetServices<IIncomingCallNotificationDispatcher>());
        Assert.IsType<NqrbVoipDeliveryReadiness>(Assert.Single(p.GetServices<INqrbVoipDeliveryReadiness>()));
        var adapter = new CallingPresenceAdapter(new DisconnectedPresence(),
            p.GetRequiredService<IPresenceSessionDirectory>(), new AllowObservation(), p.GetServices<ICallingReachabilityResolver>());
        var decision = await adapter.EvaluateAsync(f.Caller.Credential(), f.CallerIdentity, f.Participant, default);
        Assert.False(decision.AuthoritativelyUnavailable);
        Assert.Equal("background_wake_possible", decision.Evidence.SafeReason);
        Assert.Equal([f.Owner.Authority.MembershipId], await resolver.FindReachableMembershipsAsync("nqrb", [f.Participant], default));
        Assert.Empty(f.Http.Requests);
        await using var db = f.Context();
        Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
        // Corrupted encrypted material is not decrypted by the read-only reachability seam.
        await db.Set<NqrbVoipRegistration>().ExecuteUpdateAsync(s => s.SetProperty(x => x.ProtectedToken, "unreadable"));
        Assert.Single(await resolver.FindReachableMembershipsAsync("nqrb", [f.Participant], default));
    }

    [Theory]
    [InlineData("disabled")]
    [InlineData("registration-disabled")]
    [InlineData("profile")]
    [InlineData("key")]
    [InlineData("team")]
    [InlineData("budget")]
    [InlineData("capacity")]
    [InlineData("other-app")]
    public async Task Unavailable_route_makes_no_new_table_reads_or_HTTP(string mode)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        await f.EnrollAsync();
        switch (mode)
        {
            case "disabled": f.Delivery.Enabled = false; break;
            case "registration-disabled": f.Registration.Enabled = false; break;
            case "profile": f.Delivery.DeploymentProfile = "Production"; break;
            case "key": f.Key.Dispose(); break;
            case "team": f.Delivery.TeamId = "unsafe\r\nheader"; break;
            case "budget": f.Delivery.OfferBudgetMilliseconds = 2001; break;
            case "capacity":
                var gate = f.Services.GetRequiredService<NqrbVoipDispatchCapacity>();
                for (var i = 0; i < 8; i++) Assert.True(gate.TryEnter());
                break;
        }
        f.Sql.NewTableReads = 0;
        using var scope = f.Services.CreateScope();
        var resolver = scope.ServiceProvider.GetRequiredService<ICallingReachabilityResolver>();
        Assert.Empty(await resolver.FindReachableMembershipsAsync(mode == "other-app" ? "enpo" : "nqrb", [f.Participant], default));
        Assert.Equal(0, f.Sql.NewTableReads);
        Assert.Empty(f.Http.Requests);
    }

    [Theory]
    [InlineData("revoked")]
    [InlineData("inactive")]
    [InlineData("expired")]
    [InlineData("wrong-subject")]
    [InlineData("wrong-member")]
    [InlineData("wrong-app")]
    [InlineData("profile")]
    [InlineData("deleted")]
    [InlineData("storage")]
    [InlineData("session")]
    public async Task Exact_registration_and_identity_eligibility_prevent_false_positive_admission(string mode)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var (_, receipt) = await f.EnrollAsync();
        var participant = f.Participant;
        await using var db = f.Context();
        switch (mode)
        {
            case "revoked": await f.RevokeAsync(); break;
            case "inactive": participant = participant with { IsActive = false }; break;
            case "expired": f.Identity.Clock.Now = f.Identity.Clock.Now.AddDays(31); break;
            case "wrong-subject": participant = participant with { SubjectId = "wrong" }; break;
            case "wrong-member": participant = participant with { MembershipId = Guid.NewGuid() }; break;
            case "wrong-app": participant = participant with { ApplicationKey = "enpo" }; break;
            case "profile": f.Registration.DeploymentProfile = "Production"; break;
            case "deleted": await db.Set<NqrbVoipRegistration>().ExecuteDeleteAsync(); break;
            case "storage": f.Sql.FailNewReads = true; break;
            case "session": await db.Set<NqrbVoipRegistration>().ExecuteUpdateAsync(s => s.SetProperty(x => x.SessionId, Guid.NewGuid())); break;
        }
        using var scope = f.Services.CreateScope();
        var resolver = scope.ServiceProvider.GetRequiredService<ICallingReachabilityResolver>();
        Assert.Empty(await resolver.FindReachableMembershipsAsync("nqrb", [participant], default));
        Assert.Empty(f.Http.Requests);
        Assert.NotEqual(Guid.Empty, receipt.RegistrationId);
    }

    [Fact]
    public async Task Generation_change_during_Identity_await_is_rechecked_and_scan_overflow_fails_closed()
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        await f.EnrollAsync();
        using var scope = f.Services.CreateScope();
        await using var db = f.Context();
        var inner = scope.ServiceProvider.GetRequiredService<INqrbVoipSessionEligibility>();
        var hook = new EligibilityChange(inner, async () =>
        {
            await using var other = f.Context();
            await other.Set<NqrbVoipRegistration>().ExecuteUpdateAsync(s => s.SetProperty(x => x.Generation, x => x.Generation + 1));
        });
        var service = new NqrbVoipRegistrationService(db, hook, f.Identity.Applications, f.Protection,
            Options.Create(f.Registration), f.Identity.Clock);
        Assert.Empty(await service.FindReachableMembershipsAsync([f.Participant], default));
        // Fixed 128-row recipient scan. Partial positives cannot authorize reachability
        // if the same subject's real send discovery would exhaust.
        var template = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        for (var i = 0; i < 128; i++)
            db.Add(new NqrbVoipRegistration
            {
                Id = Guid.NewGuid(), InstallationId = Guid.NewGuid(), ApplicationId = template.ApplicationId,
                MembershipId = template.MembershipId, SessionId = Guid.NewGuid(), SubjectId = template.SubjectId,
                Environment = template.Environment, Topic = template.Topic, ProofDigest = template.ProofDigest,
                TokenFingerprint = Guid.NewGuid().ToString("N").PadRight(64, '0'), ProtectedToken = template.ProtectedToken,
                BindingOperationDigest = template.BindingOperationDigest, Generation = 1, TokenGeneration = 1, Active = true,
                RegisteredAtUnixMs = template.RegisteredAtUnixMs + 1, ExpiresAtUnixMs = template.ExpiresAtUnixMs,
                LastOperationId = Guid.NewGuid(), LastOperationDigest = template.LastOperationDigest
            });
        await db.SaveChangesAsync();
        Assert.Empty(await scope.ServiceProvider.GetRequiredService<NqrbVoipRegistrationService>()
            .FindReachableMembershipsAsync([f.Participant], default));
        // X1: one eligible row is still only a partial proof when row 129 exists.
        var first = await db.Set<NqrbVoipRegistration>().Where(x => x.Id != template.Id)
            .OrderBy(x => x.Id).Select(x => x.Id).FirstAsync();
        await db.Set<NqrbVoipRegistration>().Where(x => x.Id == first)
            .ExecuteUpdateAsync(s => s.SetProperty(x => x.SessionId, template.SessionId));
        Assert.Empty(await scope.ServiceProvider.GetRequiredService<NqrbVoipRegistrationService>()
            .FindReachableMembershipsAsync([f.Participant], default));
        await Assert.ThrowsAsync<NqrbVoipUnavailableException>(() => scope.ServiceProvider.GetRequiredService<INqrbVoipOffers>()
            .ResolveAsync(f.Offer(), default));
    }

    [Fact]
    public async Task Pairing_without_Communication_uses_disabled_fallback_and_preserves_Android_route()
    {
        await using var f = await VoipU2Fixture.CreateAsync(includeCommunication: false);
        await f.EnrollAsync();
        using var scope = f.Services.CreateScope();
        Assert.IsType<UnavailableNqrbVoipDeliveryReadiness>(scope.ServiceProvider.GetRequiredService<INqrbVoipDeliveryReadiness>());
        var resolver = scope.ServiceProvider.GetRequiredService<ICallingReachabilityResolver>();
        Assert.Empty(await resolver.FindReachableMembershipsAsync("nqrb", [f.Participant], default));
        await using var db = f.Context();
        var device = new MobileDevice(Guid.NewGuid(), f.Owner.Authority.ApplicationId, f.Owner.Authority.SubjectId,
            "android-fixture", "android", "Fixture", "1", [1, 2, 3, 4], f.Identity.Clock.Now);
        db.Add(device); db.Add(new MobilePushRegistration(device.Id, "fcm", "fixture-fcm", f.Identity.Clock.Now));
        await db.SaveChangesAsync();
        f.Sql.NewTableReads = 0;
        Assert.Single(await resolver.FindReachableMembershipsAsync("nqrb", [f.Participant], default));
        Assert.Equal(0, f.Sql.NewTableReads);
    }

    [Theory]
    [InlineData(129, 1, 1, false)]
    [InlineData(128, 1, 1, true)]
    [InlineData(129, 8, 1, true)]
    [InlineData(129, 1, 129, false)]
    public async Task Directory_real_hub_and_resolve_share_authoritative_recipient_scan(
        int rows, int eligibleCount, int firstEligible, bool reachable)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var expected = await SeedOrderedRowsAsync(f, f.Owner, rows, eligibleCount, firstEligible);
        using var scope = f.Services.CreateScope();
        var service = scope.ServiceProvider.GetRequiredService<NqrbVoipRegistrationService>();
        f.Sql.ResetDiscovery();
        var directory = await service.FindReachableMembershipsAsync([f.Participant], default);
        Assert.Equal(reachable, directory.Contains(f.Participant.MembershipId));
        AssertDiscoveryBound(f, f.Owner.Authority.SubjectId, eligibleCount == 8 ? 1 : 8,
            eligibleCount == 8 ? 0 : 1, eligibleCount == 8 ? 8 : 128);
        var directoryParameters = f.Sql.ParameterCounts.ToArray();
        f.Sql.ResetDiscovery();
        if (reachable)
        {
            var targets = await service.ResolveAsync(f.Offer(), default);
            Assert.Equal(expected, targets.Select(x => x.RegistrationId));
            Assert.All(targets, x => Assert.Equal(1, x.Generation));
            // Equal timestamp ties remain deterministic over repeated real SQL discovery.
            Assert.Equal(targets, await service.ResolveAsync(f.Offer(), default));
        }
        else
        {
            await Assert.ThrowsAsync<NqrbVoipUnavailableException>(() => service.ResolveAsync(f.Offer(), default));
            AssertDiscoveryBound(f, f.Owner.Authority.SubjectId, 8, 1, 128);
            Assert.Equal(directoryParameters, f.Sql.ParameterCounts);
        }
        Assert.Equal(reachable, (await ReadSavedDirectoryAsync(f, [f.Owner])).Contains(f.Owner.Authority.MembershipId));
        await AssertRealHubAsync(f, f.Owner, reachable);
        if (!reachable)
        {
            // Real dispatch cannot consume partial targets, even if called independently of admission.
            await f.DispatchAsync(f.Offer());
            Assert.Single(f.Legacy.Requests);
        }
        Assert.Empty(f.Http.Requests);
        await using var db = f.Context(); Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Theory]
    [InlineData(128, false)]
    [InlineData(129, false)]
    [InlineData(129, true)]
    public async Task Recipient_exhaustion_never_starves_an_independent_older_recipient(int aRows, bool bFirst)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        await SeedOrderedRowsAsync(f, f.Owner, aRows, 0, 1);
        var b = await f.Identity.AddAsync();
        var (_, receipt) = await f.EnrollAsync(b);
        await using (var db = f.Context())
            await db.Set<NqrbVoipRegistration>().Where(x => x.Id == receipt.RegistrationId)
                .ExecuteUpdateAsync(s => s.SetProperty(x => x.RegisteredAtUnixMs, f.Identity.Clock.Now.ToUnixTimeMilliseconds() - 1));
        var bp = new CallingParticipantDescriptor(b.Authority.MembershipId, "nqrb", b.Authority.SubjectId, "Fixture B", true);
        using var scope = f.Services.CreateScope();
        var service = scope.ServiceProvider.GetRequiredService<NqrbVoipRegistrationService>();
        f.Sql.ResetDiscovery();
        var participants = bFirst ? new[] { bp, f.Participant } : [f.Participant, bp];
        Assert.Equal([bp.MembershipId], await service.FindReachableMembershipsAsync(participants, default));
        Assert.Equal(8, f.Sql.PageSubjects.Count(x => x == f.Participant.SubjectId));
        Assert.Equal(1, f.Sql.PageSubjects.Count(x => x == bp.SubjectId));
        Assert.Single(f.Sql.OverflowSubjects); Assert.Equal(129, f.Sql.EligibilityReads);
        Assert.Equal(receipt.RegistrationId, Assert.Single(await service.ResolveAsync(
            f.Offer() with { RecipientSubjectId = bp.SubjectId }, default)).RegistrationId);
        Assert.Equal([bp.MembershipId], await ReadSavedDirectoryAsync(f, [f.Owner, b]));
        await AssertRealHubAsync(f, b, true);
        Assert.Empty(f.Http.Requests);
        await using var finalDb = f.Context(); Assert.Empty(await finalDb.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Theory]
    [InlineData("before")]
    [InlineData("page")]
    [InlineData("overflow")]
    [InlineData("next-recipient")]
    public async Task Recipient_discovery_propagates_cancellation_and_stops_query_work(string at)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        await SeedOrderedRowsAsync(f, f.Owner, 129, 1, 1);
        var b = await f.Identity.AddAsync(); await f.EnrollAsync(b);
        var participants = new[] { f.Participant, new CallingParticipantDescriptor(b.Authority.MembershipId,
            "nqrb", b.Authority.SubjectId, "Fixture", true) };
        using var scope = f.Services.CreateScope();
        var service = scope.ServiceProvider.GetRequiredService<NqrbVoipRegistrationService>();
        foreach (var resolve in new[] { false, true })
        {
            if (resolve && at == "next-recipient") continue;
            using var cancel = new CancellationTokenSource();
            f.Sql.ResetDiscovery(); var queries = 0;
            var stop = at switch { "page" => 2, "overflow" => 9, "next-recipient" => 10, _ => 0 };
            if (stop == 0) cancel.Cancel();
            f.Sql.BeforeDiscovery = token =>
            {
                Assert.Equal(cancel.Token, token);
                if (++queries == stop) cancel.Cancel();
            };
            await Assert.ThrowsAnyAsync<OperationCanceledException>(async () =>
            {
                if (resolve) await service.ResolveAsync(f.Offer(), cancel.Token);
                else await service.FindReachableMembershipsAsync(participants, cancel.Token);
            });
            Assert.Equal(stop, queries);
            f.Sql.BeforeDiscovery = null;
        }
        Assert.Empty(f.Http.Requests);
        await using var db = f.Context(); Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Theory]
    [InlineData("inactive-membership")]
    [InlineData("inactive-application")]
    [InlineData("wrong-registration-application")]
    public async Task Recipient_projection_and_resolve_reject_revoked_authority(string mode)
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        if (mode == "inactive-application") f.Identity.Applications.Active = false;
        else if (mode == "inactive-membership")
        {
            await using var db = f.Identity.Context();
            (await db.MobileApplicationSessions.Include(x => x.Membership)
                .SingleAsync(x => x.Id == f.Owner.Authority.SessionId)).Membership.Deactivate();
            await db.SaveChangesAsync();
        }
        else
        {
            await using var db = f.Context();
            await db.Set<NqrbVoipRegistration>().ExecuteUpdateAsync(s => s.SetProperty(x => x.ApplicationId, Guid.NewGuid()));
        }
        using var scope = f.Services.CreateScope(); var service = scope.ServiceProvider.GetRequiredService<NqrbVoipRegistrationService>();
        Assert.Empty(await service.FindReachableMembershipsAsync([f.Participant], default));
        Assert.Empty(await service.ResolveAsync(f.Offer(), default)); Assert.Empty(f.Http.Requests);
    }

    private static void AssertDiscoveryBound(VoipU2Fixture f, string subject, int pages, int overflow, int examined)
    {
        Assert.Equal(pages, f.Sql.PageSubjects.Count); Assert.All(f.Sql.PageSubjects, s => Assert.Equal(subject, s));
        Assert.Equal(overflow, f.Sql.OverflowSubjects.Count); Assert.Equal(examined, f.Sql.EligibilityReads);
        Assert.All(f.Sql.PageLimits, n => Assert.Equal(16, n));
        Assert.All(f.Sql.ParameterCounts, n => Assert.InRange(n, 1, 12));
        Assert.Empty(f.Sql.MemberParameterCounts);
    }

    private static async Task<Guid[]> SeedOrderedRowsAsync(VoipU2Fixture f, NqrbVoipTestSession owner,
        int count, int eligibleCount, int firstEligible)
    {
        var (_, receipt) = await f.EnrollAsync(owner);
        await using var db = f.Context();
        var template = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync(x => x.Id == receipt.RegistrationId);
        await db.Set<NqrbVoipRegistration>().Where(x => x.Id == receipt.RegistrationId).ExecuteDeleteAsync();
        var expected = new List<Guid>();
        // Same timestamps and reversed insertion order force the keyset Id tie breaker.
        for (var i = count; i >= 1; i--)
        {
            var valid = i >= firstEligible && i < firstEligible + eligibleCount;
            var id = Guid.ParseExact(template.Id.ToString("N")[..20] + i.ToString("x12"), "N");
            if (valid) expected.Add(id);
            db.Add(new NqrbVoipRegistration
            {
                Id = id, InstallationId = Guid.NewGuid(), ApplicationId = template.ApplicationId,
                MembershipId = template.MembershipId, SessionId = valid ? template.SessionId : Guid.NewGuid(),
                SubjectId = template.SubjectId, Environment = template.Environment, Topic = template.Topic,
                ProofDigest = template.ProofDigest, TokenFingerprint = Guid.NewGuid().ToString("N").PadRight(64, '0'),
                ProtectedToken = "deliberately-not-ciphertext", BindingOperationDigest = template.BindingOperationDigest,
                Generation = 1, TokenGeneration = 1, Active = true, RegisteredAtUnixMs = template.RegisteredAtUnixMs,
                ExpiresAtUnixMs = template.ExpiresAtUnixMs, LastOperationId = Guid.NewGuid(), LastOperationDigest = template.LastOperationDigest
            });
        }
        await db.SaveChangesAsync(); expected.Reverse(); return expected.ToArray();
    }

    private static async Task<IReadOnlySet<Guid>> ReadSavedDirectoryAsync(VoipU2Fixture f, NqrbVoipTestSession[] people)
    {
        using var scope = f.Services.CreateScope(); var p = scope.ServiceProvider;
        await using var calls = new CallingDbContext(new DbContextOptionsBuilder<CallingDbContext>()
            .UseInMemoryDatabase("u2-bounded-directory-" + Guid.NewGuid()).Options);
        var contacts = new NqrbContactBookService(calls, p.GetRequiredService<ICallingAccountDirectory>(), f.Identity.Clock);
        foreach (var person in people) await contacts.AddAsync(f.Caller.Authority.MembershipId, person.Authority.MembershipId, default);
        var builder = WebApplication.CreateEmptyBuilder(new WebApplicationOptions { EnvironmentName = "Testing" });
        builder.WebHost.UseTestServer(); builder.Services.AddRouting(); builder.Services.AddLogging(); builder.Logging.ClearProviders();
        builder.Services.AddSignalR(); builder.Services.AddSingleton(p.GetRequiredService<ICallingParticipantDirectory>());
        builder.Services.AddSingleton(p.GetRequiredService<ICallingReachabilityResolver>());
        builder.Services.AddSingleton<INqrbContactBookService>(contacts);
        builder.Services.AddSingleton<IPresenceDecisionReader>(new DisconnectedPresence());
        builder.Services.AddSingleton<TimeProvider>(f.Identity.Clock); builder.Services.AddScoped(_ => f.Identity.Context());
        builder.Services.AddScoped<IMobileApplicationSessionAuthenticator, MobileApplicationSessionAuthenticator>();
        builder.Services.AddAuthentication(ApplicationIdentityDefaults.Scheme)
            .AddScheme<AuthenticationSchemeOptions, MobileApplicationAuthenticationHandler>(ApplicationIdentityDefaults.Scheme, _ => { });
        builder.Services.AddAuthorizationBuilder().AddPolicy(ApplicationIdentityPolicies.For("nqrb"), policy =>
            policy.AddAuthenticationSchemes(ApplicationIdentityDefaults.Scheme).RequireAuthenticatedUser()
                .RequireClaim(ApplicationIdentityDefaults.ApplicationKeyClaim, "nqrb"));
        builder.Services.AddRateLimiter(o => o.AddFixedWindowLimiter(CallingModule.NqrbContactInviteRateLimitPolicy,
            l => { l.PermitLimit = 100; l.Window = TimeSpan.FromMinutes(1); }));
        await using var app = builder.Build(); app.UseAuthentication(); app.UseAuthorization(); app.UseRateLimiter();
        app.MapCallingModule(); await app.StartAsync();
        using var client = app.GetTestClient(); client.DefaultRequestHeaders.Authorization = new("Bearer", f.Caller.Token);
        using var response = await client.GetAsync("/api/mobile/calling/participants?savedOnly=true"); response.EnsureSuccessStatusCode();
        using var json = JsonDocument.Parse(await response.Content.ReadAsStringAsync());
        var rows = json.RootElement.EnumerateArray().ToArray(); Assert.Equal(people.Length, rows.Length);
        Assert.All(rows, row => { Assert.False(row.TryGetProperty("subjectId", out _)); Assert.False(row.TryGetProperty("registrationId", out _)); });
        return rows.Where(x => x.GetProperty("availability").GetString() == "Reachable")
            .Select(x => x.GetProperty("membershipId").GetGuid()).ToHashSet();
    }

    private static async Task AssertRealHubAsync(VoipU2Fixture f, NqrbVoipTestSession recipient, bool reachable)
    {
        using var scope = f.Services.CreateScope(); var p = scope.ServiceProvider;
        await using var calls = new CallingDbContext(new DbContextOptionsBuilder<CallingDbContext>()
            .UseInMemoryDatabase("u2-bounded-hub-" + Guid.NewGuid()).Options);
        var accounts = p.GetRequiredService<ICallingAccountDirectory>();
        await new NqrbContactBookService(calls, accounts, f.Identity.Clock)
            .AddAsync(f.Caller.Authority.MembershipId, recipient.Authority.MembershipId, default);
        var eligibility = new NqrbCallEligibilityService(calls, f.Identity.Applications, accounts);
        var presence = new CallingPresenceAdapter(new DisconnectedPresence(), p.GetRequiredService<IPresenceSessionDirectory>(),
            new NqrbPresenceAccessPolicy(eligibility, new NqrbBlockService(calls, accounts, f.Identity.Clock)),
            p.GetServices<ICallingReachabilityResolver>());
        var registry = new CallSessionRegistry(); registry.Connected("caller", f.CallerIdentity);
        var context = new ScanHubContext(f.Caller.Principal());
        context.Items[PresenceConnectionCredential.HttpContextItemKey] = f.Caller.Credential();
        var dispatch = new ScanDispatch();
        var hub = new CallingHub(registry, null!, null!, p.GetRequiredService<ICallingParticipantDirectory>(),
            eligibility, dispatch, new ScanActivity(), presence, f.Identity.Clock, NullLogger<CallingHub>.Instance)
            { Context = context, Clients = new ScanClients() };
        if (reachable)
        {
            var started = await hub.StartOutgoingCall(new(recipient.Authority.MembershipId));
            Assert.True(registry.IsLiveCall(started.CallId)); Assert.Equal(1, dispatch.Count);
        }
        else
        {
            Assert.Equal("call_peer_unavailable", (await Assert.ThrowsAsync<HubException>(() =>
                hub.StartOutgoingCall(new(recipient.Authority.MembershipId)))).Message);
            Assert.Equal(0, dispatch.Count);
        }
    }

    private sealed class ScanDispatch : IIncomingCallNotificationDispatcher
    {
        public int Count;
        public Task DispatchAsync(IncomingCallNotification notification, CancellationToken cancellationToken) { Count++; return Task.CompletedTask; }
    }
    private sealed class ScanHubContext(System.Security.Claims.ClaimsPrincipal principal) : HubCallerContext
    {
        public override string ConnectionId => "caller";
        public override string? UserIdentifier => null;
        public override System.Security.Claims.ClaimsPrincipal User => principal;
        public override IDictionary<object, object?> Items { get; } = new Dictionary<object, object?>();
        public override IFeatureCollection Features { get; } = new FeatureCollection();
        public override CancellationToken ConnectionAborted => default;
        public override void Abort() { }
    }
    private sealed class ScanClients : IHubCallerClients, IClientProxy
    {
        public IClientProxy All => this; public IClientProxy Caller => this; public IClientProxy Others => this;
        public IClientProxy AllExcept(IReadOnlyList<string> ids) => this;
        public IClientProxy Client(string id) => this;
        IClientProxy IHubClients<IClientProxy>.Clients(IReadOnlyList<string> ids) => this;
        public IClientProxy Group(string id) => this;
        public IClientProxy GroupExcept(string id, IReadOnlyList<string> ids) => this;
        public IClientProxy Groups(IReadOnlyList<string> ids) => this;
        public IClientProxy OthersInGroup(string id) => this;
        public IClientProxy User(string id) => this;
        public IClientProxy Users(IReadOnlyList<string> ids) => this;
        public Task SendCoreAsync(string method, object?[] args, CancellationToken cancellationToken = default) => Task.CompletedTask;
    }
    private sealed class ScanActivity : ICallActivityService
    {
        public Task StartAsync(CallSessionRegistry.Session s, CancellationToken ct) => Task.CompletedTask;
        public Task AnswerAsync(CallSessionRegistry.Session s, DateTimeOffset at, CancellationToken ct) => Task.CompletedTask;
        public Task FinishAsync(CallSessionRegistry.Session s, DateTimeOffset at, CancellationToken ct) => Task.CompletedTask;
        public Task JoinedAsync(CallSessionRegistry.Session s, Guid m, DateTimeOffset at, CancellationToken ct) => Task.CompletedTask;
        public Task<CallHistoryPage> ListAsync(string a, Guid m, int p, int s, CallHistoryFilter f, CancellationToken ct) => throw new NotSupportedException();
        public Task<CallHistoryDetail?> DetailAsync(string a, Guid m, Guid c, CancellationToken ct) => throw new NotSupportedException();
        public Task<FinalizeUsageResult> FinalizeUsageAsync(string a, Guid m, Guid c, UsageSummary u, CancellationToken ct) => throw new NotSupportedException();
        public Task<UsagePeriodView> CurrentPeriodAsync(string a, Guid m, CancellationToken ct) => throw new NotSupportedException();
        public Task<UsagePeriodView> ResetAsync(string a, Guid m, CancellationToken ct) => throw new NotSupportedException();
        public Task<UsagePeriodView> ScheduleResetAsync(string a, Guid m, DateTime l, string z, CancellationToken ct) => throw new NotSupportedException();
    }

    internal sealed class DisconnectedPresence : IPresenceDecisionReader
    {
        public bool IsEnabled(string applicationKey) => true;
        public Task<PresenceDecision> ObserveAsync(PresenceCounterpartRequest request, CancellationToken cancellationToken) =>
            Task.FromResult(new PresenceDecision(PresenceEvidenceState.Disconnected, DateTimeOffset.UtcNow, true, 1));
    }
    internal sealed class AllowObservation : IPresenceAccessPolicy
    {
        public string ApplicationKey => "nqrb";
        public Task<bool> CanObserveAsync(Guid actorMembershipId, Guid counterpartMembershipId, CancellationToken cancellationToken) => Task.FromResult(true);
    }
    private sealed class EligibilityChange(INqrbVoipSessionEligibility inner, Func<Task> change) : INqrbVoipSessionEligibility
    {
        public Task<NqrbVoipSession?> AuthenticateAsync(System.Security.Claims.ClaimsPrincipal principal,
            PresenceConnectionCredential? credential, CancellationToken ct) => inner.AuthenticateAsync(principal, credential, ct);
        public async Task<bool> IsEligibleAsync(NqrbVoipSession session, CancellationToken ct)
        { var result = await inner.IsEligibleAsync(session, ct); await change(); return result; }
    }
}

// Shared U2 fixture: all providers are controlled memory/SQLite boundaries. Real Pairing,
// Identity eligibility, composition, signer and HTTP request production code execute here.
internal sealed class VoipU2Fixture : IAsyncDisposable
{
    private readonly string database = $"Data Source=u2-{Guid.NewGuid():N};Mode=Memory;Cache=Shared";
    private SqliteConnection keeper = null!;
    public NqrbVoipIdentityFixture Identity { get; private set; } = null!;
    public NqrbVoipTestSession Owner { get; private set; } = null!;
    public NqrbVoipTestSession Caller { get; private set; } = null!;
    public ServiceProvider Services { get; private set; } = null!;
    public NqrbVoipRegistrationOptions Registration { get; } = new()
    { Enabled = true, StorageProvisioned = true, DurableKeyRingReady = true, DeploymentProfile = "Development",
        FingerprintKeyBase64 = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32)) };
    public NqrbApnsVoipOptions Delivery { get; } = new()
    { Enabled = true, DeploymentProfile = "Development", TeamId = "TEAM000001", KeyId = "KEY0000001", OfferBudgetMilliseconds = 2000 };
    public ECDsa VerificationKey { get; } = ECDsa.Create(ECCurve.NamedCurves.nistP256);
    public NqrbApnsSigningKey Key { get; private set; } = null!;
    public IDataProtectionProvider Protection { get; } = new EphemeralDataProtectionProvider();
    public U2Http Http { get; } = new();
    public U2Sql Sql { get; } = new();
    public U2Legacy Legacy { get; } = new();
    public U2Log Logs { get; } = new();
    public CallingParticipantDescriptor Participant => new(Owner.Authority.MembershipId, "nqrb", Owner.Authority.SubjectId, "Fixture", true);
    public ApplicationIdentityDescriptor CallerIdentity => new(Caller.Authority.MembershipId, Caller.UserId, Caller.Authority.SubjectId, "nqrb", "Fixture", false);
    public static async Task<VoipU2Fixture> CreateAsync(bool communicationFirst = false, bool includeCommunication = true,
        Action<IServiceCollection>? customize = null)
    {
        var f = new VoipU2Fixture { Identity = await NqrbVoipIdentityFixture.CreateAsync() };
        f.Owner = await f.Identity.AddAsync(); f.Caller = await f.Identity.AddAsync();
        f.keeper = new(f.database); await f.keeper.OpenAsync();
        f.keeper.CreateCollation("Latin1_General_100_BIN2", string.CompareOrdinal);
        await using (var db = new PairingDbContext(new DbContextOptionsBuilder<PairingDbContext>().UseSqlite(f.keeper).Options))
            await db.Database.EnsureCreatedAsync();
        f.Key = NqrbApnsSigningKey.FromPkcs8(f.VerificationKey.ExportPkcs8PrivateKey());
        var services = new ServiceCollection();
        var configuration = new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?>
        { ["ConnectionStrings:Pairing"] = "Server=fixture.invalid;Database=unused", ["ConnectionStrings:Communication"] = "Server=fixture.invalid;Database=unused" }).Build();
        services.AddLogging(b => b.SetMinimumLevel(LogLevel.Trace).AddProvider(f.Logs));
        if (communicationFirst && includeCommunication) services.AddCommunicationModule(configuration);
        services.AddPairingModule(configuration);
        if (!communicationFirst && includeCommunication) services.AddCommunicationModule(configuration);
        services.AddSingleton<IOptions<NqrbVoipRegistrationOptions>>(Options.Create(f.Registration));
        services.AddSingleton<IOptions<NqrbApnsVoipOptions>>(Options.Create(f.Delivery));
        services.AddSingleton<TimeProvider>(f.Identity.Clock);
        services.AddSingleton(f.Key);
        services.AddSingleton(new NqrbApnsTransport(f.Http));
        services.AddSingleton(f.Protection);
        services.AddSingleton<IPlatformClientApplicationResolver>(f.Identity.Applications);
        services.AddSingleton<IMobileNotificationService>(f.Legacy);
        services.RemoveAll<PairingDbContext>(); services.AddScoped(_ => f.Context());
        services.AddScoped(_ => f.Identity.Context());
        services.AddScoped<INqrbVoipSessionEligibility>(p => f.Identity.Reader(p.GetRequiredService<IdentityDbContext>()));
        services.AddScoped<IPresenceSessionDirectory, PresenceSessionAdapter>();
        services.AddScoped<ICallingParticipantDirectory, CallingParticipantDirectory>();
        services.AddScoped<ICallingAccountDirectory, CallingAccountDirectory>();
        customize?.Invoke(services);
        f.Services = services.BuildServiceProvider(new ServiceProviderOptions { ValidateScopes = true });
        return f;
    }
    public PairingDbContext Context() => new(new DbContextOptionsBuilder<PairingDbContext>().UseSqlite(database).AddInterceptors(Sql).Options);
    public IncomingCallNotification Offer() => new("nqrb", Owner.Authority.SubjectId, Guid.NewGuid(), IncomingCallNotificationKind.Offered,
        "private caller not in APNs", Identity.Clock.Now.AddSeconds(45));
    public async Task<(PutNqrbVoipRegistration Input, NqrbVoipRegistrationReceipt Receipt)> EnrollAsync(NqrbVoipTestSession? owner = null)
    {
        using var scope = Services.CreateScope();
        var input = new PutNqrbVoipRegistration { InstallationId = Guid.NewGuid(), OperationId = Guid.NewGuid(),
            PossessionSecret = Convert.ToBase64String(RandomNumberGenerator.GetBytes(32)), Token = Convert.ToHexString(RandomNumberGenerator.GetBytes(32)) };
        var result = await scope.ServiceProvider.GetRequiredService<INqrbVoipRegistrations>().PutAsync((owner ?? Owner).Authority, input, default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, result.Status);
        return (input, result.Receipt!);
    }
    public async Task DispatchAsync(IncomingCallNotification offer, CancellationToken ct = default)
    {
        await using var scope = Services.CreateAsyncScope();
        await scope.ServiceProvider.GetRequiredService<IIncomingCallNotificationDispatcher>().DispatchAsync(offer, ct);
    }
    public async Task RevokeAsync()
    {
        await using var db = Identity.Context();
        (await db.MobileApplicationSessions.SingleAsync(x => x.Id == Owner.Authority.SessionId)).Revoke(Identity.Clock.Now);
        await db.SaveChangesAsync();
    }
    public async ValueTask DisposeAsync()
    { await Services.DisposeAsync(); Key.Dispose(); VerificationKey.Dispose(); await keeper.DisposeAsync(); await Identity.DisposeAsync(); }
}

internal sealed class U2Http : HttpMessageHandler
{
    public ConcurrentQueue<U2Request> Requests { get; } = new();
    public Func<HttpRequestMessage, CancellationToken, Task<HttpResponseMessage>> Reply { get; set; } =
        (_, _) => Task.FromResult(Response(200, ""));
    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        Requests.Enqueue(new(request.RequestUri!, request.Version, request.VersionPolicy,
            request.Headers.ToDictionary(h => h.Key, h => string.Join(",", h.Value), StringComparer.OrdinalIgnoreCase),
            await request.Content!.ReadAsStringAsync(cancellationToken)));
        return await Reply(request, cancellationToken);
    }
    public static HttpResponseMessage Response(int status, string body) => new((HttpStatusCode)status)
    { Version = HttpVersion.Version20, Content = new StringContent(body) };
}
internal sealed record U2Request(Uri Uri, Version Version, HttpVersionPolicy Policy, Dictionary<string, string> Headers, string Body)
{ public override string ToString() => nameof(U2Request); }
internal sealed class U2Sql : DbCommandInterceptor
{
    public int NewTableReads;
    public bool FailNewReads;
    public bool FailLegacyReads;
    public List<int> MemberBatchSizes { get; } = [];
    public List<int> MemberParameterCounts { get; } = [];
    public List<int> PageLimits { get; } = [];
    public List<int> ParameterCounts { get; } = [];
    public List<string> PageSubjects { get; } = [];
    public List<string> OverflowSubjects { get; } = [];
    public int EligibilityReads;
    public Action<CancellationToken>? BeforeDiscovery;
    public void ResetDiscovery()
    {
        MemberBatchSizes.Clear(); MemberParameterCounts.Clear(); PageLimits.Clear();
        ParameterCounts.Clear(); PageSubjects.Clear(); OverflowSubjects.Clear(); EligibilityReads = 0;
    }
    public override ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(DbCommand command,
        CommandEventData eventData, InterceptionResult<DbDataReader> result, CancellationToken cancellationToken = default)
    {
        if (command.CommandText.Contains("NqrbVoip", StringComparison.Ordinal))
        {
            Interlocked.Increment(ref NewTableReads);
            if (FailNewReads) throw new NqrbVoipUnavailableException();
            ParameterCounts.Add(command.Parameters.Count);
            var subject = command.Parameters.Cast<DbParameter>()
                .SingleOrDefault(p => p.ParameterName.Contains("subjectId", StringComparison.OrdinalIgnoreCase));
            if (subject is not null)
            {
                BeforeDiscovery?.Invoke(cancellationToken);
                cancellationToken.ThrowIfCancellationRequested();
                if (command.CommandText.Contains("ORDER BY", StringComparison.Ordinal))
                {
                    Assert.Contains("\"RegisteredAtUnixMs\" DESC", command.CommandText);
                    Assert.Contains("\"Id\"", command.CommandText);
                    PageSubjects.Add(Convert.ToString(subject.Value)!);
                    var pageLimit = System.Text.RegularExpressions.Regex.Match(command.CommandText, @"LIMIT\s+(@\w+|\d+)");
                    Assert.True(pageLimit.Success);
                    PageLimits.Add(pageLimit.Groups[1].Value.StartsWith('@')
                        ? Convert.ToInt32(command.Parameters[pageLimit.Groups[1].Value].Value)
                        : int.Parse(pageLimit.Groups[1].Value));
                }
                else { Assert.Contains("EXISTS", command.CommandText); OverflowSubjects.Add(Convert.ToString(subject.Value)!); }
            }
            if (command.CommandText.Contains("LIMIT 2", StringComparison.Ordinal) &&
                command.Parameters.Cast<DbParameter>().Any(p => p.ParameterName.Contains("generation", StringComparison.OrdinalIgnoreCase)))
                EligibilityReads++;
            var members = command.Parameters.Cast<DbParameter>().Where(p => p.ParameterName.Contains("members", StringComparison.OrdinalIgnoreCase)).ToArray();
            if (members.Length > 0)
            {
                var values = new HashSet<string>(StringComparer.Ordinal);
                foreach (var member in members)
                {
                    if (member.Value is string text && text.StartsWith('['))
                    { using var json = JsonDocument.Parse(text); foreach (var value in json.RootElement.EnumerateArray()) values.Add(value.ToString()); }
                    else values.Add(Convert.ToString(member.Value)!);
                }
                MemberBatchSizes.Add(values.Count); MemberParameterCounts.Add(members.Length);
                var limit = System.Text.RegularExpressions.Regex.Match(command.CommandText, @"LIMIT\s+(@\w+|\d+)");
                Assert.True(limit.Success);
                PageLimits.Add(limit.Groups[1].Value.StartsWith('@')
                    ? Convert.ToInt32(command.Parameters[limit.Groups[1].Value].Value)
                    : int.Parse(limit.Groups[1].Value));
            }
        }
        else if (FailLegacyReads) throw new InvalidOperationException("legacy-read-fixture");
        return ValueTask.FromResult(result);
    }
}
internal sealed class U2Legacy : IMobileNotificationService
{
    public List<SendMobileNotificationRequest> Requests { get; } = [];
    public bool Fail;
    public Task<SendMobileNotificationResponse> SendAsync(Guid platformClientId, SendMobileNotificationRequest request, CancellationToken cancellationToken)
    {
        if (Fail) throw new InvalidOperationException("legacy_fixture_failure");
        Requests.Add(request);
        return Task.FromResult(new SendMobileNotificationResponse("fixture", request.RecipientExternalSubjectId, 1, "accepted"));
    }
}
internal sealed class U2Log : ILoggerProvider
{
    public ConcurrentQueue<string> Lines { get; } = new();
    public ILogger CreateLogger(string categoryName) => new CapturingLogger(this, categoryName);
    public void Dispose() { }
    private sealed class CapturingLogger(U2Log owner, string category) : ILogger
    {
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;
        public bool IsEnabled(LogLevel logLevel) => true;
        public void Log<TState>(LogLevel logLevel, EventId eventId, TState state, Exception? exception, Func<TState, Exception?, string> formatter) =>
            owner.Lines.Enqueue(category + ":" + formatter(state, exception) + exception);
    }
}
