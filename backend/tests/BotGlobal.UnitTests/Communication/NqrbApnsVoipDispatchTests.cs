using System.Diagnostics;
using System.Diagnostics.Tracing;
using System.Collections.Concurrent;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using BotGlobal.Calling.Application;
using BotGlobal.Calling.Domain;
using BotGlobal.Calling.Infrastructure;
using BotGlobal.Calling.Realtime;
using BotGlobal.Communication.Application.MobileNotifications;
using BotGlobal.Communication.Application.MobileNotifications.Voip;
using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using BotGlobal.Pairing.Domain;
using BotGlobal.Pairing.Application.Voip;
using BotGlobal.UnitTests.Pairing;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.SignalR;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;

namespace BotGlobal.UnitTests.Communication;

public sealed class NqrbApnsVoipDispatchTests
{
    [Fact]
    public async Task Repeated_terminal_caller_cancel_and_worker_completion_races_release_each_scope_and_slot_once()
    {
        var current = new CallbackOffers();
        await using var f = await VoipU2Fixture.CreateAsync(customize: s => s.AddScoped<INqrbVoipOffers>(_ => current));
        var coordinator = f.Services.GetRequiredService<NqrbVoipDispatchCoordinator>();
        var capacity = f.Services.GetRequiredService<NqrbVoipDispatchCapacity>();
        for (var round = 0; round < 24; round++)
        {
            current = new CallbackOffers();
            using var caller = new CancellationTokenSource();
            var offer = f.Offer(); var dispatch = f.DispatchAsync(offer, caller.Token);
            await current.Entered.Task.WaitAsync(TimeSpan.FromSeconds(2));
            current.CallbackRelease.Set();
            await Task.WhenAll(Task.Run(caller.Cancel), Task.Run(() =>
            {
                for (var i = 0; i < 8; i++) coordinator.Stop(offer.CallId);
            }), Task.Run(() => current.WorkRelease.TrySetResult()));
            await dispatch.WaitAsync(TimeSpan.FromSeconds(2));
            await current.Disposed.Task.WaitAsync(TimeSpan.FromSeconds(2));
            Assert.Equal(1, current.DisposeCount); Assert.InRange(current.CallbackCount, 0, 1);
            Assert.False(current.CallbackObservedDisposed); Assert.False(current.CallbackTimedOut);
        }
        // Disposal signals before the worker returns its slot. Await exact recovery, not a delay.
        var acquired = 0;
        for (var i = 0; i < 100 && acquired < 8; i++)
        {
            while (acquired < 8 && capacity.TryEnter()) acquired++;
            if (acquired < 8) await Task.Delay(10);
        }
        Assert.Equal(8, acquired); Assert.False(capacity.TryEnter());
        for (var i = 0; i < acquired; i++) capacity.Exit();
        Assert.Empty(f.Http.Requests); Assert.Equal(24, f.Legacy.Requests.Count);
    }

    [Theory]
    [InlineData("terminal")]
    [InlineData("caller")]
    [InlineData("timeout")]
    [InlineData("throwing-callback")]
    public async Task Blocking_cancellation_callback_never_blocks_legacy_other_offers_or_disposes_its_live_scope(string trigger)
    {
        using var source = new CallbackOffers();
        source.ThrowFromCallback = trigger == "throwing-callback";
        var resolutions = 0;
        await using var f = await VoipU2Fixture.CreateAsync(customize: s => s.AddScoped<INqrbVoipOffers>(p =>
            Interlocked.Increment(ref resolutions) == 1 ? source : p.GetRequiredService<NqrbVoipRegistrationService>()));
        await f.EnrollAsync();
        using var caller = new CancellationTokenSource();
        if (trigger == "timeout") f.Delivery.OfferBudgetMilliseconds = 100;
        var old = f.Offer();
        var sending = f.DispatchAsync(old, caller.Token);
        await source.Entered.Task.WaitAsync(TimeSpan.FromSeconds(2));
        var timer = Stopwatch.StartNew();
        if (trigger == "caller") caller.Cancel();
        if (trigger is "terminal" or "throwing-callback") await f.DispatchAsync(old with { Kind = IncomingCallNotificationKind.Cancelled });
        Assert.InRange(timer.ElapsedMilliseconds, 0, 800);
        await source.CallbackEntered.Task.WaitAsync(TimeSpan.FromSeconds(2));
        await sending.WaitAsync(TimeSpan.FromMilliseconds(800));
        // Finish the async store work while its registered callback still owns the scope.
        source.WorkRelease.TrySetResult(); await Task.Delay(30);
        Assert.Equal(0, source.DisposeCount);
        f.Delivery.OfferBudgetMilliseconds = 2000;
        for (var i = 0; i < 4; i++)
            await f.DispatchAsync(old with { Kind = IncomingCallNotificationKind.Cancelled }).WaitAsync(TimeSpan.FromMilliseconds(800));
        await f.DispatchAsync(f.Offer()).WaitAsync(TimeSpan.FromSeconds(2));
        Assert.Single(f.Http.Requests); Assert.NotEqual(old.CallId.ToString("D"), f.Http.Requests.Single().Headers["apns-id"]);
        Assert.Equal(trigger is "terminal" or "throwing-callback" ? 7 : 6, f.Legacy.Requests.Count);
        Assert.Equal(0, source.DisposeCount); Assert.Equal(1, source.CallbackCount);
        source.CallbackRelease.Set();
        await source.Disposed.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.Equal(1, source.DisposeCount); Assert.False(source.CallbackTimedOut);
        var capacity = f.Services.GetRequiredService<NqrbVoipDispatchCapacity>();
        // Scope disposal precedes slot release. Wait for ALL slots, not Available (which
        // means any one free slot), then prove exact recovery without an over-release.
        var acquired = 0;
        for (var i = 0; i < 100 && acquired < 8; i++)
        {
            while (acquired < 8 && capacity.TryEnter()) acquired++;
            if (acquired < 8) await Task.Delay(10);
        }
        Assert.Equal(8, acquired);
        Assert.False(capacity.TryEnter());
        for (var i = 0; i < 8; i++) capacity.Exit();
        await f.DispatchAsync(old); Assert.Single(f.Http.Requests);
    }

    [Theory]
    [InlineData("key-factory")]
    [InlineData("transport-factory")]
    [InlineData("readiness")]
    public async Task Optional_factory_and_readiness_stalls_are_inside_budget_and_do_not_delay_legacy_terminals(string mode)
    {
        using var entered = new ManualResetEventSlim(); using var release = new ManualResetEventSlim();
        void Block() { entered.Set(); release.Wait(TimeSpan.FromSeconds(5)); }
        await using var f = await VoipU2Fixture.CreateAsync(customize: s =>
        {
            s.AddSingleton<IPlatformClientApplicationResolver>(new AnyApplication());
            if (mode == "key-factory") s.AddSingleton<NqrbApnsSigningKey>(_ => { Block(); return new(); });
            if (mode == "transport-factory") s.AddSingleton<NqrbApnsTransport>(_ => { Block(); return new(new U2Http()); });
            if (mode == "readiness") s.AddSingleton<INqrbApnsTokenSigner>(new ReadinessBarrier(Block));
        });
        f.Delivery.OfferBudgetMilliseconds = 100;
        var offer = f.Offer(); var timer = Stopwatch.StartNew();
        try
        {
            await f.DispatchAsync(offer).WaitAsync(TimeSpan.FromSeconds(2));
            Assert.True(entered.IsSet); Assert.InRange(timer.ElapsedMilliseconds, 70, 1500);
            await f.DispatchAsync(offer with { Kind = IncomingCallNotificationKind.Cancelled }).WaitAsync(TimeSpan.FromMilliseconds(800));
            await f.DispatchAsync(offer with { ApplicationKey = "enpo" }).WaitAsync(TimeSpan.FromMilliseconds(800));
            Assert.Equal(3, f.Legacy.Requests.Count);
            Assert.Empty(f.Http.Requests); Assert.Equal(0, f.Sql.NewTableReads);
        }
        finally { release.Set(); }
        await Task.Delay(100);
        Assert.Empty(f.Http.Requests); Assert.Equal(0, f.Sql.NewTableReads);
    }

    [Fact]
    public async Task Real_framework_standard_HTTP_listeners_see_positive_control_but_no_provider_credentials()
    {
        using var telemetry = new HttpTelemetryCapture();
        using (var handler = new SocketsHttpHandler { UseProxy = false })
        using (var client = new HttpClient(handler))
        {
            handler.ConnectCallback = (_, _) => ValueTask.FromException<Stream>(new IOException("benign-fixture"));
            await Assert.ThrowsAsync<HttpRequestException>(() => client.GetAsync("https://positive-control.invalid/benign"));
        }
        Assert.Contains(telemetry.Events, x => x.Contains("RequestStart") && x.Contains("positive-control.invalid"));
        Assert.Contains(telemetry.Diagnostics, x => x.Contains("HttpRequestOut.Start"));
        Assert.Contains(telemetry.Activities, x => x.Contains("System.Net.Http.HttpRequestOut"));
        telemetry.Clear();
        await using var f = await VoipU2Fixture.CreateAsync();
        var (input, _) = await f.EnrollAsync();
        await f.DispatchAsync(f.Offer());
        var request = Assert.Single(f.Http.Requests);
        var jwt = request.Headers["Authorization"].Split(' ')[1];
        Assert.Equal("/3/device/" + input.Token, request.Uri.AbsolutePath);
        Assert.Equal("bearer " + jwt, request.Headers["Authorization"]);
        f.Http.Reply = (_, _) => Task.FromException<HttpResponseMessage>(new HttpRequestException(input.Token + jwt));
        await f.DispatchAsync(f.Offer());
        Assert.Equal(2, f.Http.Requests.Count);
        // Exercise the actual .NET 10 SocketsHttpHandler chain without sockets or Apple:
        // ConnectCallback is the terminal fixture, not a replica of framework diagnostics.
        using (var handler = NqrbApnsTransport.CreateHandler())
        using (var transport = new NqrbApnsTransport(handler))
        using (var wire = new HttpRequestMessage(HttpMethod.Post, request.Uri)
            { Version = HttpVersion.Version20, VersionPolicy = HttpVersionPolicy.RequestVersionExact })
        {
            wire.Headers.Authorization = new("bearer", jwt);
            var connects = 0;
            handler.ConnectCallback = (_, _) =>
            {
                Interlocked.Increment(ref connects);
                return ValueTask.FromException<Stream>(new IOException(input.Token + jwt));
            };
            await Assert.ThrowsAsync<HttpRequestException>(() => transport.SendAsync(wire, default));
            Assert.Equal(1, connects);
        }
        foreach (var line in telemetry.Events.Concat(telemetry.Diagnostics).Concat(telemetry.Activities).Concat(f.Logs.Lines))
        {
            Assert.DoesNotContain(input.Token, line);
            Assert.DoesNotContain(jwt, line);
        }
    }

    [Fact]
    public async Task Dropped_terminal_suppresses_its_whole_validity_after_only_one_tombstone_expires()
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        var c = f.Services.GetRequiredService<NqrbVoipDispatchCoordinator>();
        c.Stop(Guid.NewGuid());
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(30);
        for (var i = 1; i < 1024; i++) c.Stop(Guid.NewGuid());
        var terminated = f.Offer(); c.Stop(terminated.CallId);
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31); // ONE old slot, X still valid.
        f.Sql.NewTableReads = 0;
        await f.DispatchAsync(terminated);
        Assert.Equal(1023, c.LedgerCount); Assert.Equal(0, f.Sql.NewTableReads); Assert.Empty(f.Http.Requests);
        Assert.False(f.Services.GetRequiredService<INqrbVoipDeliveryReadiness>().IsReady("Development"));
        // Refill that slot and drop another terminal: the scalar horizon must extend.
        c.Stop(Guid.NewGuid()); c.Stop(Guid.NewGuid());
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(30);
        Assert.False(f.Services.GetRequiredService<INqrbVoipDeliveryReadiness>().IsReady("Development"));
        await f.DispatchAsync(f.Offer()); Assert.Empty(f.Http.Requests);
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
        Assert.True(f.Services.GetRequiredService<INqrbVoipDeliveryReadiness>().IsReady("Development"));
        await f.DispatchAsync(f.Offer()); Assert.Single(f.Http.Requests); Assert.InRange(c.LedgerCount, 1, 1024);
    }

    [Theory]
    [InlineData("Development", "Production")]
    [InlineData("Production", "Development")]
    public async Task Real_Offered_profile_mismatch_never_resolves_or_consumes_a_claim(string registration, string delivery)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        f.Registration.DeploymentProfile = registration; await f.EnrollAsync();
        f.Delivery.DeploymentProfile = delivery; f.Sql.NewTableReads = 0;
        await f.DispatchAsync(f.Offer());
        Assert.Single(f.Legacy.Requests); Assert.Equal(0, f.Sql.NewTableReads); Assert.Empty(f.Http.Requests);
        await using var db = f.Context(); Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Fact]
    public async Task Bounded_terminal_ledger_exhaustion_disables_admission_and_recovers_after_expiry()
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        var coordinator = f.Services.GetRequiredService<NqrbVoipDispatchCoordinator>();
        for (var i = 0; i < 1024; i++) coordinator.Stop(Guid.NewGuid());
        var readiness = f.Services.GetRequiredService<INqrbVoipDeliveryReadiness>();
        Assert.False(readiness.IsReady("Development"));
        await f.DispatchAsync(f.Offer()); Assert.Empty(f.Http.Requests);
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(61);
        Assert.True(readiness.IsReady("Development"));
        await f.DispatchAsync(f.Offer()); Assert.Single(f.Http.Requests);
    }

    [Theory]
    [InlineData("Development", "api.sandbox.push.apple.com", "com.botglobal.nqrb.local.voip")]
    [InlineData("Production", "api.push.apple.com", "com.botglobal.nqrb.voip")]
    public async Task Profile_selects_only_fixed_server_host_and_topic(string profile, string host, string topic)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        f.Registration.DeploymentProfile = profile; f.Delivery.DeploymentProfile = profile;
        await f.EnrollAsync(); await f.DispatchAsync(f.Offer());
        var request = Assert.Single(f.Http.Requests);
        Assert.Equal(host, request.Uri.Host); Assert.Equal(topic, request.Headers["apns-topic"]);
        Assert.Equal(443, request.Uri.Port);
    }

    [Theory]
    [InlineData("profile")]
    [InlineData("key-id")]
    [InlineData("budget-small")]
    [InlineData("budget-large")]
    [InlineData("fanout-zero")]
    [InlineData("fanout-nine")]
    [InlineData("reuse-short")]
    [InlineData("reuse-long")]
    [InlineData("missing-signer")]
    public async Task Invalid_delivery_configuration_isolated_with_zero_new_table_reads(string invalid)
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        switch (invalid)
        {
            case "profile": f.Delivery.DeploymentProfile = "https://attacker.invalid"; break;
            case "key-id": f.Delivery.KeyId = "../secret"; break;
            case "budget-small": f.Delivery.OfferBudgetMilliseconds = 99; break;
            case "budget-large": f.Delivery.OfferBudgetMilliseconds = 2001; break;
            case "fanout-zero": f.Delivery.MaximumTargets = 0; break;
            case "fanout-nine": f.Delivery.MaximumTargets = 9; break;
            case "reuse-short": f.Delivery.JwtReuseMinutes = 19; break;
            case "reuse-long": f.Delivery.JwtReuseMinutes = 51; break;
            case "missing-signer": f.Key.Dispose(); break;
        }
        f.Sql.NewTableReads = 0; await f.DispatchAsync(f.Offer());
        Assert.Single(f.Legacy.Requests); Assert.Empty(f.Http.Requests); Assert.Equal(0, f.Sql.NewTableReads);
    }

    [Fact]
    public async Task Disabled_configuration_does_not_even_read_signer_key_readiness()
    {
        var signer = new ThrowingSigner();
        await using var f = await VoipU2Fixture.CreateAsync(customize: s => s.AddSingleton<INqrbApnsTokenSigner>(signer));
        f.Delivery.Enabled = false;
        Assert.False(f.Services.GetRequiredService<INqrbVoipDeliveryReadiness>().IsReady("Development"));
        await f.DispatchAsync(f.Offer()); Assert.Equal(0, signer.Reads); Assert.Empty(f.Http.Requests);
    }

    [Fact]
    public async Task Slow_noncooperative_signer_is_inside_global_budget_and_never_prepares_after_timeout()
    {
        using var signer = new StalledSigner();
        await using var f = await VoipU2Fixture.CreateAsync(customize: s => s.AddSingleton<INqrbApnsTokenSigner>(signer));
        await f.EnrollAsync(); f.Delivery.OfferBudgetMilliseconds = 100;
        var watch = Stopwatch.StartNew(); await f.DispatchAsync(f.Offer());
        Assert.InRange(watch.ElapsedMilliseconds, 70, 1500); Assert.True(signer.Entered.IsSet);
        signer.Release.Set();
        await Task.Delay(60);
        await using var db = f.Context(); Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
        Assert.Empty(f.Http.Requests);
    }

    [Fact]
    public async Task Eight_noncooperative_transports_exhaust_readiness_until_observed_completion_without_retry()
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        for (var i = 0; i < 8; i++) await f.EnrollAsync();
        using var scope = f.Services.CreateScope();
        var offers = scope.ServiceProvider.GetRequiredService<INqrbVoipOffers>();
        var offer = f.Offer(); var targets = await offers.ResolveAsync(offer, default);
        var prepared = new List<NqrbVoipSendTarget>();
        foreach (var target in targets)
            prepared.Add((await offers.PrepareSendAsync((await offers.TryClaimAsync(offer, target, default))!, default))!);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        f.Http.Reply = async (_, _) => { await release.Task; throw new HttpRequestException("never log token"); };
        var sender = f.Services.GetRequiredService<NqrbApnsVoipSender>(); var jwt = sender.Authorize(default)!;
        using var budget = new CancellationTokenSource(100);
        await Task.WhenAll(prepared.Select(t => sender.SendAsync(offer, t, jwt, budget.Token)));
        Assert.Equal(8, f.Http.Requests.Count); Assert.False(sender.IsReady("Development"));
        Assert.Equal(NqrbApnsOutcome.Unavailable, (await sender.SendAsync(offer, prepared[0], jwt, default)).Outcome);
        Assert.Equal(8, f.Http.Requests.Count);
        release.TrySetResult();
        for (var i = 0; i < 20 && !sender.IsReady("Development"); i++) await Task.Delay(10);
        Assert.True(sender.IsReady("Development"));
    }

    [Fact]
    public async Task Cancelled_offer_stops_a_waiting_resolve_before_any_claim_or_HTTP()
    {
        var source = new StalledOffers(returnTarget: true);
        await using var f = await VoipU2Fixture.CreateAsync(customize: s => s.AddScoped<INqrbVoipOffers>(_ => source));
        var offer = f.Offer(); var sending = f.DispatchAsync(offer);
        await source.Entered.Task.WaitAsync(TimeSpan.FromSeconds(2));
        await f.DispatchAsync(offer with { Kind = IncomingCallNotificationKind.Cancelled });
        await sending.WaitAsync(TimeSpan.FromSeconds(1));
        Assert.False(source.Disposed);
        source.Release.TrySetResult(); await source.Disposal.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.Empty(f.Http.Requests); Assert.Equal(2, f.Legacy.Requests.Count);
    }

    [Fact]
    public async Task Chunked_error_body_is_bounded_before_JSON_parsing()
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        var stream = new CountingStream();
        f.Http.Reply = (_, _) => Task.FromResult(new HttpResponseMessage(HttpStatusCode.BadRequest)
        { Version = HttpVersion.Version20, Content = new StreamContent(stream) });
        await f.DispatchAsync(f.Offer()); Assert.Single(f.Http.Requests);
        Assert.InRange(stream.BytesRead, 1, 1025);
        await using var db = f.Context(); Assert.True((await db.Set<NqrbVoipRegistration>().SingleAsync()).Active);
    }

    [Fact]
    public async Task Real_disconnected_presence_Hub_Identity_Pairing_SQLite_and_signed_HTTP2_create_one_45_second_offer()
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var (input, receipt) = await f.EnrollAsync();
        using var scope = f.Services.CreateScope();
        var p = scope.ServiceProvider;
        await using var calls = new CallingDbContext(new DbContextOptionsBuilder<CallingDbContext>()
            .UseInMemoryDatabase("u2-calls-" + Guid.NewGuid()).Options);
        var accounts = p.GetRequiredService<ICallingAccountDirectory>();
        var eligibility = new NqrbCallEligibilityService(calls, f.Identity.Applications, accounts);
        var blocks = new NqrbBlockService(calls, accounts, f.Identity.Clock);
        var presence = new CallingPresenceAdapter(new NqrbVoipReachabilityTests.DisconnectedPresence(),
            p.GetRequiredService<IPresenceSessionDirectory>(), new NqrbPresenceAccessPolicy(eligibility, blocks),
            p.GetServices<ICallingReachabilityResolver>());
        var registry = new CallSessionRegistry(); registry.Connected("caller", f.CallerIdentity);
        var context = new Context(f.Caller.Principal());
        context.Items[PresenceConnectionCredential.HttpContextItemKey] = f.Caller.Credential();
        var clients = new Clients();
        var hub = new CallingHub(registry, null!, null!, p.GetRequiredService<ICallingParticipantDirectory>(),
            eligibility, p.GetRequiredService<IIncomingCallNotificationDispatcher>(), new Activity(), presence,
            f.Identity.Clock, NullLogger<CallingHub>.Instance) { Context = context, Clients = clients };
        // Existing authorization must still reject an unsaved recipient before any delivery.
        Assert.Equal("call_peer_unavailable", (await Assert.ThrowsAsync<HubException>(() =>
            hub.StartOutgoingCall(new(f.Owner.Authority.MembershipId)))).Message);
        Assert.Empty(f.Http.Requests);
        await new NqrbContactBookService(calls, accounts, f.Identity.Clock)
            .AddAsync(f.Caller.Authority.MembershipId, f.Owner.Authority.MembershipId, default);
        var before = f.Identity.Clock.Now;
        var started = await hub.StartOutgoingCall(new(f.Owner.Authority.MembershipId));
        Assert.True(registry.IsLiveCall(started.CallId));
        Assert.Equal("attempting", registry.DeliveryStatus("caller", started.CallId, before).State);
        var request = Assert.Single(f.Http.Requests);
        using var payload = JsonDocument.Parse(request.Body);
        Assert.Equal(started.CallId.ToString("D"), payload.RootElement.GetProperty("callId").GetString());
        Assert.Equal(before.AddSeconds(45), payload.RootElement.GetProperty("expiresAtUtc").GetDateTimeOffset());
        Assert.Equal(receipt.RegistrationId.ToString("D"), payload.RootElement.GetProperty("registrationId").GetString());
        Assert.Equal(receipt.Generation, payload.RootElement.GetProperty("generation").GetInt64());
        Assert.Equal(1, payload.RootElement.GetProperty("version").GetInt32());
        Assert.Equal(new[] { "aps", "callId", "expiresAtUtc", "generation", "registrationId", "version" },
            payload.RootElement.EnumerateObject().Select(x => x.Name).Order().ToArray());
        Assert.DoesNotContain(f.Owner.Authority.SubjectId, request.Body);
        Assert.DoesNotContain(f.Caller.Authority.SubjectId, request.Body);
        Assert.DoesNotContain(input.Token, request.Body);
        Assert.DoesNotContain(input.PossessionSecret, request.Body);
        Assert.Equal("https", request.Uri.Scheme); Assert.Equal("api.sandbox.push.apple.com", request.Uri.Host);
        Assert.Equal(443, request.Uri.Port); Assert.Equal("/3/device/" + input.Token, request.Uri.AbsolutePath);
        Assert.Equal(HttpVersion.Version20, request.Version); Assert.Equal(HttpVersionPolicy.RequestVersionExact, request.Policy);
        Assert.Equal("voip", request.Headers["apns-push-type"]); Assert.Equal("com.botglobal.nqrb.local.voip", request.Headers["apns-topic"]);
        Assert.Equal("0", request.Headers["apns-expiration"]); Assert.Equal("10", request.Headers["apns-priority"]);
        Assert.Equal(started.CallId.ToString("D"), request.Headers["apns-id"]);
        VerifyJwt(f, request.Headers["Authorization"].Split(' ')[1], before);
        await using var db = f.Context();
        var claim = await db.Set<NqrbVoipOfferClaim>().SingleAsync();
        Assert.True(claim.SendStarted); Assert.Equal(before.AddSeconds(30).ToUnixTimeMilliseconds(), claim.DeadlineUnixMs);
        Assert.Single(f.Legacy.Requests);
        Assert.Equal("incoming_call", f.Legacy.Requests[0].Type);
        Assert.DoesNotContain(f.Logs.Lines, line => line.Contains(input.Token) || line.Contains("/3/device/") ||
            line.Contains(request.Headers["Authorization"]) || line.Contains(input.PossessionSecret));
        Assert.DoesNotContain(f.Logs.Lines, line => line.Contains("System.Net.Http.HttpClient"));
    }

    [Theory]
    [InlineData(200, "", "none", "Accepted", false)]
    [InlineData(400, "BadDeviceToken", "none", "InvalidToken", true)]
    [InlineData(400, "DeviceTokenNotForTopic", "none", "InvalidToken", true)]
    [InlineData(400, "BadTopic", "none", "BadRequest", false)]
    [InlineData(400, "BadPayload", "none", "BadRequest", false)]
    [InlineData(403, "InvalidProviderToken", "none", "Authentication", false)]
    [InlineData(403, "ExpiredProviderToken", "none", "Authentication", false)]
    [InlineData(403, "BadDeviceToken", "none", "Authentication", false)]
    [InlineData(410, "Unregistered", "current", "InvalidToken", true)]
    [InlineData(410, "Unregistered", "none", "Malformed", false)]
    [InlineData(410, "Unregistered", "future", "Malformed", false)]
    [InlineData(410, "ExpiredToken", "current", "InvalidToken", true)]
    [InlineData(410, "ExpiredToken", "none", "Malformed", false)]
    [InlineData(410, "ExpiredToken", "future", "Malformed", false)]
    [InlineData(403, "BadEnvironmentKeyIdInToken", "none", "Authentication", false)]
    [InlineData(403, "UnrelatedKeyIdInToken", "none", "Authentication", false)]
    [InlineData(410, "BadDeviceToken", "current", "Malformed", false)]
    [InlineData(429, "TooManyRequests", "none", "Throttled", false)]
    [InlineData(500, "InternalServerError", "none", "ProviderFailure", false)]
    [InlineData(503, "Shutdown", "none", "ProviderFailure", false)]
    [InlineData(302, "", "none", "Redirect", false)]
    [InlineData(400, "malformed", "none", "Malformed", false)]
    [InlineData(410, "duplicate", "current", "Malformed", false)]
    [InlineData(400, "oversized", "none", "Malformed", false)]
    [InlineData(400, "unknown", "none", "Malformed", false)]
    public async Task Response_matrix_classifies_without_retry_or_broad_invalidation(int status, string reason,
        string timestamp, string outcome, bool invalidate)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        await f.EnrollAsync();
        var body = JsonSerializer.Serialize(new { reason, timestamp = timestamp switch
        { "current" => (long?)f.Identity.Clock.Now.ToUnixTimeMilliseconds(), "future" => f.Identity.Clock.Now.AddDays(1).ToUnixTimeMilliseconds(), _ => null } });
        if (reason == "malformed") body = "{not-json";
        if (reason == "duplicate") body = "{\"reason\":\"Unregistered\",\"reason\":\"Unregistered\"}";
        if (reason == "oversized") body = new string('x', 1025);
        f.Http.Reply = (_, _) => Task.FromResult(U2Http.Response(status, body));
        using var scope = f.Services.CreateScope();
        var offers = scope.ServiceProvider.GetRequiredService<INqrbVoipOffers>();
        var offer = f.Offer(); var target = Assert.Single(await offers.ResolveAsync(offer, default));
        var claim = (await offers.TryClaimAsync(offer, target, default))!;
        var prepared = (await offers.PrepareSendAsync(claim, default))!;
        var sender = f.Services.GetRequiredService<NqrbApnsVoipSender>();
        var result = await sender.SendAsync(offer, prepared, sender.Authorize(default)!, default);
        Assert.Equal(outcome, result.Outcome.ToString()); Assert.Equal(invalidate, result.Invalidate);
        Assert.Single(f.Http.Requests);
        Assert.Null(await offers.PrepareSendAsync(claim, default));
        if (invalidate) Assert.True(await offers.InvalidateAsync(claim, result.InvalidatedAtUtc, default));
        await using var db = f.Context();
        Assert.Equal(!invalidate, (await db.Set<NqrbVoipRegistration>().SingleAsync()).Active);
    }

    [Theory]
    [InlineData("version")]
    [InlineData("network")]
    [InlineData("timeout")]
    [InlineData("malicious-exception")]
    public async Task Provider_failure_does_not_cancel_call_suppress_legacy_retry_or_leak(string failure)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var (input, _) = await f.EnrollAsync();
        f.Http.Reply = (_, _) => failure switch
        {
            "version" => Task.FromResult(new HttpResponseMessage(HttpStatusCode.OK) { Version = HttpVersion.Version11 }),
            "network" => Task.FromException<HttpResponseMessage>(new HttpRequestException(input.Token)),
            "timeout" => Task.FromException<HttpResponseMessage>(new TaskCanceledException(input.Token)),
            _ => Task.FromException<HttpResponseMessage>(new Exception(input.Token))
        };
        await f.DispatchAsync(f.Offer());
        Assert.Single(f.Legacy.Requests); Assert.Single(f.Http.Requests);
        await using var db = f.Context(); Assert.True((await db.Set<NqrbVoipRegistration>().SingleAsync()).Active);
        Assert.DoesNotContain(f.Logs.Lines, l => l.Contains(input.Token) || l.Contains("/3/device/"));
    }

    [Theory]
    [InlineData(IncomingCallNotificationKind.Offered, false)]
    [InlineData(IncomingCallNotificationKind.Cancelled, true)]
    [InlineData(IncomingCallNotificationKind.AnsweredElsewhere, true)]
    [InlineData(IncomingCallNotificationKind.Expired, true)]
    public async Task Disabled_or_terminal_retains_original_kind_and_never_reads_or_sends(IncomingCallNotificationKind kind, bool enabled)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        await f.EnrollAsync(); f.Delivery.Enabled = enabled; f.Sql.NewTableReads = 0;
        await f.DispatchAsync(f.Offer() with { Kind = kind });
        Assert.Single(f.Legacy.Requests); Assert.Empty(f.Http.Requests); Assert.Equal(0, f.Sql.NewTableReads);
        Assert.Equal(kind switch { IncomingCallNotificationKind.Offered => "incoming_call", IncomingCallNotificationKind.Cancelled => "incoming_call_cancelled",
            IncomingCallNotificationKind.AnsweredElsewhere => "incoming_call_answered_elsewhere", _ => "incoming_call_expired" }, f.Legacy.Requests[0].Type);
    }

    [Theory]
    [InlineData("enpo")]
    [InlineData("familygames")]
    [InlineData(" NQRB ")]
    public async Task Other_apps_never_touch_new_route_even_with_throwing_configuration(string app)
    {
        var original = new IncomingCallNotificationDispatcher(new AnyApplication(), new U2Legacy());
        var throwing = new ThrowingOptions();
        using var services = new ServiceCollection().BuildServiceProvider();
        var dispatch = new NqrbIncomingCallDispatch(original, services, throwing);
        foreach (var kind in Enum.GetValues<IncomingCallNotificationKind>())
            await dispatch.DispatchAsync(new(app, "callee", Guid.NewGuid(), kind, "caller", DateTimeOffset.UtcNow.AddSeconds(45)), default);
        Assert.Equal(0, throwing.Reads);
    }

    [Fact]
    public async Task Original_failure_is_preserved_and_prevents_new_delivery()
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        f.Legacy.Fail = true;
        Assert.Equal("legacy_fixture_failure", (await Assert.ThrowsAsync<InvalidOperationException>(() => f.DispatchAsync(f.Offer()))).Message);
        Assert.Empty(f.Http.Requests);
    }

    [Fact]
    public async Task Persistent_claim_blocks_replay_across_coordinators_and_fanout_is_at_most_eight()
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        for (var i = 0; i < 10; i++) await f.EnrollAsync();
        var offer = f.Offer();
        await f.DispatchAsync(offer);
        Assert.Equal(8, f.Http.Requests.Count);
        var second = new NqrbVoipDispatchCoordinator(f.Services.GetRequiredService<IServiceScopeFactory>(),
            Options.Create(f.Delivery), f.Identity.Clock,
            NullLogger<NqrbVoipDispatchCoordinator>.Instance, f.Services.GetRequiredService<NqrbVoipDispatchCapacity>());
        await second.DispatchAsync(offer, default);
        Assert.Equal(8, f.Http.Requests.Count);
        await using var db = f.Context(); Assert.Equal(8, await db.Set<NqrbVoipOfferClaim>().CountAsync());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Whole_offer_budget_bounds_fanout_including_noncooperative_HTTP(bool cooperative)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        for (var i = 0; i < 8; i++) await f.EnrollAsync();
        f.Delivery.OfferBudgetMilliseconds = 150;
        var released = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var completed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        f.Http.Reply = async (_, ct) =>
        {
            try { if (cooperative) await released.Task.WaitAsync(ct); else await released.Task; return U2Http.Response(200, ""); }
            finally { completed.TrySetResult(); }
        };
        var elapsed = Stopwatch.StartNew(); await f.DispatchAsync(f.Offer()); elapsed.Stop();
        Assert.InRange(elapsed.ElapsedMilliseconds, 100, 1500);
        Assert.Single(f.Http.Requests); Assert.Single(f.Legacy.Requests);
        released.TrySetResult(); await completed.Task.WaitAsync(TimeSpan.FromSeconds(2));
        await Task.Delay(40);
        await using var db = f.Context(); Assert.Equal(1, await db.Set<NqrbVoipOfferClaim>().CountAsync());
    }

    [Fact]
    public async Task Noncooperative_scoped_resolver_keeps_its_scope_alive_until_completion_and_is_observed()
    {
        var stalled = new StalledOffers();
        await using var f = await VoipU2Fixture.CreateAsync(customize: s => s.AddScoped<INqrbVoipOffers>(_ => stalled));
        f.Delivery.OfferBudgetMilliseconds = 100;
        await f.DispatchAsync(f.Offer());
        Assert.False(stalled.Disposed); Assert.Empty(f.Http.Requests);
        stalled.Release.TrySetResult();
        await stalled.Disposal.Task.WaitAsync(TimeSpan.FromSeconds(2));
        Assert.True(stalled.Disposed); Assert.Empty(f.Http.Requests);
    }

    [Fact]
    public async Task Terminal_before_offer_and_expired_claim_never_send()
    {
        await using var f = await VoipU2Fixture.CreateAsync(); await f.EnrollAsync();
        var offer = f.Offer();
        await f.DispatchAsync(offer with { Kind = IncomingCallNotificationKind.Cancelled });
        await f.DispatchAsync(offer); Assert.Empty(f.Http.Requests);
        using var scope = f.Services.CreateScope(); var offers = scope.ServiceProvider.GetRequiredService<INqrbVoipOffers>();
        var other = f.Offer(); var target = Assert.Single(await offers.ResolveAsync(other, default));
        var claim = (await offers.TryClaimAsync(other, target, default))!;
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
        Assert.Null(await offers.PrepareSendAsync(claim, default)); Assert.Empty(f.Http.Requests);
    }

    [Theory]
    [InlineData("rotate")]
    [InlineData("delete")]
    [InlineData("old-timestamp")]
    public Task Provider_rejection_is_conditional_under_rotation_delete_and_timestamp_races(string race) =>
        CheckRejectionRaceAsync(race, "Unregistered");

    [Theory]
    [InlineData("rotate")]
    [InlineData("delete")]
    [InlineData("old-timestamp")]
    public Task ExpiredToken_preserves_exact_generation_and_timestamp_invalidation(string race) =>
        CheckRejectionRaceAsync(race, "ExpiredToken");

    private static async Task CheckRejectionRaceAsync(string race, string reason)
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var (input, receipt) = await f.EnrollAsync();
        f.Http.Reply = async (_, _) =>
        {
            using var scope = f.Services.CreateScope();
            var registrations = scope.ServiceProvider.GetRequiredService<INqrbVoipRegistrations>();
            if (race == "rotate")
                Assert.Equal(NqrbVoipRegistrationStatus.Success, (await registrations.PutAsync(f.Owner.Authority, new()
                { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret, OperationId = Guid.NewGuid(),
                    RegistrationId = receipt.RegistrationId, ExpectedGeneration = receipt.Generation, Token = new string('A', 64) }, default)).Status);
            if (race == "delete")
                Assert.Equal(NqrbVoipRegistrationStatus.Success, (await registrations.DeleteAsync(f.Owner.Authority, new()
                { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret, OperationId = Guid.NewGuid(),
                    RegistrationId = receipt.RegistrationId, ExpectedGeneration = receipt.Generation }, default)).Status);
            return U2Http.Response(410, JsonSerializer.Serialize(new { reason,
                timestamp = f.Identity.Clock.Now.AddSeconds(race == "old-timestamp" ? -1 : 0).ToUnixTimeMilliseconds() }));
        };
        await f.DispatchAsync(f.Offer());
        await using var db = f.Context(); var row = await db.Set<NqrbVoipRegistration>().SingleAsync();
        Assert.Equal(race != "delete", row.Active);
        Assert.Equal(race == "delete", row.TokenRejected);
        Assert.Single(f.Http.Requests);
    }

    [Fact]
    public async Task Signer_ES256_reuses_bounded_JOSE_token_handles_concurrency_and_fails_closed_on_clock_rollback()
    {
        await using var f = await VoipU2Fixture.CreateAsync();
        var signer = f.Services.GetRequiredService<INqrbApnsTokenSigner>();
        var tokens = await Task.WhenAll(Enumerable.Range(0, 32).Select(_ => Task.Run(() => signer.GetToken(default))));
        Assert.Single(tokens.Distinct()); VerifyJwt(f, tokens[0]!, f.Identity.Clock.Now);
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddMinutes(39);
        Assert.Equal(tokens[0], signer.GetToken(default));
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddMinutes(1);
        var next = signer.GetToken(default); Assert.NotEqual(tokens[0], next); VerifyJwt(f, next!, f.Identity.Clock.Now);
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(-1);
        Assert.False(signer.IsReady); Assert.Null(signer.GetToken(default));
        Assert.False(f.Services.GetRequiredService<INqrbVoipDeliveryReadiness>().IsReady("Development"));
        Assert.DoesNotContain("TEAM000001", JsonSerializer.Serialize(f.Delivery));
        Assert.Equal("{}", JsonSerializer.Serialize(f.Key));
        Assert.Equal(nameof(NqrbApnsSigningKey), f.Key.ToString());
        Assert.Equal(nameof(NqrbApnsVoipOptions), f.Delivery.ToString());
    }

    [Fact]
    public void Production_transport_has_no_redirects_proxy_cookies_TLS_bypass_or_factory_handlers()
    {
        using var handler = NqrbApnsTransport.CreateHandler();
        Assert.False(handler.AllowAutoRedirect); Assert.False(handler.UseProxy); Assert.False(handler.UseCookies);
        Assert.Null(handler.SslOptions.RemoteCertificateValidationCallback);
        using var transport = new NqrbApnsTransport(handler);
        Assert.Null(handler.ActivityHeadersPropagator);
        Assert.Equal(TimeSpan.FromSeconds(1), handler.ConnectTimeout);
        Assert.Equal(TimeSpan.FromMinutes(10), handler.PooledConnectionLifetime);
        using var invalid = ECDsa.Create(ECCurve.NamedCurves.nistP384);
        using var rejected = NqrbApnsSigningKey.FromPkcs8(invalid.ExportPkcs8PrivateKey());
        using var malformed = NqrbApnsSigningKey.FromPkcs8([1, 2, 3]);
        Assert.False(rejected.IsUsable); Assert.False(malformed.IsUsable);
    }

    private static void VerifyJwt(VoipU2Fixture f, string token, DateTimeOffset issued)
    {
        var pieces = token.Split('.'); Assert.Equal(3, pieces.Length);
        static byte[] Decode(string s) => Convert.FromBase64String(s.Replace('-', '+').Replace('_', '/').PadRight((s.Length + 3) / 4 * 4, '='));
        using var header = JsonDocument.Parse(Decode(pieces[0])); using var claims = JsonDocument.Parse(Decode(pieces[1]));
        Assert.Equal("ES256", header.RootElement.GetProperty("alg").GetString()); Assert.Equal(f.Delivery.KeyId, header.RootElement.GetProperty("kid").GetString());
        Assert.Equal(f.Delivery.TeamId, claims.RootElement.GetProperty("iss").GetString()); Assert.Equal(issued.ToUnixTimeSeconds(), claims.RootElement.GetProperty("iat").GetInt64());
        Assert.Equal(64, Decode(pieces[2]).Length);
        Assert.True(f.VerificationKey.VerifyData(Encoding.ASCII.GetBytes(pieces[0] + "." + pieces[1]), Decode(pieces[2]),
            HashAlgorithmName.SHA256, DSASignatureFormat.IeeeP1363FixedFieldConcatenation));
    }
    private sealed class HttpTelemetryCapture : EventListener, IObserver<DiagnosticListener>, IObserver<KeyValuePair<string, object?>>
    {
        public ConcurrentQueue<string> Events { get; } = new();
        public ConcurrentQueue<string> Diagnostics { get; } = new();
        public ConcurrentQueue<string> Activities { get; } = new();
        private readonly List<IDisposable> subscriptions = [];
        private readonly ActivityListener activities;
        public HttpTelemetryCapture()
        {
            subscriptions.Add(DiagnosticListener.AllListeners.Subscribe(this));
            activities = new ActivityListener
            {
                ShouldListenTo = s => s.Name == "System.Net.Http",
                Sample = (ref ActivityCreationOptions<ActivityContext> _) => ActivitySamplingResult.AllDataAndRecorded,
                SampleUsingParentId = (ref ActivityCreationOptions<string> _) => ActivitySamplingResult.AllDataAndRecorded,
                ActivityStopped = a => Activities.Enqueue(a.OperationName + " " + string.Join(" ", a.TagObjects) +
                    " " + string.Join(" ", a.Events.Select(e => e.Name + string.Join(" ", e.Tags))))
            };
            ActivitySource.AddActivityListener(activities);
        }
        protected override void OnEventSourceCreated(EventSource source)
        { if (source.Name == "System.Net.Http") EnableEvents(source, EventLevel.Informational, EventKeywords.All); }
        protected override void OnEventWritten(EventWrittenEventArgs e) =>
            Events?.Enqueue(e.EventName + " " + string.Join(" ", e.Payload?.Select(x => x?.ToString()) ?? []));
        public void OnNext(DiagnosticListener listener)
        { if (listener.Name == "HttpHandlerDiagnosticListener") subscriptions.Add(listener.Subscribe(this)); }
        public void OnNext(KeyValuePair<string, object?> value)
        {
            // Inspect only diagnostic payloads; never invoke framework internals.
            var fields = value.Value?.GetType().GetProperties().Select(p => p.GetValue(value.Value)?.ToString()) ?? [];
            Diagnostics.Enqueue(value.Key + " " + string.Join(" ", fields));
        }
        public void OnError(Exception error) { }
        public void OnCompleted() { }
        public void Clear() { Events.Clear(); Diagnostics.Clear(); Activities.Clear(); }
        public override void Dispose()
        { foreach (var s in subscriptions) s.Dispose(); activities.Dispose(); base.Dispose(); }
    }
    private sealed class ThrowingOptions : IOptions<NqrbApnsVoipOptions>
    { public int Reads; public NqrbApnsVoipOptions Value { get { Reads++; throw new InvalidOperationException(); } } }
    private sealed class ReadinessBarrier(Action block) : INqrbApnsTokenSigner
    {
        public bool IsReady { get { block(); return true; } }
        public string? GetToken(CancellationToken ct) => "fixture";
    }
    private sealed class CallbackOffers : INqrbVoipOffers, IDisposable
    {
        public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource CallbackEntered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource WorkRelease { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Disposed { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public ManualResetEventSlim CallbackRelease { get; } = new();
        public int CallbackCount, DisposeCount;
        public bool CallbackTimedOut, CallbackObservedDisposed, ThrowFromCallback;
        private CancellationTokenRegistration registration;
        public async Task<IReadOnlyList<NqrbVoipTarget>> ResolveAsync(IncomingCallNotification o, CancellationToken ct)
        {
            registration = ct.Register(() =>
            {
                Interlocked.Increment(ref CallbackCount); CallbackEntered.TrySetResult();
                CallbackTimedOut = !CallbackRelease.Wait(TimeSpan.FromSeconds(8));
                CallbackObservedDisposed = Volatile.Read(ref DisposeCount) != 0;
                if (ThrowFromCallback) throw new InvalidOperationException("fixture callback fault");
            });
            Entered.TrySetResult(); await WorkRelease.Task;
            return [new(Guid.NewGuid(), 1)];
        }
        public Task<NqrbVoipClaim?> TryClaimAsync(IncomingCallNotification o, NqrbVoipTarget t, CancellationToken ct) => throw new InvalidOperationException("cancelled work must not claim");
        public Task<NqrbVoipSendTarget?> PrepareSendAsync(NqrbVoipClaim c, CancellationToken ct) => throw new NotSupportedException();
        public Task<bool> InvalidateAsync(NqrbVoipClaim c, DateTimeOffset? at, CancellationToken ct) => throw new NotSupportedException();
        public Task<int> PruneClaimsAsync(CancellationToken ct) => throw new NotSupportedException();
        public void Dispose()
        {
            CallbackRelease.Set(); WorkRelease.TrySetResult(); registration.Dispose();
            Interlocked.Increment(ref DisposeCount); Disposed.TrySetResult();
        }
    }
    private sealed class AnyApplication : IPlatformClientApplicationResolver
    { public Task<PlatformClientDescriptor?> FindByClientKeyAsync(string clientKey, CancellationToken ct) => Task.FromResult<PlatformClientDescriptor?>(new(Guid.NewGuid(), clientKey, "Fixture", true)); }
    private sealed class StalledOffers(bool returnTarget = false) : INqrbVoipOffers, IDisposable
    {
        public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Release { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Disposal { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public bool Disposed;
        public async Task<IReadOnlyList<NqrbVoipTarget>> ResolveAsync(IncomingCallNotification offer, CancellationToken ct)
        {
            Entered.TrySetResult(); await Release.Task; Assert.False(Disposed);
            if (returnTarget) return [new(Guid.NewGuid(), 1)];
            throw new Exception("sensitive provider token must not escape");
        }
        public Task<NqrbVoipClaim?> TryClaimAsync(IncomingCallNotification o, NqrbVoipTarget t, CancellationToken ct) => throw new NotSupportedException();
        public Task<NqrbVoipSendTarget?> PrepareSendAsync(NqrbVoipClaim c, CancellationToken ct) => throw new NotSupportedException();
        public Task<bool> InvalidateAsync(NqrbVoipClaim c, DateTimeOffset? at, CancellationToken ct) => throw new NotSupportedException();
        public Task<int> PruneClaimsAsync(CancellationToken ct) => throw new NotSupportedException();
        public void Dispose() { Disposed = true; Disposal.TrySetResult(); }
    }
    private sealed class ThrowingSigner : INqrbApnsTokenSigner
    {
        public int Reads;
        public bool IsReady { get { Reads++; throw new InvalidOperationException(); } }
        public string? GetToken(CancellationToken ct) { Reads++; throw new InvalidOperationException(); }
    }
    private sealed class StalledSigner : INqrbApnsTokenSigner, IDisposable
    {
        public ManualResetEventSlim Entered { get; } = new();
        public ManualResetEventSlim Release { get; } = new();
        public bool IsReady => true;
        public string? GetToken(CancellationToken ct) { Entered.Set(); Release.Wait(TimeSpan.FromSeconds(2)); return "fixture"; }
        public void Dispose() { Release.Set(); }
    }
    private sealed class CountingStream : Stream
    {
        public int BytesRead;
        public override bool CanRead => true; public override bool CanSeek => false; public override bool CanWrite => false;
        public override long Length => throw new NotSupportedException(); public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
        public override int Read(byte[] buffer, int offset, int count) { Array.Fill(buffer, (byte)'x', offset, count); BytesRead += count; return count; }
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
        { buffer.Span.Fill((byte)'x'); BytesRead += buffer.Length; return ValueTask.FromResult(buffer.Length); }
        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }
    private sealed class Context(System.Security.Claims.ClaimsPrincipal principal) : HubCallerContext
    {
        public override string ConnectionId => "caller";
        public override string? UserIdentifier => null;
        public override System.Security.Claims.ClaimsPrincipal User => principal;
        public override IDictionary<object, object?> Items { get; } = new Dictionary<object, object?>();
        public override IFeatureCollection Features { get; } = new FeatureCollection();
        public override CancellationToken ConnectionAborted => default;
        public override void Abort() { }
    }
    private sealed class Clients : IHubCallerClients, IClientProxy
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
    private sealed class Activity : ICallActivityService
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
}
