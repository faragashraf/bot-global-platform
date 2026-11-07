using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using System.Security.Claims;
using BotGlobal.Calling.Application;
using BotGlobal.Calling.Realtime;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Identity.Application;
using BotGlobal.Identity.Infrastructure;
using BotGlobal.Identity.Infrastructure.Persistence;
using BotGlobal.Pairing;
using BotGlobal.Pairing.Application.Voip;
using BotGlobal.Pairing.Domain;
using BotGlobal.Pairing.Endpoints;
using BotGlobal.Pairing.Infrastructure.Persistence;
using BotGlobal.UnitTests.Identity;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.DataProtection;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.RateLimiting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.AspNetCore.SignalR;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.EntityFrameworkCore.Metadata;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using Npgsql;

namespace BotGlobal.UnitTests.Pairing;

public sealed class NqrbVoipRegistrationTests
{
    private const string RegistrationUrl = "/api/mobile/nqrb/voip/registrations";

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Old_holder_actual_successor_counter_cannot_authorize_PUT_or_direct_transfer(bool sameAccount)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db); var input = Input();
        var first = await Put(service, f.Owner, input);
        await Revoke(f);
        var b = sameAccount ? await NewSession(f, f.Owner) : await f.Identity.AddAsync();
        var toB = await Prepared(f, service, b.Authority, Transfer(input));
        var second = (await service.TransferAsync(b.Authority, toB, default)).Receipt!;
        var oldA = await NewSession(f, f.Owner);
        await using var app = await f.ApiAsync(); using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", oldA.Token);
        var before = JsonSerializer.Serialize(await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync());
        foreach (var rebind in new[] { false, true })
        {
            var hostile = await client.PutAsJsonAsync(RegistrationUrl, Next(input, second, rebind, Token()));
            Assert.Equal(HttpStatusCode.Conflict, hostile.StatusCode); Assert.Equal("", await hostile.Content.ReadAsStringAsync());
        }
        foreach (var anchor in new[] { input.OperationId, Guid.NewGuid(), toB.OperationId })
        {
            // Even knowing B's anchor cannot displace a live unreleased B.
            var hostile = Transfer(input, predecessor: anchor);
            Assert.Equal(HttpStatusCode.Conflict, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer", hostile)).StatusCode);
            var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, hostile));
            Assert.Equal(HttpStatusCode.Conflict, response.StatusCode); Assert.Equal("", await response.Content.ReadAsStringAsync());
        }
        Assert.Equal(before, JsonSerializer.Serialize(await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()));
        // Legitimate B same-owner rotation and retry are still accepted; new opaque lineage is mandatory.
        var rotate = Next(input, second, token: Token()); var third = await Put(service, b, rotate);
        Assert.Equal(third, await Put(service, b, rotate)); Assert.True(third.Generation > second.Generation);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.DeleteAsync(b.Authority, Delete(input, third), default)).Status);
        var authorized = await PreparedApi(f, client, Transfer(input, token: rotate.Token, predecessor: rotate.OperationId));
        Assert.Equal(HttpStatusCode.OK, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer", authorized)).StatusCode);
        Assert.Equal(oldA.Authority.SessionId, (await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).SessionId);
        Assert.Equal(first.RegistrationId, third.RegistrationId);
    }

    [Theory]
    [InlineData(0)] // P0 only: A rotation never arrived
    [InlineData(1)] // P1 only: A rotation committed, B transfer never arrived
    [InlineData(2)] // T1 committed: both responses lost
    public async Task Two_phase_API_repeated_B_C_D_loss_has_two_durable_anchors_and_two_requests_per_step(int history)
    {
        await using var f = await Fixture.CreateAsync(); await using var db = f.Context();
        var service = f.Service(db); var p0 = Input(); var receipt = await Put(service, f.Owner, p0);
        var p1 = Next(p0, receipt, token: Token());
        if (history > 0) await Put(service, f.Owner, p1); // response is lost
        await Revoke(f);
        var state = new DurableHandoff { Candidates = [p0.OperationId, p1.OperationId] };
        await using var app = await f.ApiAsync(); using var client = app.GetTestClient();
        var actualAnchor = history == 0 ? p0.OperationId : p1.OperationId;
        for (var step = 0; step < 9; step++) // B/C/D repeated; no operation-history collection
        {
            var target = await f.Identity.AddAsync(); client.DefaultRequestHeaders.Authorization = new("Bearer", target.Token);
            var before = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
            var transfer = Transfer(p0, token: Token());
            var prep = Preparation(f, transfer, state.Candidates);
            state.Deadline = prep.DeadlineUnixMs; // durable BEFORE even non-binding prepare
            state.Preparing = prep; state.Committing = null;
            Assert.True(JsonSerializer.Serialize(state).Length < 8192);
            state = JsonSerializer.Deserialize<DurableHandoff>(JsonSerializer.Serialize(state))!;
            var attempts = 0;
            var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", state.Preparing); attempts++;
            Assert.Equal(HttpStatusCode.OK, response.StatusCode);
            var prepared = (await response.Content.ReadFromJsonAsync<NqrbVoipTransferPreparation>())!;
            Assert.Equal(actualAnchor, prepared.MatchedCandidate);
            var afterPrepare = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
            Assert.Equal(before.Generation, afterPrepare.Generation); Assert.Equal(before.BindingOperationDigest, afterPrepare.BindingOperationDigest);
            Assert.Equal(before.SessionId, afterPrepare.SessionId); Assert.Equal(before.ProtectedToken, afterPrepare.ProtectedToken);
            Assert.Equal(before.TokenFingerprint, afterPrepare.TokenFingerprint);
            Assert.Equal(before.PreparationVersion + 1, afterPrepare.PreparationVersion);
            var losePrepare = step > 0 && step % 3 == 1;
            if (!losePrepare)
            {
                // Atomic Keychain write BEFORE commit. This collapses P0/P1 to one proven source.
                state.Candidates = [prepared.MatchedCandidate, transfer.OperationId];
                state.Preparing = null; state.Committing = WithPreparation(transfer, prepared);
                // Restart after the atomic Keychain phase transition: no old candidate/request
                // history remains, and the exact commit body/capability survives before dispatch.
                Assert.True(JsonSerializer.Serialize(state).Length < 8192);
                state = JsonSerializer.Deserialize<DurableHandoff>(JsonSerializer.Serialize(state))!;
                Assert.Null(state.Preparing); Assert.NotNull(state.Committing);
                if (step == 0 ? history == 2 : step % 3 == 0)
                {
                    Assert.Equal(HttpStatusCode.OK, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer", state.Committing)).StatusCode);
                    attempts++; actualAnchor = transfer.OperationId; // response deliberately not persisted
                }
            }
            // Offline cancellation/logout never needs an old bearer in durable state. Model restart
            // through actual serialization of the fixed shape, retaining unresolved source/target.
            state.Preparing = null; state.Committing = null; client.DefaultRequestHeaders.Authorization = null;
            var persisted = JsonSerializer.Serialize(state);
            Assert.DoesNotContain(target.Token, persisted); Assert.DoesNotContain(target.Authority.SubjectId, persisted);
            Assert.True(persisted.Length < 512); Assert.InRange(state.Candidates.Length, 1, 2); Assert.InRange(attempts, 1, 2);
            state = JsonSerializer.Deserialize<DurableHandoff>(persisted)!;
            Assert.Contains(actualAnchor, state.Candidates);
            await RevokeSession(f, target);
            f.Identity.Clock.Now = DateTimeOffset.FromUnixTimeMilliseconds(state.Deadline + 1);
            // Delayed old commit is impossible after logout/deadline, including when prep reply was lost.
            var stale = await service.TransferAsync(target.Authority, WithPreparation(transfer, prepared), default);
            Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, stale.Status);
        }
        var final = await f.Identity.AddAsync(); client.DefaultRequestHeaders.Authorization = new("Bearer", final.Token);
        var intent = Transfer(p0, token: Token());
        var positive = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, intent, state.Candidates));
        Assert.Equal(HttpStatusCode.OK, positive.StatusCode);
        var committed = await client.PostAsJsonAsync(RegistrationUrl + "/transfer",
            WithPreparation(intent, (await positive.Content.ReadFromJsonAsync<NqrbVoipTransferPreparation>())!));
        Assert.Equal(HttpStatusCode.OK, committed.StatusCode);
        await AssertOnlySuccessor(f, service, p0, (await committed.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!, final, intent.Token);
    }

    private sealed class DurableHandoff
    {
        public Guid[] Candidates { get; set; } = [];
        public long Deadline { get; set; }
        public PrepareNqrbVoipTransfer? Preparing { get; set; }
        public TransferNqrbVoipRegistration? Committing { get; set; }
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Live_uncertain_target_is_fenced_by_fixed_deadline_before_next_preparation(bool commitBeforeExpiry)
    {
        await using var f = await Fixture.CreateAsync(); await using var db = f.Context();
        var service = f.Service(db); var input = Input(); var first = await Put(service, f.Owner, input); await Revoke(f);
        var b = await f.Identity.AddAsync(); var c = await f.Identity.AddAsync();
        var tb = Transfer(input); var pb = Preparation(f, tb);
        var preparedB = (await service.PrepareTransferAsync(b.Authority, pb, default)).Preparation!;
        var cb = WithPreparation(tb, preparedB);
        var tc = Transfer(input); var candidates = new[] { input.OperationId, tb.OperationId };
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PrepareTransferAsync(c.Authority, Preparation(f, tc, candidates), default)).Status);
        // Source A is already dead, but pending target B is still live: no premature C pair.
        var retry = await service.PrepareTransferAsync(b.Authority, pb, default);
        Assert.Equal(preparedB.Capability, retry.Preparation!.Capability); // lost prepare response is idempotent
        Assert.Equal(first.Generation, (await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).Generation);
        if (commitBeforeExpiry)
        {
            var rb = await service.TransferAsync(b.Authority, cb, default); Assert.Equal(NqrbVoipRegistrationStatus.Success, rb.Status);
            Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PrepareTransferAsync(c.Authority, Preparation(f, tc, candidates), default)).Status);
            // Authoritative logout/release, never a client-only "cancelled" flag.
            await RevokeSession(f, b);
        }
        f.Identity.Clock.Now = DateTimeOffset.FromUnixTimeMilliseconds(pb.DeadlineUnixMs + 1);
        var pc = await service.PrepareTransferAsync(c.Authority, Preparation(f, tc, candidates), default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, pc.Status);
        Assert.Equal(commitBeforeExpiry ? tb.OperationId : input.OperationId, pc.Preparation!.MatchedCandidate);
        Assert.Equal(NqrbVoipRegistrationStatus.Invalid, (await service.PrepareTransferAsync(b.Authority, pb, default)).Status);
        Assert.NotEqual(NqrbVoipRegistrationStatus.Success, (await service.TransferAsync(b.Authority, cb, default)).Status);
        var rc = await service.TransferAsync(c.Authority, WithPreparation(tc, pc.Preparation), default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, rc.Status);
        Assert.NotEqual(NqrbVoipRegistrationStatus.Success, (await service.TransferAsync(b.Authority, cb, default)).Status);
        await AssertOnlySuccessor(f, service, input, rc.Receipt!, c, input.Token);
    }

    [Fact]
    public async Task Old_commit_already_in_flight_loses_preparation_CAS_after_deadline_without_old_bearer()
    {
        await using var f = await Fixture.CreateAsync(); await using var setup = f.Context();
        var service = f.Service(setup); var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var b = await f.Identity.AddAsync(); var c = await f.Identity.AddAsync();
        var tb = await Prepared(f, service, b.Authority, Transfer(input));
        var read = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var delayed = f.Context(new BeforeTransaction(async () => { read.SetResult(); await resume.Task.WaitAsync(TimeSpan.FromSeconds(10)); }));
        var pending = f.Service(delayed).TransferAsync(b.Authority, tb, default);
        await read.Task.WaitAsync(TimeSpan.FromSeconds(10));
        NqrbVoipRegistrationResult next;
        try
        {
            f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
            // B remains eligible. Expired cap + independent preparation CAS fence this exact late request.
            next = await PrepareAndTransfer(f, service, c.Authority, Transfer(input));
        }
        finally { resume.SetResult(); }
        Assert.Equal(NqrbVoipRegistrationStatus.Success, next.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await pending.WaitAsync(TimeSpan.FromSeconds(10))).Status);
        await AssertOnlySuccessor(f, service, input, next.Receipt!, c, input.Token);
    }

    [Theory]
    [InlineData("missing")]
    [InlineData("tampered")]
    [InlineData("expired")]
    [InlineData("session")]
    [InlineData("app")]
    [InlineData("token")]
    [InlineData("operation")]
    [InlineData("predecessor")]
    [InlineData("proof")]
    [InlineData("installation")]
    [InlineData("profile")]
    public async Task Preparation_capability_is_exact_body_session_install_profile_and_deadline_bound(string fault)
    {
        await using var f = await Fixture.CreateAsync(); await using var db = f.Context();
        var service = f.Service(db); var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var b = await f.Identity.AddAsync(); var other = await NewSession(f, b);
        var prepared = await Prepared(f, service, b.Authority, Transfer(input));
        var request = new TransferNqrbVoipRegistration
        {
            InstallationId = fault == "installation" ? Guid.NewGuid() : prepared.InstallationId,
            PossessionSecret = fault == "proof" ? Secret() : prepared.PossessionSecret,
            Token = fault == "token" ? Token() : prepared.Token,
            PredecessorOperationId = fault == "predecessor" ? Guid.NewGuid() : prepared.PredecessorOperationId,
            OperationId = fault == "operation" ? Guid.NewGuid() : prepared.OperationId,
            PreparationCapability = fault == "missing" ? "" : fault == "tampered" ? "x" + prepared.PreparationCapability[1..] : prepared.PreparationCapability
        };
        if (fault == "expired") f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
        var session = fault == "session" ? other.Authority : fault == "app" ? b.Authority with { ApplicationId = Guid.NewGuid() } : b.Authority;
        var before = JsonSerializer.Serialize(await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync());
        var result = await (fault == "profile" ? f.Service(db, f.Configuration("Production")) : service).TransferAsync(session, request, default);
        Assert.NotEqual(NqrbVoipRegistrationStatus.Success, result.Status); Assert.Null(result.Receipt);
        Assert.Equal(before, JsonSerializer.Serialize(await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()));
        Assert.Equal(nameof(TransferNqrbVoipRegistration), request.ToString());
    }

    [Fact]
    public async Task Prepared_source_seal_blocks_late_same_owner_PUT_even_with_exact_current_counter()
    {
        await using var f = await Fixture.CreateAsync(); await using var db = f.Context();
        var service = f.Service(db); var input = Input(); var first = await Put(service, f.Owner, input);
        var released = (await service.DeleteAsync(f.Owner.Authority, Delete(input, first), default)).Receipt!;
        var b = await f.Identity.AddAsync(); var prepared = await Prepared(f, service, b.Authority, Transfer(input));
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, Next(input, released), default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.TransferAsync(b.Authority, prepared, default)).Status);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task PUT_snapshot_before_preparation_cannot_escape_source_seal(bool transferCommitted)
    {
        await using var f = await Fixture.CreateAsync(); await using var setup = f.Context();
        var service = f.Service(setup); var input = Input(); var first = await Put(service, f.Owner, input);
        var released = (await service.DeleteAsync(f.Owner.Authority, Delete(input, first), default)).Receipt!;
        var b = await f.Identity.AddAsync();
        var read = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var delayed = f.Context(new BeforeTransaction(async () => { read.SetResult(); await resume.Task.WaitAsync(TimeSpan.FromSeconds(10)); }));
        var put = f.Service(delayed).PutAsync(f.Owner.Authority, Next(input, released, token: Token()), default);
        await read.Task.WaitAsync(TimeSpan.FromSeconds(10));
        TransferNqrbVoipRegistration prepared;
        try
        {
            prepared = await Prepared(f, service, b.Authority, Transfer(input));
            if (transferCommitted) Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.TransferAsync(b.Authority, prepared, default)).Status);
        }
        finally { resume.SetResult(); }
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await put.WaitAsync(TimeSpan.FromSeconds(10))).Status);
        var final = await service.TransferAsync(b.Authority, prepared, default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, final.Status);
        Assert.Equal(released.Generation + 1, final.Receipt!.Generation);
        await AssertOnlySuccessor(f, service, input, final.Receipt, b, input.Token);
    }

    [Theory]
    [InlineData("empty", HttpStatusCode.BadRequest)]
    [InlineData("three", HttpStatusCode.BadRequest)]
    [InlineData("duplicate", HttpStatusCode.BadRequest)]
    [InlineData("zero", HttpStatusCode.BadRequest)]
    [InlineData("operation", HttpStatusCode.BadRequest)]
    [InlineData("expired", HttpStatusCode.BadRequest)]
    [InlineData("long", HttpStatusCode.BadRequest)]
    [InlineData("proof", HttpStatusCode.Conflict)]
    [InlineData("unknown", HttpStatusCode.Conflict)]
    [InlineData("token", HttpStatusCode.BadRequest)]
    public async Task Prepare_API_rejects_unbounded_or_unproven_input_without_state_or_sidechannel(string fault, HttpStatusCode expected)
    {
        await using var f = await Fixture.CreateAsync(); await using var db = f.Context();
        var service = f.Service(db); var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var next = await f.Identity.AddAsync(); await using var app = await f.ApiAsync(); using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", next.Token);
        var operation = Guid.NewGuid();
        var candidates = fault switch
        {
            "empty" => Array.Empty<Guid>(), "three" => new[] { input.OperationId, Guid.NewGuid(), Guid.NewGuid() },
            "duplicate" => [input.OperationId, input.OperationId], "zero" => [Guid.Empty], "operation" => [operation],
            "unknown" => [Guid.NewGuid(), Guid.NewGuid()], _ => [input.OperationId]
        };
        var request = new PrepareNqrbVoipTransfer { InstallationId = input.InstallationId, OperationId = operation,
            PossessionSecret = fault == "proof" ? Secret() : input.PossessionSecret, Token = fault == "token" ? "FCM" : input.Token,
            Candidates = candidates, DeadlineUnixMs = f.Identity.Clock.Now.AddSeconds(fault == "expired" ? 0 : fault == "long" ? 31 : 30).ToUnixTimeMilliseconds() };
        var before = JsonSerializer.Serialize(await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync());
        var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", request);
        Assert.Equal(expected, response.StatusCode); Assert.Equal("", await response.Content.ReadAsStringAsync());
        Assert.Equal(before, JsonSerializer.Serialize(await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()));
        Assert.Equal(nameof(PrepareNqrbVoipTransfer), request.ToString());
    }

    [Fact]
    public async Task Prepare_API_response_only_echoes_supplied_anchor_and_opaque_capability_and_retries_do_not_extend_deadline()
    {
        await using var f = await Fixture.CreateAsync(); await using var db = f.Context();
        var service = f.Service(db); var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var next = await f.Identity.AddAsync(); await using var app = await f.ApiAsync(); using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", next.Token);
        var intent = Transfer(input); var prep = Preparation(f, intent, [Guid.NewGuid(), input.OperationId]);
        var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", prep);
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        var text = await response.Content.ReadAsStringAsync(); using var json = JsonDocument.Parse(text);
        Assert.Equal(new[] { "capability", "matchedCandidate" }, json.RootElement.EnumerateObject().Select(x => x.Name).Order().ToArray());
        foreach (var value in new[] { f.Owner.Authority.SubjectId, f.Owner.Authority.SessionId.ToString(), f.Owner.Authority.MembershipId.ToString(), input.Token, input.PossessionSecret })
            Assert.DoesNotContain(value, text);
        var positive = (await response.Content.ReadFromJsonAsync<NqrbVoipTransferPreparation>())!;
        Assert.Equal(input.OperationId, positive.MatchedCandidate); Assert.Equal(nameof(NqrbVoipTransferPreparation), positive.ToString());
        for (var i = 0; i < 2; i++)
        {
            f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(1);
            var repeated = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", prep);
            Assert.Equal(HttpStatusCode.OK, repeated.StatusCode);
            Assert.Equal(positive.Capability, (await repeated.Content.ReadFromJsonAsync<NqrbVoipTransferPreparation>())!.Capability);
        }
        Assert.Equal(HttpStatusCode.Conflict, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, intent, prep.Candidates))).StatusCode);
        var row = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(1, row.Generation); Assert.Equal(1, row.PreparationVersion); Assert.Equal(prep.DeadlineUnixMs, row.PreparationDeadlineUnixMs);
        // A generation/subject field is not accepted as an alternate proof.
        Assert.Equal(HttpStatusCode.BadRequest, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", new {
            installationId = input.InstallationId, expectedGeneration = 1, subjectId = "forged" })).StatusCode);
    }

    [Theory]
    [InlineData(false, false)]
    [InlineData(false, true)]
    [InlineData(true, false)]
    [InlineData(true, true)]
    public async Task Preparation_or_commit_revocation_and_deadline_crossing_save_rolls_back(bool commit, bool expired)
    {
        await using var f = await Fixture.CreateAsync(); await using var setup = f.Context();
        var service = f.Service(setup); var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var next = await f.Identity.AddAsync(); var intent = Transfer(input);
        if (commit) intent = await Prepared(f, service, next.Authority, intent);
        var before = JsonSerializer.Serialize(await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync());
        await using var changed = f.Context(new AfterSave(async () =>
        {
            if (expired) f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
            else await RevokeSession(f, next);
        }));
        var status = commit ? (await f.Service(changed).TransferAsync(next.Authority, intent, default)).Status
            : (await f.Service(changed).PrepareTransferAsync(next.Authority, Preparation(f, intent), default)).Status;
        Assert.Equal(expired ? NqrbVoipRegistrationStatus.Conflict : NqrbVoipRegistrationStatus.Ineligible, status);
        Assert.Equal(before, JsonSerializer.Serialize(await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()));
    }

    [Fact]
    public async Task Two_identical_commits_have_one_binding_write_then_true_idempotent_retry()
    {
        await using var f = await Fixture.CreateAsync(); await using var setup = f.Context();
        var service = f.Service(setup); var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var b = await f.Identity.AddAsync(); var request = await Prepared(f, service, b.Authority, Transfer(input));
        var read = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var delayed = f.Context(new BeforeTransaction(async () => { read.SetResult(); await resume.Task.WaitAsync(TimeSpan.FromSeconds(10)); }));
        var pending = f.Service(delayed).TransferAsync(b.Authority, request, default);
        await read.Task.WaitAsync(TimeSpan.FromSeconds(10));
        NqrbVoipRegistrationResult winner;
        try { winner = await service.TransferAsync(b.Authority, request, default); }
        finally { resume.SetResult(); }
        Assert.Equal(NqrbVoipRegistrationStatus.Success, winner.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await pending.WaitAsync(TimeSpan.FromSeconds(10))).Status);
        Assert.Equal(winner, await service.TransferAsync(b.Authority, request, default));
        Assert.Equal(2, (await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).Generation);
    }

    [Fact]
    public async Task Preparation_snapshot_cannot_positively_resolve_a_source_changed_during_await()
    {
        await using var f = await Fixture.CreateAsync(); await using var setup = f.Context();
        var service = f.Service(setup); var input = Input(); var first = await Put(service, f.Owner, input);
        var released = (await service.DeleteAsync(f.Owner.Authority, Delete(input, first), default)).Receipt!;
        var next = await f.Identity.AddAsync(); var rotation = Next(input, released, token: Token());
        await using var changed = f.Context(new BeforeTransaction(async () => { await Put(service, f.Owner, rotation); }));
        var result = await f.Service(changed).PrepareTransferAsync(next.Authority, Preparation(f, Transfer(input)), default);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, result.Status); Assert.Null(result.Preparation);
        var row = await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.False(row.BindingSealed); Assert.Equal(0, row.PreparationVersion); Assert.Equal(released.Generation + 1, row.Generation);
    }

    [Theory]
    [InlineData(false, "none")]
    [InlineData(true, "none")]
    [InlineData(false, "before")]
    [InlineData(true, "before")]
    [InlineData(false, "after")]
    [InlineData(true, "after")]
    public async Task Transfer_API_recovers_lost_committed_logout_without_old_session_or_generation(bool sameAccount, string rejection)
    {
        await using var f = await Fixture.CreateAsync();
        await using var app = await f.ApiAsync();
        using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", f.Owner.Token);
        var input = Input();
        var enrolled = await client.PutAsJsonAsync(RegistrationUrl, input);
        var first = (await enrolled.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!;
        await using var db = f.Context();
        var service = f.Service(db);
        var sent = (await service.TryClaimAsync(f.Offer(), new(first.RegistrationId, first.Generation), default))!;
        Assert.NotNull(await service.PrepareSendAsync(sent, default));
        var deleteVersion = first;
        if (rejection == "before")
        {
            Assert.True(await service.InvalidateAsync(sent, null, default));
            deleteVersion = (await service.ReconcileAsync(f.Owner.Authority, Recovery(input, first), default)).State!.Receipt;
        }
        var delete = Delete(input, deleteVersion);
        using var logout = new HttpRequestMessage(HttpMethod.Delete, RegistrationUrl) { Content = JsonContent.Create(delete) };
        Assert.Equal(HttpStatusCode.OK, (await client.SendAsync(logout)).StatusCode); // response deliberately not persisted
        if (rejection == "after") Assert.True(await service.InvalidateAsync(sent, null, default));
        await RevokeSession(f, f.Owner);
        var next = sameAccount ? await NewSession(f, f.Owner) : await f.Identity.AddAsync();
        client.DefaultRequestHeaders.Authorization = new("Bearer", next.Token);
        Assert.Equal(HttpStatusCode.Conflict, (await client.PostAsJsonAsync(RegistrationUrl + "/reconcile", Recovery(input, first))).StatusCode);
        var pending = Transfer(input);
        if (rejection != "none")
        {
            var rejected = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, pending));
            Assert.Equal(HttpStatusCode.Conflict, rejected.StatusCode);
            Assert.Equal("", await rejected.Content.ReadAsStringAsync());
            pending = Transfer(input, token: Token());
        }
        pending = await PreparedApi(f, client, pending);
        var transferred = await client.PostAsJsonAsync(RegistrationUrl + "/transfer", pending);
        Assert.Equal(HttpStatusCode.OK, transferred.StatusCode);
        var body = await transferred.Content.ReadAsStringAsync();
        var current = (await transferred.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!;
        Assert.Equal(first.RegistrationId, current.RegistrationId);
        Assert.True(current.Generation > deleteVersion.Generation);
        AssertReceiptOnly(body, f.Owner, input, pending);
        for (var i = 0; i < 2; i++) // repeated lost transfer responses do not rotate again
            Assert.Equal(current, await (await client.PostAsJsonAsync(RegistrationUrl + "/transfer", pending))
                .Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>());
        Assert.False(await service.InvalidateAsync(sent, null, default)); // old callback cannot affect successor
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, (await service.DeleteAsync(f.Owner.Authority, delete, default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, (await service.PutAsync(f.Owner.Authority, input, default)).Status);
        await AssertOnlySuccessor(f, service, input, current, next, pending.Token);
        var row = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(64, row.BindingOperationDigest.Length);
        Assert.DoesNotContain(pending.OperationId.ToString(), row.BindingOperationDigest);
        Assert.False(row.HolderReleased); Assert.False(row.TokenRejected);
        Assert.Equal(current.Generation, row.TokenGeneration);
    }

    [Theory]
    [InlineData(false, "revoked")]
    [InlineData(true, "revoked")]
    [InlineData(false, "expired")]
    [InlineData(true, "expired")]
    [InlineData(false, "absent")]
    [InlineData(true, "absent")]
    public async Task Transfer_API_recovers_lost_first_or_rotation_PUT_from_exact_recorded_operation(bool rotation, string dead)
    {
        await using var f = await Fixture.CreateAsync();
        await using var app = await f.ApiAsync();
        using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", f.Owner.Token);
        var input = Input();
        var response = await client.PutAsJsonAsync(RegistrationUrl, input);
        if (rotation)
        {
            var known = (await response.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!;
            input = Next(input, known, token: Token());
            response = await client.PutAsJsonAsync(RegistrationUrl, input);
        }
        Assert.Equal(HttpStatusCode.OK, response.StatusCode); // discard receipt, including initial registration UUID
        await using (var identity = f.Identity.Context())
        {
            var old = await identity.MobileApplicationSessions.SingleAsync();
            if (dead == "absent") identity.Remove(old);
            else if (dead == "expired") old.Rotate(old.AccessTokenHash, old.RefreshTokenHash, f.Identity.Clock.Now, f.Identity.Clock.Now);
            else old.Revoke(f.Identity.Clock.Now);
            await identity.SaveChangesAsync();
        }
        var next = await f.Identity.AddAsync();
        client.DefaultRequestHeaders.Authorization = new("Bearer", next.Token);
        var transfer = await PreparedApi(f, client, Transfer(input));
        var result = await client.PostAsJsonAsync(RegistrationUrl + "/transfer", transfer);
        Assert.Equal(HttpStatusCode.OK, result.StatusCode);
        var receipt = (await result.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!;
        await using var db = f.Context();
        await AssertOnlySuccessor(f, f.Service(db), input, receipt, next, input.Token);
        AssertReceiptOnly(await result.Content.ReadAsStringAsync(), f.Owner, input, transfer);
    }

    [Theory]
    [InlineData("install", HttpStatusCode.Conflict)]
    [InlineData("proof", HttpStatusCode.Conflict)]
    [InlineData("token-only", HttpStatusCode.BadRequest)]
    [InlineData("operation", HttpStatusCode.Conflict)]
    [InlineData("empty-operation", HttpStatusCode.BadRequest)]
    [InlineData("reuse-operation", HttpStatusCode.BadRequest)]
    [InlineData("eligible-prior", HttpStatusCode.Conflict)]
    [InlineData("guest", HttpStatusCode.Unauthorized)]
    [InlineData("other-app", HttpStatusCode.Forbidden)]
    [InlineData("anonymous", HttpStatusCode.Unauthorized)]
    public async Task Transfer_API_rejects_unproven_or_unauthorized_handoff_without_state(string fault, HttpStatusCode expected)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var input = Input();
        var first = await Put(f.Service(db), f.Owner, input);
        if (fault != "eligible-prior") await Revoke(f);
        var next = await f.Identity.AddAsync(fault == "other-app" ? "family-games" : "nqrb", fault == "guest");
        await using var app = await f.ApiAsync();
        using var client = app.GetTestClient();
        if (fault != "anonymous") client.DefaultRequestHeaders.Authorization = new("Bearer", next.Token);
        var pending = new TransferNqrbVoipRegistration {
            InstallationId = fault == "install" ? Guid.NewGuid() : input.InstallationId,
            PossessionSecret = fault == "proof" ? Secret() : fault == "token-only" ? "" : input.PossessionSecret,
            PredecessorOperationId = fault == "operation" ? Guid.NewGuid() : input.OperationId,
            OperationId = fault == "empty-operation" ? Guid.Empty : fault == "reuse-operation" ? input.OperationId : Guid.NewGuid(),
            Token = input.Token };
        var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, pending));
        Assert.Equal(expected, response.StatusCode);
        Assert.Equal("", await response.Content.ReadAsStringAsync());
        var row = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(first.Generation, row.Generation); Assert.Equal(f.Owner.Authority.SessionId, row.SessionId);
        Assert.Equal(nameof(TransferNqrbVoipRegistration), pending.ToString());
    }

    [Fact]
    public async Task Transfer_consumes_lineage_and_stale_B_C_D_callbacks_cannot_steal_or_reenable_successor()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var first = await Put(service, f.Owner, input);
        await Revoke(f);
        var b = await f.Identity.AddAsync(); var c = await f.Identity.AddAsync(); var d = await f.Identity.AddAsync();
        var tb = await Prepared(f, service, b.Authority, Transfer(input));
        var rb = await service.TransferAsync(b.Authority, tb, default); // reply lost
        Assert.Equal(NqrbVoipRegistrationStatus.Success, rb.Status);
        await RevokeSession(f, b);
        var tc = await Prepared(f, service, c.Authority, Transfer(input, predecessor: tb.OperationId));
        var rc = await service.TransferAsync(c.Authority, tc, default); // reply lost again
        Assert.Equal(NqrbVoipRegistrationStatus.Success, rc.Status);
        await RevokeSession(f, c);
        var td = await Prepared(f, service, d.Authority, Transfer(input, predecessor: tc.OperationId));
        var rd = await service.TransferAsync(d.Authority, td, default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, rd.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, (await service.TransferAsync(b.Authority, tb, default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, (await service.TransferAsync(c.Authority, tc, default)).Status);
        // Even a freshly eligible old user with the stable installation proof has no current lineage.
        var resumedB = await NewSession(f, b);
        foreach (var stale in new[] { input.OperationId, tb.OperationId, tc.OperationId })
            Assert.Equal(NqrbVoipRegistrationStatus.Conflict,
                (await service.TransferAsync(resumedB.Authority, Transfer(input, predecessor: stale), default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(resumedB.Authority, Next(input, first, true), default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.DeleteAsync(resumedB.Authority, Delete(input, first), default)).Status);
        Assert.Null((await service.ReconcileAsync(resumedB.Authority, Recovery(input, first), default)).State);
        await AssertOnlySuccessor(f, service, input, rd.Receipt!, d, input.Token);
        Assert.Equal(rd, await service.TransferAsync(d.Authority, td, default));
        // Same operation ID with a different body is not an idempotent retry.
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.TransferAsync(d.Authority,
            new() { InstallationId = td.InstallationId, PossessionSecret = td.PossessionSecret,
                PredecessorOperationId = td.PredecessorOperationId, OperationId = td.OperationId, Token = Token() }, default)).Status);
    }

    [Fact]
    public async Task Uncommitted_pending_rotation_recovers_only_its_recorded_source_anchor_and_logout_can_release_eligible_session()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var receipt = await Put(service, f.Owner, input);
        var unsent = Next(input, receipt, token: Token());
        Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.DeleteAsync(f.Owner.Authority, Delete(input, receipt), default)).Status);
        var next = await f.Identity.AddAsync(); // prior session still eligible, exact holder DELETE released it
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.TransferAsync(next.Authority, Transfer(unsent), default)).Status);
        var recovered = await service.TransferAsync(next.Authority, await Prepared(f, service, next.Authority, Transfer(input)), default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, recovered.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, unsent, default)).Status);
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        await AssertOnlySuccessor(f, service, input, recovered.Receipt!, next, input.Token);
    }

    [Fact]
    public async Task Two_concurrent_transfers_have_one_CAS_winner_and_loser_cannot_take_successor()
    {
        await using var f = await Fixture.CreateAsync();
        var input = Input();
        await using var setup = f.Context();
        await Put(f.Service(setup), f.Owner, input);
        await Revoke(f);
        var b = await f.Identity.AddAsync(); var c = await f.Identity.AddAsync();
        var read = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var resume = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        await using var dbB = f.Context(new BeforeTransaction(async () => {
            read.SetResult(); await resume.Task.WaitAsync(TimeSpan.FromSeconds(10)); }));
        await using var dbC = f.Context();
        var sb = f.Service(dbB); var sc = f.Service(dbC);
        var tb = Transfer(input); var tc = Transfer(input);
        var pendingB = PrepareAndTransfer(f, sb, b.Authority, tb);
        await read.Task.WaitAsync(TimeSpan.FromSeconds(10));
        NqrbVoipRegistrationResult winner;
        try { winner = await PrepareAndTransfer(f, sc, c.Authority, tc); }
        finally { resume.SetResult(); }
        var loser = await pendingB.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.Equal(NqrbVoipRegistrationStatus.Success, winner.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, loser.Status); Assert.Null(loser.Receipt);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await sb.TransferAsync(b.Authority, tb, default)).Status);
        await AssertOnlySuccessor(f, sc, input, winner.Receipt!, c, input.Token);
        Assert.Equal(2, (await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).Generation);
    }

    [Theory]
    [InlineData("410")]
    [InlineData("old-delete")]
    [InlineData("old-purge")]
    [InlineData("known-rebind")]
    public async Task Transfer_snapshot_loses_to_exact_provider_logout_purge_or_successor_write(string race)
    {
        await using var f = await Fixture.CreateAsync();
        var input = Input();
        await using var setup = f.Context();
        var service = f.Service(setup);
        var receipt = await Put(service, f.Owner, input);
        var sent = (await service.TryClaimAsync(f.Offer(), new(receipt.RegistrationId, receipt.Generation), default))!;
        await service.PrepareSendAsync(sent, default);
        var b = await f.Identity.AddAsync(); var c = await f.Identity.AddAsync();
        var released = (await service.DeleteAsync(f.Owner.Authority, Delete(input, receipt), default)).Receipt!;
        var pending = await Prepared(f, service, b.Authority, Transfer(input, token: race == "410" ? Token() : null));
        NqrbVoipRegistrationReceipt? successor = null;
        await using var db = f.Context(new BeforeTransaction(async () =>
        {
            if (race == "410") Assert.True(await service.InvalidateAsync(sent, null, default));
            if (race == "old-delete") Assert.Equal(NqrbVoipRegistrationStatus.Success,
                (await service.DeleteAsync(f.Owner.Authority, Delete(input, released), default)).Status);
            if (race == "known-rebind")
            {
                f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
                successor = (await PrepareAndTransfer(f, service, c.Authority, Transfer(input))).Receipt!;
            }
            await Revoke(f);
            if (race == "old-purge") await new NqrbVoipAccountDeletionHandler(setup, f.Identity.Applications, Options.Create(f.Options))
                .DeleteAsync(Deletion(f.Owner), default);
        }));
        var result = await f.Service(db).TransferAsync(b.Authority, pending, default);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, result.Status); Assert.Null(result.Receipt);
        if (race is "410" or "old-delete")
        {
            // Source generation changed: the exact old capability stays rejected. After the
            // bounded deadline, positively prepare the same anchor against the new incarnation.
            Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.TransferAsync(b.Authority, pending, default)).Status);
            f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
            var recovered = await PrepareAndTransfer(f, service, b.Authority, Transfer(input, token: pending.Token));
            Assert.Equal(NqrbVoipRegistrationStatus.Success, recovered.Status);
            await AssertOnlySuccessor(f, service, input, recovered.Receipt!, b, pending.Token);
        }
        else if (race == "known-rebind") await AssertOnlySuccessor(f, service, input, successor!, c, input.Token);
        else
        {
            Assert.Empty(await setup.Set<NqrbVoipRegistration>().ToListAsync());
            Assert.Empty(await setup.Set<NqrbVoipOfferClaim>().ToListAsync());
        }
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Deleting_new_owner_before_or_after_transfer_persistence_rolls_back_without_purging_old_binding(bool afterSave)
    {
        await using var f = await Fixture.CreateAsync();
        var input = Input();
        await using var setup = f.Context();
        var first = await Put(f.Service(setup), f.Owner, input);
        await Revoke(f);
        var next = await f.Identity.AddAsync();
        var prepared = await Prepared(f, f.Service(setup), next.Authority, Transfer(input));
        using var cancellation = new CancellationTokenSource();
        IInterceptor hook = afterSave
            ? new AfterSave(async () => { await RevokeSession(f, next); cancellation.Cancel(); })
            : new BeforeTransaction(async () => {
                await RevokeSession(f, next);
                await new NqrbVoipAccountDeletionHandler(setup, f.Identity.Applications, Options.Create(f.Options)).DeleteAsync(Deletion(next), default);
            });
        await using var db = f.Context(hook);
        var result = await f.Service(db).TransferAsync(next.Authority, prepared, cancellation.Token);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, result.Status);
        var remaining = await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(f.Owner.Authority.MembershipId, remaining.MembershipId);
        Assert.Equal(first.Generation, remaining.Generation);
        Assert.Empty(await f.Service(setup).ResolveAsync(f.Offer(), default));
    }

    [Fact]
    public async Task Account_purge_after_transfer_removes_only_current_account_and_cascades_claims()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var next = await f.Identity.AddAsync();
        var transferred = await PrepareAndTransfer(f, service, next.Authority, Transfer(input));
        Assert.Equal(NqrbVoipRegistrationStatus.Success, transferred.Status);
        var receipt = transferred.Receipt!;
        var claim = (await service.TryClaimAsync(f.Offer(next), new(receipt.RegistrationId, receipt.Generation), default))!;
        var purge = new NqrbVoipAccountDeletionHandler(db, f.Identity.Applications, Options.Create(f.Options));
        await purge.DeleteAsync(Deletion(f.Owner), default);
        Assert.Equal(next.Authority.SessionId, (await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).SessionId);
        await RevokeSession(f, next);
        await purge.DeleteAsync(Deletion(next), default);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().ToListAsync());
        Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
        Assert.Null(await service.PrepareSendAsync(claim, default));
    }

    [Fact]
    public async Task Transfer_storage_failure_is_generic_and_preserves_predecessor()
    {
        await using var f = await Fixture.CreateAsync();
        var input = Input();
        await using var setup = f.Context();
        var first = await Put(f.Service(setup), f.Owner, input); await Revoke(f);
        var next = await f.Identity.AddAsync();
        var prepared = await Prepared(f, f.Service(setup), next.Authority, Transfer(input));
        await using var failing = f.Context(new BeforeSave(() => throw new DbUpdateException("private database details")));
        var result = await f.Service(failing).TransferAsync(next.Authority, prepared, default);
        Assert.Equal(new(NqrbVoipRegistrationStatus.Unavailable), result);
        Assert.Equal(first.Generation, (await setup.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).Generation);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Lost_PUT_then_410_and_session_revocation_keeps_binding_proof_but_requires_new_token(bool rotation)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var receipt = await Put(service, f.Owner, input);
        if (rotation) { input = Next(input, receipt, token: Token()); receipt = await Put(service, f.Owner, input); }
        // Receipt is used only by the server-side fixture to construct an actual sent offer.
        // The transfer input has no receipt or server generation.
        var sent = (await service.TryClaimAsync(f.Offer(), new(receipt.RegistrationId, receipt.Generation), default))!;
        await service.PrepareSendAsync(sent, default);
        Assert.True(await service.InvalidateAsync(sent, null, default));
        await Revoke(f);
        var next = await f.Identity.AddAsync();
        await using var app = await f.ApiAsync();
        using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", next.Token);
        Assert.Equal(HttpStatusCode.Conflict, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer", Transfer(input))).StatusCode);
        Assert.Equal(HttpStatusCode.Conflict, (await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, Transfer(input)))).StatusCode);
        var changed = await PreparedApi(f, client, Transfer(input, token: Token()));
        var transferred = await client.PostAsJsonAsync(RegistrationUrl + "/transfer", changed);
        Assert.Equal(HttpStatusCode.OK, transferred.StatusCode);
        var current = (await transferred.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!;
        await AssertOnlySuccessor(f, service, input, current, next, changed.Token);
    }

    [Fact]
    public async Task Lost_transfer_followed_by_410_recovers_under_new_session_without_reactivating_rejected_token()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input(); await Put(service, f.Owner, input); await Revoke(f);
        var b = await f.Identity.AddAsync(); var c = await f.Identity.AddAsync();
        var pending = await Prepared(f, service, b.Authority, Transfer(input));
        var receipt = (await service.TransferAsync(b.Authority, pending, default)).Receipt!; // client loses reply
        var sent = (await service.TryClaimAsync(f.Offer(b), new(receipt.RegistrationId, receipt.Generation), default))!;
        await service.PrepareSendAsync(sent, default);
        Assert.True(await service.InvalidateAsync(sent, null, default));
        Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.TransferAsync(b.Authority, pending, default)).Status);
        var state = (await service.ReconcileAsync(b.Authority,
            new() { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret }, default)).State!;
        Assert.True(state.TokenReplacementRequired); Assert.False(state.Active); Assert.Null(state.LastClientOperationId);
        await RevokeSession(f, b);
        var next = Transfer(input, token: Token(), predecessor: pending.OperationId);
        var recovered = await PrepareAndTransfer(f, service, c.Authority, next);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, recovered.Status);
        await AssertOnlySuccessor(f, service, input, recovered.Receipt!, c, next.Token);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Uncertain_first_enrollment_create_only_fallback_cannot_replace_a_committed_binding(bool committed)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db); var input = Input();
        if (committed) await Put(service, f.Owner, input);
        await Revoke(f);
        var next = await f.Identity.AddAsync();
        var fresh = new PutNqrbVoipRegistration { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret,
            Token = input.Token, OperationId = Guid.NewGuid() };
        var result = await service.PutAsync(next.Authority, fresh, default);
        Assert.Equal(committed ? NqrbVoipRegistrationStatus.Conflict : NqrbVoipRegistrationStatus.Success, result.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, (await service.PutAsync(f.Owner.Authority, input, default)).Status);
        if (committed) result = await PrepareAndTransfer(f, service, next.Authority, Transfer(input));
        await AssertOnlySuccessor(f, service, input, result.Receipt!, next, input.Token);
    }

    [Fact]
    public async Task Transfer_API_disallows_client_account_and_generation_fields()
    {
        await using var f = await Fixture.CreateAsync();
        await using var app = await f.ApiAsync();
        using var client = app.GetTestClient();
        client.DefaultRequestHeaders.Authorization = new("Bearer", f.Owner.Token);
        var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer", new {
            installationId = Guid.NewGuid(), possessionSecret = Secret(), token = Token(), operationId = Guid.NewGuid(),
            predecessorOperationId = Guid.NewGuid(), expectedGeneration = 1, subjectId = "caller-selected" });
        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        Assert.Equal("", await response.Content.ReadAsStringAsync());
    }

    private static TransferNqrbVoipRegistration Transfer(PutNqrbVoipRegistration input, string? token = null, Guid? predecessor = null) => new()
        { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret, Token = token ?? input.Token,
            PredecessorOperationId = predecessor ?? input.OperationId, OperationId = Guid.NewGuid() };
    private static PrepareNqrbVoipTransfer Preparation(Fixture f, TransferNqrbVoipRegistration request, Guid[]? candidates = null) => new()
    {
        InstallationId = request.InstallationId, PossessionSecret = request.PossessionSecret, Token = request.Token,
        Candidates = candidates ?? [request.PredecessorOperationId], OperationId = request.OperationId,
        DeadlineUnixMs = f.Identity.Clock.Now.AddSeconds(30).ToUnixTimeMilliseconds()
    };
    private static TransferNqrbVoipRegistration WithPreparation(TransferNqrbVoipRegistration request, NqrbVoipTransferPreparation prepared) => new()
    {
        InstallationId = request.InstallationId, PossessionSecret = request.PossessionSecret, Token = request.Token,
        PredecessorOperationId = prepared.MatchedCandidate, OperationId = request.OperationId, PreparationCapability = prepared.Capability
    };
    private static async Task<TransferNqrbVoipRegistration> Prepared(Fixture f, NqrbVoipRegistrationService service,
        NqrbVoipSession session, TransferNqrbVoipRegistration request)
    {
        var result = await service.PrepareTransferAsync(session, Preparation(f, request), default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, result.Status);
        Assert.NotNull(result.Preparation);
        return WithPreparation(request, result.Preparation);
    }
    private static async Task<NqrbVoipRegistrationResult> PrepareAndTransfer(Fixture f, NqrbVoipRegistrationService service,
        NqrbVoipSession session, TransferNqrbVoipRegistration request)
    {
        var result = await service.PrepareTransferAsync(session, Preparation(f, request), default);
        return result.Preparation is null ? new(result.Status) : await service.TransferAsync(session, WithPreparation(request, result.Preparation), default);
    }
    private static async Task<TransferNqrbVoipRegistration> PreparedApi(Fixture f, HttpClient client, TransferNqrbVoipRegistration request)
    {
        var response = await client.PostAsJsonAsync(RegistrationUrl + "/transfer/prepare", Preparation(f, request));
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        return WithPreparation(request, (await response.Content.ReadFromJsonAsync<NqrbVoipTransferPreparation>())!);
    }
    private static async Task RevokeSession(Fixture f, NqrbVoipTestSession owner)
    {
        await using var db = f.Identity.Context();
        (await db.MobileApplicationSessions.SingleAsync(x => x.Id == owner.Authority.SessionId)).Revoke(f.Identity.Clock.Now);
        await db.SaveChangesAsync();
    }
    private static async Task<NqrbVoipTestSession> NewSession(Fixture f, NqrbVoipTestSession owner)
    {
        var token = Guid.NewGuid().ToString("N");
        var hash = SHA256.HashData(System.Text.Encoding.UTF8.GetBytes(token));
        var row = new BotGlobal.Identity.Domain.MobileApplicationSession(Guid.NewGuid(), owner.Authority.MembershipId,
            hash, RandomNumberGenerator.GetBytes(32), f.Identity.Clock.Now.AddMinutes(10), f.Identity.Clock.Now.AddDays(2), f.Identity.Clock.Now);
        await using var db = f.Identity.Context(); db.Add(row); await db.SaveChangesAsync();
        return owner with { Authority = owner.Authority with { SessionId = row.Id }, Token = token, Hash = hash };
    }
    private static void AssertReceiptOnly(string body, NqrbVoipTestSession old, PutNqrbVoipRegistration input, TransferNqrbVoipRegistration transfer)
    {
        using var json = JsonDocument.Parse(body);
        Assert.Equal(new[] { "expiresAtUtc", "generation", "registrationId" }, json.RootElement.EnumerateObject().Select(x => x.Name).Order().ToArray());
        foreach (var secret in new[] { old.Authority.SubjectId, old.Authority.SessionId.ToString(), old.Authority.MembershipId.ToString(),
            input.Token, input.PossessionSecret, transfer.Token, transfer.PredecessorOperationId.ToString() }) Assert.DoesNotContain(secret, body);
    }
    private static async Task AssertOnlySuccessor(Fixture f, NqrbVoipRegistrationService service, PutNqrbVoipRegistration input,
        NqrbVoipRegistrationReceipt receipt, NqrbVoipTestSession owner, string token)
    {
        var offer = f.Offer(owner);
        Assert.Equal(new(receipt.RegistrationId, receipt.Generation), Assert.Single(await service.ResolveAsync(offer, default)));
        if (owner.Authority.SubjectId != f.Owner.Authority.SubjectId) Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        var claim = (await service.TryClaimAsync(offer, new(receipt.RegistrationId, receipt.Generation), default))!;
        Assert.Equal(token, (await service.PrepareSendAsync(claim, default))!.Token);
        Assert.Null(await service.PrepareSendAsync(claim, default));
        Assert.Null(await service.TryClaimAsync(offer, new(receipt.RegistrationId, receipt.Generation), default));
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(owner.Authority, new() {
            InstallationId = Guid.NewGuid(), PossessionSecret = Secret(), OperationId = Guid.NewGuid(), Token = token }, default)).Status);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task Actual_CallingHub_45_second_offer_resolves_immediately_and_has_one_immutable_bounded_claim(bool immediately)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        await Put(service, f.Owner, Input());
        var caller = await f.Identity.AddAsync();
        var boundary = new HubBoundary(caller, f.Owner, f.Identity.Clock);
        var registry = new CallSessionRegistry();
        var context = new TestHubContext(caller.Principal());
        context.Items[PresenceConnectionCredential.HttpContextItemKey] = caller.Credential();
        var hub = new CallingHub(registry, null!, null!, boundary, boundary, boundary, boundary,
            new CallingPresenceAdapter(boundary, boundary, boundary, []), f.Identity.Clock, NullLogger<CallingHub>.Instance)
            { Context = context, Clients = boundary };
        await hub.OnConnectedAsync();
        registry.Connected("callee", new(f.Owner.Authority.MembershipId, f.Owner.UserId, f.Owner.Authority.SubjectId, "nqrb", "Callee", false));
        var started = await hub.StartOutgoingCall(new(f.Owner.Authority.MembershipId));
        var offer = Assert.Single(boundary.Notifications);
        Assert.Contains("CallOffered", boundary.Messages);
        Assert.Equal(started.CallId, offer.CallId);
        Assert.Equal(f.Identity.Clock.Now.AddSeconds(45), offer.ExpiresAtUtc);
        Assert.Equal(f.Owner.Authority.SubjectId, offer.RecipientSubjectId);
        var target = Assert.Single(await service.ResolveAsync(offer, default));
        var claim = (await service.TryClaimAsync(offer, target, default))!;
        Assert.Equal(f.Identity.Clock.Now.AddSeconds(30), claim.DeadlineUtc);
        if (immediately)
        {
            Assert.NotNull(await service.PrepareSendAsync(claim, default));
            Assert.Null(await service.PrepareSendAsync(claim, default));
        }
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(31);
        Assert.Null(await service.TryClaimAsync(offer, target, default));
        Assert.Null(await service.PrepareSendAsync(claim, default));
        Assert.Equal(claim.DeadlineUtc.ToUnixTimeMilliseconds(), (await db.Set<NqrbVoipOfferClaim>().SingleAsync()).DeadlineUnixMs);
        f.Identity.Clock.Now = offer.ExpiresAtUtc;
        Assert.Empty(await service.ResolveAsync(offer, default));
        Assert.Null(await service.TryClaimAsync(offer, target, default));
    }

    [Fact]
    public async Task Provider_advance_reconciles_same_holder_and_requires_new_token_even_after_DELETE()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var first = await Put(service, f.Owner, input);
        var oldDelete = Delete(input, first);
        var claim = (await service.TryClaimAsync(f.Offer(), new(first.RegistrationId, first.Generation), default))!;
        Assert.NotNull(await service.PrepareSendAsync(claim, default));
        Assert.True(await service.InvalidateAsync(claim, null, default));
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, Next(input, first, token: Token()), default)).Status);
        var state = (await service.ReconcileAsync(f.Owner.Authority, Recovery(input, first), default)).State!;
        var lostInitial = await service.ReconcileAsync(f.Owner.Authority,
            new() { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret }, default);
        Assert.Equal(state, lostInitial.State);
        Assert.Equal(first.Generation + 1, state.Receipt.Generation);
        Assert.False(state.Active); Assert.True(state.TokenReplacementRequired); Assert.Null(state.LastClientOperationId);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, Next(input, state.Receipt), default)).Status);
        var deleted = await service.DeleteAsync(f.Owner.Authority, Delete(input, state.Receipt), default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, deleted.Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, Next(input, deleted.Receipt!), default)).Status);
        var changed = Next(input, deleted.Receipt!, token: Token());
        var current = await Put(service, f.Owner, changed);
        Assert.Equal(current, await Put(service, f.Owner, changed)); // lost PUT response
        var recovered = (await service.ReconcileAsync(f.Owner.Authority, Recovery(input, first), default)).State!;
        Assert.Equal(current, recovered.Receipt); Assert.Equal(changed.OperationId, recovered.LastClientOperationId);
        Assert.True(recovered.Active); Assert.False(recovered.TokenReplacementRequired);
        Assert.False(await service.InvalidateAsync(claim, null, default)); // delayed 410 after new token
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.DeleteAsync(f.Owner.Authority, oldDelete, default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, input, default)).Status);
        var wire = JsonSerializer.Serialize(recovered);
        Assert.DoesNotContain(input.Token, wire); Assert.DoesNotContain(changed.Token, wire);
        Assert.DoesNotContain(input.PossessionSecret, wire); Assert.DoesNotContain(f.Owner.Authority.SubjectId, wire);
    }

    [Theory]
    [InlineData("proof")]
    [InlineData("account")]
    [InlineData("session")]
    [InlineData("rebound")]
    public async Task Reconcile_does_not_disclose_a_different_holder_or_owner(string change)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var first = await Put(service, f.Owner, input);
        var other = await f.Identity.AddAsync();
        var authority = f.Owner.Authority;
        if (change == "account") authority = other.Authority;
        if (change == "session") authority = authority with { SessionId = other.Authority.SessionId };
        if (change == "rebound")
        {
            Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.DeleteAsync(f.Owner.Authority, Delete(input, first), default)).Status);
            Assert.Equal(NqrbVoipRegistrationStatus.Success, (await PrepareAndTransfer(f, service, other.Authority, Transfer(input))).Status);
        }
        var result = await service.ReconcileAsync(authority, new() { InstallationId = input.InstallationId,
            RegistrationId = first.RegistrationId, PossessionSecret = change == "proof" ? Secret() : input.PossessionSecret }, default);
        Assert.Null(result.State);
        Assert.Equal(change == "session" ? NqrbVoipRegistrationStatus.Ineligible : NqrbVoipRegistrationStatus.Conflict, result.Status);
    }

    [Fact]
    public async Task Disabled_previously_provisioned_storage_still_purges_account_and_claims()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var first = await Put(service, f.Owner, Input());
        await service.TryClaimAsync(f.Offer(), new(first.RegistrationId, first.Generation), default);
        var o = f.Options; o.Enabled = false; o.FingerprintKeyBase64 = ""; o.DurableKeyRingReady = false;
        await new NqrbVoipAccountDeletionHandler(db, f.Identity.Applications, Options.Create(o)).DeleteAsync(Deletion(f.Owner), default);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().ToListAsync());
        Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
        await using var absent = new PairingDbContext(new DbContextOptionsBuilder<PairingDbContext>().UseSqlite("Data Source=:memory:").Options);
        await new NqrbVoipAccountDeletionHandler(absent, f.Identity.Applications, Options.Create(new NqrbVoipRegistrationOptions()))
            .DeleteAsync(Deletion(f.Owner), default); // genuinely never provisioned: no schema lookup
        await Assert.ThrowsAsync<SqliteException>(() => new NqrbVoipAccountDeletionHandler(absent, f.Identity.Applications, Options.Create(o))
            .DeleteAsync(Deletion(f.Owner), default)); // provisioned storage outage is not success
    }

    [Fact]
    public async Task Purge_between_initial_eligibility_and_first_insert_leaves_no_identifying_rows()
    {
        await using var f = await Fixture.CreateAsync();
        var race = new BeforeTransaction(async () =>
        {
            await Revoke(f);
            await using var purge = f.Context();
            await new NqrbVoipAccountDeletionHandler(purge, f.Identity.Applications, Options.Create(f.Options)).DeleteAsync(Deletion(f.Owner), default);
        });
        await using var db = f.Context(race);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible, (await f.Service(db).PutAsync(f.Owner.Authority, Input(), default)).Status);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().ToListAsync());
        Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Fact]
    public async Task Cancellation_after_persistence_cannot_abort_privacy_rollback()
    {
        await using var f = await Fixture.CreateAsync();
        using var cancellation = new CancellationTokenSource();
        var race = new AfterSave(async () => { await Revoke(f); cancellation.Cancel(); });
        await using var db = f.Context(race);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible,
            (await f.Service(db).PutAsync(f.Owner.Authority, Input(), cancellation.Token)).Status);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().ToListAsync());
        Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Fact]
    public async Task Losing_cancelled_enrollment_does_not_purge_an_authorized_rebound_successor()
    {
        await using var f = await Fixture.CreateAsync();
        var other = await f.Identity.AddAsync();
        var input = Input();
        NqrbVoipRegistrationReceipt first;
        await using (var setup = f.Context()) first = await Put(f.Service(setup), f.Owner, input);
        var race = new BeforeTransaction(async () =>
        {
            await using var successor = f.Context();
            await Revoke(f);
            Assert.Equal(NqrbVoipRegistrationStatus.Success,
                (await PrepareAndTransfer(f, f.Service(successor), other.Authority, Transfer(input))).Status);
            await new NqrbVoipAccountDeletionHandler(successor, f.Identity.Applications, Options.Create(f.Options)).DeleteAsync(Deletion(f.Owner), default);
        });
        await using var db = f.Context(race);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible,
            (await f.Service(db).PutAsync(f.Owner.Authority, Next(input, first), default)).Status);
        Assert.Equal(other.Authority.MembershipId, (await db.Set<NqrbVoipRegistration>().SingleAsync()).MembershipId);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Scan_passes_eight_newer_revoked_rows_and_breaks_timestamp_ties(bool ties)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var valid = await Put(service, f.Owner, Input());
        if (!ties) f.Identity.Clock.Now = f.Identity.Clock.Now.AddSeconds(1);
        // Same recipient, other sessions are definitely absent from Identity.
        for (var i = 0; i < 20; i++) db.Add(ScanRow(f, Guid.NewGuid(), ties ? 0 : 1));
        await db.SaveChangesAsync(); db.ChangeTracker.Clear();
        Assert.Equal(new NqrbVoipTarget(valid.RegistrationId, valid.Generation), Assert.Single(await service.ResolveAsync(f.Offer(), default)));
    }

    [Fact]
    public async Task Scan_caps_eight_eligible_and_reports_incomplete_work_as_recoverable()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        for (var i = 0; i < 10; i++) await Put(service, f.Owner, Input());
        var first = await service.ResolveAsync(f.Offer(), default);
        Assert.Equal(8, first.Count);
        Assert.Equal(first, await service.ResolveAsync(f.Offer(), default));
        await Revoke(f);
        for (var i = 0; i < 130; i++) db.Add(ScanRow(f, Guid.NewGuid(), 1));
        await db.SaveChangesAsync(); db.ChangeTracker.Clear();
        var error = await Assert.ThrowsAsync<NqrbVoipUnavailableException>(() => service.ResolveAsync(f.Offer(), default));
        Assert.Null(error.InnerException); Assert.DoesNotContain(f.Owner.Authority.SubjectId, error.Message);
    }

    [Fact]
    public async Task Nonconstraint_write_failures_are_unavailable_not_conflict_or_empty_claim()
    {
        await using var f = await Fixture.CreateAsync();
        await using var failing = f.Context(new BeforeSave(() => throw new DbUpdateException("private database details")));
        Assert.Equal(NqrbVoipRegistrationStatus.Unavailable,
            (await f.Service(failing).PutAsync(f.Owner.Authority, Input(), default)).Status);
        await using var setup = f.Context();
        var first = await Put(f.Service(setup), f.Owner, Input());
        await using var claimDb = f.Context(new BeforeSave(() => throw new DbUpdateException("private token details")));
        var error = await Assert.ThrowsAsync<NqrbVoipUnavailableException>(() => f.Service(claimDb)
            .TryClaimAsync(f.Offer(), new(first.RegistrationId, first.Generation), default));
        Assert.Null(error.InnerException); Assert.DoesNotContain("private", error.Message);
        Assert.Empty(await setup.Set<NqrbVoipOfferClaim>().ToListAsync());
    }

    [Theory]
    [InlineData("23505", "UX_NqrbVoip_Installation", NqrbVoipRegistrationStatus.Conflict)]
    [InlineData("23505", "UX_NqrbVoip_Token", NqrbVoipRegistrationStatus.Conflict)]
    [InlineData("23505", "unrelated_unique", NqrbVoipRegistrationStatus.Unavailable)]
    [InlineData("23503", "unrelated_fk", NqrbVoipRegistrationStatus.Unavailable)]
    [InlineData("08006", "", NqrbVoipRegistrationStatus.Unavailable)]
    public async Task Only_named_registration_constraints_are_classified_as_conflict(string code, string constraint,
        NqrbVoipRegistrationStatus expected)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context(new BeforeSave(() => throw PgFailure(code, "NqrbVoipRegistrations", constraint)));
        Assert.Equal(expected, (await f.Service(db).PutAsync(f.Owner.Authority, Input(), default)).Status);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().ToListAsync());
    }

    [Theory]
    [InlineData("23505", "UX_NqrbVoip_Offer", true)]
    [InlineData("23503", "FK_NqrbVoipOfferClaims_NqrbVoipRegistrations_RegistrationId", true)]
    [InlineData("23505", "other_index", false)]
    [InlineData("23503", "other_fk", false)]
    [InlineData("08006", "", false)]
    public async Task Only_exact_claim_unique_or_registration_FK_races_mean_no_claim(string code, string constraint, bool expectedRace)
    {
        await using var f = await Fixture.CreateAsync();
        await using var setup = f.Context();
        var first = await Put(f.Service(setup), f.Owner, Input());
        await using var db = f.Context(new BeforeSave(() => throw PgFailure(code, "NqrbVoipOfferClaims", constraint)));
        var service = f.Service(db);
        if (expectedRace) Assert.Null(await service.TryClaimAsync(f.Offer(), new(first.RegistrationId, first.Generation), default));
        else Assert.Null((await Assert.ThrowsAsync<NqrbVoipUnavailableException>(() => service.TryClaimAsync(f.Offer(), new(first.RegistrationId, first.Generation), default))).InnerException);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Eligibility_await_cannot_publish_a_changed_generation_or_rebound_owner(bool rebind)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var input = Input();
        var first = await Put(f.Service(db), f.Owner, input);
        var other = await f.Identity.AddAsync();
        var service = f.Service(db, decorate: reader => new EligibilityHook(reader, async () =>
        {
            await using var changed = f.Context();
            if (rebind)
            {
                await Revoke(f);
                Assert.Equal(NqrbVoipRegistrationStatus.Success,
                    (await PrepareAndTransfer(f, f.Service(changed), other.Authority, Transfer(input))).Status);
            }
            else await Put(f.Service(changed), f.Owner, Next(input, first));
        }));
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        var current = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(first.Generation + 1, current.Generation);
        Assert.Equal(rebind ? other.Authority.MembershipId : f.Owner.Authority.MembershipId, current.MembershipId);
    }

    private static DbUpdateException PgFailure(string code, string table, string constraint) =>
        new("sanitized by service", new PostgresException("private details", "ERROR", "ERROR", code,
            schemaName: "pairing", tableName: table, constraintName: constraint));

    private static async Task Revoke(Fixture f)
    {
        await using var identity = f.Identity.Context();
        (await identity.MobileApplicationSessions.SingleAsync(x => x.Id == f.Owner.Authority.SessionId)).Revoke(f.Identity.Clock.Now);
        await identity.SaveChangesAsync();
    }
    private static ReconcileNqrbVoipRegistration Recovery(PutNqrbVoipRegistration input, NqrbVoipRegistrationReceipt receipt) =>
        new() { InstallationId = input.InstallationId, RegistrationId = receipt.RegistrationId, PossessionSecret = input.PossessionSecret };
    private static NqrbVoipRegistration ScanRow(Fixture f, Guid session, int laterSeconds) => new()
    {
        Id = Guid.NewGuid(), InstallationId = Guid.NewGuid(), ApplicationId = f.Owner.Authority.ApplicationId,
        MembershipId = f.Owner.Authority.MembershipId, SessionId = session, SubjectId = f.Owner.Authority.SubjectId,
        Environment = "sandbox", Topic = "com.botglobal.nqrb.local.voip", TokenFingerprint = Token(),
        Generation = 1, Active = true, RegisteredAtUnixMs = f.Identity.Clock.Now.AddSeconds(laterSeconds).ToUnixTimeMilliseconds(),
        ExpiresAtUnixMs = f.Identity.Clock.Now.AddDays(1).ToUnixTimeMilliseconds()
    };
    [Theory]
    [InlineData("secret")]
    [InlineData("token")]
    [InlineData("installation")]
    [InlineData("operation")]
    [InlineData("version")]
    [InlineData("unbound-rebind")]
    public async Task Malformed_registration_is_rejected_before_persistence(string fault)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var request = new PutNqrbVoipRegistration { InstallationId = fault == "installation" ? Guid.Empty : Guid.NewGuid(),
            OperationId = fault == "operation" ? Guid.Empty : Guid.NewGuid(), PossessionSecret = fault == "secret" ? "copied-id" : Secret(),
            Token = fault == "token" ? "not-a-pushkit-token" : Token(), ExpectedGeneration = fault == "version" ? 1 : 0,
            Rebind = fault == "unbound-rebind" };
        Assert.Equal(NqrbVoipRegistrationStatus.Invalid, (await f.Service(db).PutAsync(f.Owner.Authority, request, default)).Status);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().ToListAsync());
    }

    [Fact]
    public async Task Reusing_operation_id_with_different_content_is_not_a_retry()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        await Put(service, f.Owner, input);
        var changed = new PutNqrbVoipRegistration { InstallationId = input.InstallationId, PossessionSecret = input.PossessionSecret,
            OperationId = input.OperationId, Token = Token() };
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, changed, default)).Status);
    }

    [Fact]
    public async Task Offer_and_claim_handles_cannot_substitute_recipient_deadline_or_profile()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var r = await Put(service, f.Owner, Input());
        var offer = f.Offer();
        var target = new NqrbVoipTarget(r.RegistrationId, r.Generation);
        Assert.Null(await service.TryClaimAsync(offer with { RecipientSubjectId = "different" }, target, default));
        Assert.Null(await service.TryClaimAsync(offer with { ExpiresAtUtc = offer.ExpiresAtUtc.AddMinutes(1) }, target, default));
        Assert.Null(await f.Service(db, f.Configuration("Production")).TryClaimAsync(offer, target, default));
        var claim = (await service.TryClaimAsync(offer, target, default))!;
        Assert.Null(await service.PrepareSendAsync(claim with { CallId = Guid.NewGuid() }, default));
        Assert.Null(await service.PrepareSendAsync(claim with { DeadlineUtc = claim.DeadlineUtc.AddSeconds(1) }, default));
        Assert.Null(await service.PrepareSendAsync(claim with { Generation = claim.Generation + 1 }, default));
        Assert.NotNull(await service.PrepareSendAsync(claim, default));
    }

    [Fact]
    public async Task Dispatch_survives_expired_access_and_prepare_send_has_one_concurrent_winner()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        await Put(service, f.Owner, Input());
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddHours(1);
        var offer = f.Offer();
        var target = Assert.Single(await service.ResolveAsync(offer, default));
        var claim = (await service.TryClaimAsync(offer, target, default))!;
        await using var other = f.Context();
        var sends = await Task.WhenAll(service.PrepareSendAsync(claim, default), f.Service(other).PrepareSendAsync(claim, default));
        Assert.Single(sends, x => x is not null);
    }

    [Fact]
    public async Task Registration_TTL_is_independent_of_refresh_validity_and_old_operation_cannot_renew_it()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        await Put(service, f.Owner, input);
        await using (var identity = f.Identity.Context())
        {
            var session = await identity.MobileApplicationSessions.SingleAsync();
            session.Rotate(session.AccessTokenHash, session.RefreshTokenHash, f.Identity.Clock.Now.AddDays(60), f.Identity.Clock.Now.AddDays(60));
            await identity.SaveChangesAsync();
        }
        f.Identity.Clock.Now = f.Identity.Clock.Now.AddDays(31);
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, input, default)).Status);
    }

    [Fact]
    public async Task Unreadable_protected_token_burns_claim_without_exposing_or_resending_material()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var r = await Put(service, f.Owner, Input());
        var claim = await service.TryClaimAsync(f.Offer(), new(r.RegistrationId, r.Generation), default);
        await db.Set<NqrbVoipRegistration>().ExecuteUpdateAsync(s => s.SetProperty(x => x.ProtectedToken, "invalid-ciphertext"));
        Assert.Null(await service.PrepareSendAsync(claim!, default));
        Assert.True((await db.Set<NqrbVoipOfferClaim>().SingleAsync()).SendStarted);
        Assert.Null(await service.PrepareSendAsync(claim!, default));
    }

    [Fact]
    public async Task Register_retry_and_same_token_rotation_preserve_id_encrypt_token_and_change_generation()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var first = await Put(service, f.Owner, input);
        var retry = await Put(service, f.Owner, input);
        Assert.Equal(first, retry);
        Assert.Single(await db.Set<NqrbVoipRegistration>().AsNoTracking().ToListAsync());
        var row = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.DoesNotContain(input.Token, row.ProtectedToken);
        Assert.DoesNotContain(input.PossessionSecret, Convert.ToBase64String(row.ProofDigest));
        Assert.NotEqual(input.Token, row.TokenFingerprint);
        var next = await Put(service, f.Owner, Next(input, first));
        Assert.Equal(first.RegistrationId, next.RegistrationId);
        Assert.Equal(first.Generation + 1, next.Generation);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, input, default)).Status);
        var offer = f.Offer();
        var target = Assert.Single(await service.ResolveAsync(offer, default));
        var claim = await service.TryClaimAsync(offer, target, default);
        var send = await service.PrepareSendAsync(claim!, default);
        Assert.Equal(input.Token.ToUpperInvariant(), send!.Token);
        Assert.Equal("sandbox", send.Environment);
        Assert.Equal("com.botglobal.nqrb.local.voip", send.Topic);
        Assert.Equal("{}", JsonSerializer.Serialize(send));
        Assert.DoesNotContain(input.Token, send.ToString());
        Assert.DoesNotContain(input.PossessionSecret, input.ToString());
        Assert.Null(await service.PrepareSendAsync(claim!, default));
    }

    [Theory]
    [InlineData("install")]
    [InlineData("token")]
    [InlineData("both")]
    [InlineData("version-without-proof")]
    public async Task Copied_install_or_token_cannot_seize_registration(string copied)
    {
        await using var f = await Fixture.CreateAsync();
        var other = await f.Identity.AddAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var receipt = await Put(service, f.Owner, input);
        var attack = new PutNqrbVoipRegistration { InstallationId = copied == "token" ? Guid.NewGuid() : input.InstallationId,
            Token = copied == "install" ? Token() : input.Token, PossessionSecret = Secret(), OperationId = Guid.NewGuid(),
            RegistrationId = copied == "version-without-proof" ? receipt.RegistrationId : null,
            ExpectedGeneration = copied == "version-without-proof" ? receipt.Generation : 0, Rebind = copied == "version-without-proof" };
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(other.Authority, attack, default)).Status);
        var row = await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(f.Owner.Authority.SessionId, row.SessionId);
        Assert.Equal(receipt.Generation, row.Generation);
    }

    [Fact]
    public async Task Account_switch_needs_explicit_rebind_proof_and_version_and_old_deletion_cannot_remove_successor()
    {
        await using var f = await Fixture.CreateAsync();
        var other = await f.Identity.AddAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var first = await Put(service, f.Owner, input);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict,
            (await service.PutAsync(other.Authority, Next(input, first), default)).Status);
        var reboundRequest = Next(input, first, rebind: true);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(other.Authority, reboundRequest, default)).Status);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PrepareTransferAsync(other.Authority,
            Preparation(f, Transfer(input)), default)).Status); // live predecessor cannot be displaced
        Assert.Equal(NqrbVoipRegistrationStatus.Success, (await service.DeleteAsync(f.Owner.Authority, Delete(input, first), default)).Status);
        var prepared = await Prepared(f, service, other.Authority, Transfer(input));
        var rebound = (await service.TransferAsync(other.Authority, prepared, default)).Receipt!;
        Assert.Equal(rebound, (await service.TransferAsync(other.Authority, prepared, default)).Receipt); // lost response
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        Assert.Single(await service.ResolveAsync(f.Offer(other), default));
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict,
            (await service.DeleteAsync(f.Owner.Authority, Delete(input, first), default)).Status);
        await new NqrbVoipAccountDeletionHandler(db, f.Identity.Applications, Options.Create(f.Options))
            .DeleteAsync(Deletion(f.Owner), default);
        Assert.Equal(other.Authority.MembershipId, (await db.Set<NqrbVoipRegistration>().SingleAsync()).MembershipId);
    }

    [Fact]
    public async Task Unregister_retry_is_idempotent_and_delayed_revoke_cannot_undo_reregistration()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var first = await Put(service, f.Owner, input);
        var delete = Delete(input, first);
        var removed = await service.DeleteAsync(f.Owner.Authority, delete, default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, removed.Status);
        Assert.Equal(removed, await service.DeleteAsync(f.Owner.Authority, delete, default));
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        await Put(service, f.Owner, Next(input, removed.Receipt!));
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.DeleteAsync(f.Owner.Authority, delete, default)).Status);
        Assert.Single(await service.ResolveAsync(f.Offer(), default));
    }

    [Fact]
    public async Task Multiple_installs_and_profiles_are_independent_but_reinstall_cannot_take_an_existing_token()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var firstInput = Input();
        await Put(service, f.Owner, firstInput);
        await Put(service, f.Owner, Input());
        Assert.Equal(2, (await service.ResolveAsync(f.Offer(), default)).Count);
        var reinstall = new PutNqrbVoipRegistration { InstallationId = Guid.NewGuid(), OperationId = Guid.NewGuid(),
            PossessionSecret = Secret(), Token = firstInput.Token };
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict, (await service.PutAsync(f.Owner.Authority, reinstall, default)).Status);
        var production = f.Service(db, f.Configuration("Production"));
        await Put(production, f.Owner, firstInput);
        Assert.Single(await production.ResolveAsync(f.Offer(), default));
        var rows = await db.Set<NqrbVoipRegistration>().AsNoTracking().Where(x => x.InstallationId == firstInput.InstallationId).ToArrayAsync();
        Assert.Equal(2, rows.Length);
        Assert.NotEqual(rows[0].TokenFingerprint, rows[1].TokenFingerprint);
    }

    [Theory]
    [InlineData("old-timestamp")]
    [InlineData("future-timestamp")]
    [InlineData("successor")]
    [InlineData("other-profile")]
    [InlineData("unsent")]
    public async Task Provider_rejection_is_exact_and_stale_safe(string state)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var receipt = await Put(service, f.Owner, input);
        var claim = await service.TryClaimAsync(f.Offer(), new(receipt.RegistrationId, receipt.Generation), default);
        if (state != "unsent") Assert.NotNull(await service.PrepareSendAsync(claim!, default));
        if (state == "successor") await Put(service, f.Owner, Next(input, receipt));
        if (state == "other-profile") service = f.Service(db, f.Configuration("Production"));
        var timestamp = state switch { "old-timestamp" => f.Identity.Clock.Now.AddSeconds(-1),
            "future-timestamp" => f.Identity.Clock.Now.AddMinutes(1), _ => f.Identity.Clock.Now };
        Assert.False(await service.InvalidateAsync(claim!, timestamp, default));
        Assert.True((await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).Active);
    }

    [Fact]
    public async Task Current_provider_rejection_invalidates_once_and_removes_protected_token()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var r = await Put(service, f.Owner, Input());
        var claim = await service.TryClaimAsync(f.Offer(), new(r.RegistrationId, r.Generation), default);
        await service.PrepareSendAsync(claim!, default);
        Assert.True(await service.InvalidateAsync(claim!, f.Identity.Clock.Now, default));
        Assert.False(await service.InvalidateAsync(claim!, null, default));
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        Assert.Empty((await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).ProtectedToken);
    }

    [Fact]
    public async Task Two_racing_registration_rotations_use_database_CAS()
    {
        await using var f = await Fixture.CreateAsync();
        var input = Input();
        NqrbVoipRegistrationReceipt first;
        await using (var db = f.Context()) first = await Put(f.Service(db), f.Owner, input);
        var successor = Next(input, first, token: Token());
        var race = new BeforeTransaction(async () =>
        {
            await using var competitor = f.Context();
            await Put(f.Service(competitor), f.Owner, successor);
        });
        await using var loser = f.Context(race);
        Assert.Equal(NqrbVoipRegistrationStatus.Conflict,
            (await f.Service(loser).PutAsync(f.Owner.Authority, Next(input, first, token: Token()), default)).Status);
        var row = await loser.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync();
        Assert.Equal(successor.OperationId, row.LastOperationId);
        Assert.Equal(first.Generation + 1, row.Generation);
    }

    [Fact]
    public async Task Simultaneous_offer_claims_have_one_database_winner_and_one_send_per_generation()
    {
        await using var f = await Fixture.CreateAsync();
        await using var setup = f.Context();
        var r = await Put(f.Service(setup), f.Owner, Input());
        var offer = f.Offer();
        var barrier = new SaveBarrier(2);
        await using var left = f.Context(barrier);
        await using var right = f.Context(barrier);
        var results = await Task.WhenAll(
            f.Service(left).TryClaimAsync(offer, new(r.RegistrationId, r.Generation), default),
            f.Service(right).TryClaimAsync(offer, new(r.RegistrationId, r.Generation), default));
        var winner = Assert.Single(results, x => x is not null);
        Assert.Single(await setup.Set<NqrbVoipOfferClaim>().ToListAsync());
        Assert.NotNull(await f.Service(setup).PrepareSendAsync(winner!, default));
        Assert.Null(await f.Service(setup).PrepareSendAsync(winner!, default));
        Assert.Null(await f.Service(setup).TryClaimAsync(offer, new(r.RegistrationId, r.Generation), default));
    }

    [Theory]
    [InlineData("logout", false)]
    [InlineData("logout", true)]
    [InlineData("membership", true)]
    [InlineData("rotation", true)]
    [InlineData("unregister", true)]
    [InlineData("deletion", true)]
    [InlineData("deadline", true)]
    [InlineData("ttl", false)]
    public async Task Changes_before_claim_or_send_fail_closed(string change, bool afterClaim)
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var input = Input();
        var r = await Put(service, f.Owner, input);
        var offer = f.Offer();
        var target = new NqrbVoipTarget(r.RegistrationId, r.Generation);
        var claim = afterClaim ? await service.TryClaimAsync(offer, target, default) : null;
        if (change is "logout" or "membership")
        {
            await using var identity = f.Identity.Context();
            var session = await identity.MobileApplicationSessions.Include(x => x.Membership).SingleAsync();
            if (change == "logout") session.Revoke(f.Identity.Clock.Now); else session.Membership.Deactivate();
            await identity.SaveChangesAsync();
        }
        if (change == "rotation") await Put(service, f.Owner, Next(input, r));
        if (change == "unregister") await service.DeleteAsync(f.Owner.Authority, Delete(input, r), default);
        if (change == "deletion") await new NqrbVoipAccountDeletionHandler(db, f.Identity.Applications, Options.Create(f.Options))
            .DeleteAsync(Deletion(f.Owner), default);
        if (change == "deadline") f.Identity.Clock.Now = offer.ExpiresAtUtc;
        if (change == "ttl") f.Identity.Clock.Now = f.Identity.Clock.Now.AddDays(31);
        if (afterClaim) Assert.Null(await service.PrepareSendAsync(claim!, default));
        else Assert.Null(await service.TryClaimAsync(change == "ttl" ? f.Offer() : offer, target, default));
    }

    [Fact]
    public async Task Revocation_crossing_registration_save_cannot_leave_an_eligible_binding()
    {
        await using var f = await Fixture.CreateAsync();
        var interceptor = new BeforeSave(async () =>
        {
            await using var identity = f.Identity.Context();
            (await identity.MobileApplicationSessions.SingleAsync()).Revoke(f.Identity.Clock.Now);
            await identity.SaveChangesAsync();
        });
        await using var db = f.Context(interceptor);
        Assert.Equal(NqrbVoipRegistrationStatus.Ineligible,
            (await f.Service(db).PutAsync(f.Owner.Authority, Input(), default)).Status);
        Assert.Empty(await db.Set<NqrbVoipRegistration>().AsNoTracking().ToListAsync());
    }

    [Fact]
    public async Task Expired_claims_prune_in_bounded_batches_without_authorizing_expired_replay()
    {
        await using var f = await Fixture.CreateAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var r = await Put(service, f.Owner, Input());
        var offer = f.Offer();
        var claim = await service.TryClaimAsync(offer, new(r.RegistrationId, r.Generation), default);
        Assert.Equal(0, await service.PruneClaimsAsync(default));
        f.Identity.Clock.Now = offer.ExpiresAtUtc.AddDays(1);
        Assert.Equal(1, await service.PruneClaimsAsync(default));
        Assert.Equal(0, await service.PruneClaimsAsync(default));
        Assert.Null(await service.PrepareSendAsync(claim!, default));
        Assert.Null(await service.TryClaimAsync(offer, new(r.RegistrationId, r.Generation), default));
        db.AddRange(Enumerable.Range(0, 300).Select(_ => new NqrbVoipOfferClaim { Id = Guid.NewGuid(),
            CallId = Guid.NewGuid(), RegistrationId = r.RegistrationId, Generation = r.Generation, PruneAfterUnixMs = 1 }));
        await db.SaveChangesAsync();
        Assert.Equal(256, await service.PruneClaimsAsync(default));
        Assert.Equal(44, await service.PruneClaimsAsync(default));
    }

    [Fact]
    public async Task Account_deletion_removes_only_exact_Nqrb_account_and_its_claims()
    {
        await using var f = await Fixture.CreateAsync();
        var other = await f.Identity.AddAsync();
        await using var db = f.Context();
        var service = f.Service(db);
        var r = await Put(service, f.Owner, Input());
        await Put(service, other, Input());
        await service.TryClaimAsync(f.Offer(), new(r.RegistrationId, r.Generation), default);
        var handler = new NqrbVoipAccountDeletionHandler(db, f.Identity.Applications, Options.Create(f.Options));
        await handler.DeleteAsync(new(Deletion(f.Owner).Identity with { ApplicationKey = "enpo" }, []), default);
        await handler.DeleteAsync(new(Deletion(f.Owner).Identity with { SubjectId = "wrong" }, []), default);
        Assert.Equal(2, await db.Set<NqrbVoipRegistration>().CountAsync());
        await handler.DeleteAsync(Deletion(f.Owner), default);
        Assert.Equal(other.Authority.SessionId, (await db.Set<NqrbVoipRegistration>().AsNoTracking().SingleAsync()).SessionId);
        Assert.Empty(await db.Set<NqrbVoipOfferClaim>().ToListAsync());
        await handler.DeleteAsync(Deletion(f.Owner), default);
    }

    [Theory]
    [InlineData("disabled")]
    [InlineData("wrong-profile")]
    [InlineData("no-key")]
    [InlineData("no-keyring")]
    public async Task Disabled_or_invalid_configuration_does_not_query_new_tables(string state)
    {
        await using var f = await Fixture.CreateAsync();
        await using var empty = new PairingDbContext(new DbContextOptionsBuilder<PairingDbContext>().UseSqlite("Data Source=:memory:").Options);
        var o = f.Configuration();
        if (state == "disabled") o.Enabled = false;
        if (state == "wrong-profile") o.DeploymentProfile = "attacker.example";
        if (state == "no-key") o.FingerprintKeyBase64 = "";
        if (state == "no-keyring") o.DurableKeyRingReady = false;
        var service = f.Service(empty, o);
        Assert.Equal(NqrbVoipRegistrationStatus.Unavailable, (await service.PutAsync(f.Owner.Authority, Input(), default)).Status);
        Assert.Empty(await service.ResolveAsync(f.Offer(), default));
        Assert.Equal(0, await service.PruneClaimsAsync(default));
    }

    [Theory]
    [InlineData("enpo", IncomingCallNotificationKind.Offered)]
    [InlineData("family-games", IncomingCallNotificationKind.Offered)]
    [InlineData("nqrb", IncomingCallNotificationKind.Cancelled)]
    [InlineData("nqrb", IncomingCallNotificationKind.AnsweredElsewhere)]
    [InlineData("nqrb", IncomingCallNotificationKind.Expired)]
    public async Task Non_Nqrb_or_non_offer_input_makes_no_new_table_queries(string app, IncomingCallNotificationKind kind)
    {
        await using var f = await Fixture.CreateAsync();
        await using var empty = new PairingDbContext(new DbContextOptionsBuilder<PairingDbContext>().UseSqlite("Data Source=:memory:").Options);
        var service = f.Service(empty);
        Assert.Empty(await service.ResolveAsync(f.Offer() with { ApplicationKey = app, Kind = kind }, default));
        Assert.Null(await service.TryClaimAsync(f.Offer() with { ApplicationKey = app, Kind = kind }, new(Guid.NewGuid(), 1), default));
        await new NqrbVoipAccountDeletionHandler(empty, f.Identity.Applications, Options.Create(f.Options))
            .DeleteAsync(new(Deletion(f.Owner).Identity with { ApplicationKey = "enpo" }, []), default);
    }

    [Fact]
    public async Task Http_endpoints_use_actual_mobile_auth_and_never_accept_client_owner_or_profile()
    {
        await using var f = await Fixture.CreateAsync();
        var wrong = await f.Identity.AddAsync("family-games");
        var guest = await f.Identity.AddAsync(guest: true);
        // Empty builder deliberately avoids real appsettings, environment secrets and file watchers.
        var builder = WebApplication.CreateEmptyBuilder(new WebApplicationOptions { EnvironmentName = "Testing" });
        builder.WebHost.UseTestServer();
        builder.Services.AddRouting();
        builder.Services.AddLogging();
        builder.Logging.ClearProviders();
        builder.Services.AddSingleton<TimeProvider>(f.Identity.Clock);
        builder.Services.AddScoped<IdentityDbContext>(_ => f.Identity.Context());
        builder.Services.AddScoped<IMobileApplicationSessionAuthenticator, MobileApplicationSessionAuthenticator>();
        builder.Services.AddScoped<INqrbVoipSessionEligibility>(p => new NqrbVoipSessionEligibility(
            p.GetRequiredService<IdentityDbContext>(), f.Identity.Applications, p, f.Identity.Clock));
        var writesFail = false;
        builder.Services.AddScoped<PairingDbContext>(_ => f.Context(new BeforeSave(() =>
            writesFail ? throw new DbUpdateException("secret database details") : Task.CompletedTask)));
        builder.Services.AddScoped<INqrbVoipRegistrations>(p => f.Service(p.GetRequiredService<PairingDbContext>()));
        builder.Services.AddAuthentication(ApplicationIdentityDefaults.Scheme)
            .AddScheme<AuthenticationSchemeOptions, MobileApplicationAuthenticationHandler>(ApplicationIdentityDefaults.Scheme, _ => { });
        builder.Services.AddAuthorizationBuilder().AddPolicy(ApplicationIdentityPolicies.For("nqrb"), p =>
            p.AddAuthenticationSchemes(ApplicationIdentityDefaults.Scheme).RequireAuthenticatedUser()
                .RequireClaim(ApplicationIdentityDefaults.ApplicationKeyClaim, "nqrb"));
        builder.Services.AddRateLimiter(o => o.AddFixedWindowLimiter(PairingModule.NqrbVoipRateLimitPolicy,
            l => { l.PermitLimit = 100; l.Window = TimeSpan.FromMinutes(1); }));
        await using var app = builder.Build();
        app.UseAuthentication(); app.UseAuthorization(); app.UseRateLimiter(); app.MapNqrbVoipEndpoints();
        await app.StartAsync();
        using var client = app.GetTestClient();
        const string url = "/api/mobile/nqrb/voip/registrations";
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.PutAsJsonAsync(url, Input())).StatusCode);
        client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", wrong.Token);
        Assert.Equal(HttpStatusCode.Forbidden, (await client.PutAsJsonAsync(url, Input())).StatusCode);
        client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", guest.Token);
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.PutAsJsonAsync(url, Input())).StatusCode);
        client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", f.Owner.Token);
        Assert.Equal(HttpStatusCode.BadRequest, (await client.PutAsJsonAsync(url, new { owner = "forged", environment = "production" })).StatusCode);
        var input = Input();
        var response = await client.PutAsJsonAsync(url, input);
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
        var body = await response.Content.ReadAsStringAsync();
        Assert.DoesNotContain(input.Token, body); Assert.DoesNotContain(input.PossessionSecret, body);
        var receipt = (await response.Content.ReadFromJsonAsync<NqrbVoipRegistrationReceipt>())!;
        var recovered = await client.PostAsJsonAsync(url + "/reconcile", Recovery(input, receipt));
        Assert.Equal(HttpStatusCode.OK, recovered.StatusCode);
        var recoveredBody = await recovered.Content.ReadAsStringAsync();
        Assert.DoesNotContain(input.Token, recoveredBody); Assert.DoesNotContain(input.PossessionSecret, recoveredBody);
        var badProof = await client.PostAsJsonAsync(url + "/reconcile", new ReconcileNqrbVoipRegistration {
            InstallationId = input.InstallationId, RegistrationId = receipt.RegistrationId, PossessionSecret = Secret() });
        Assert.Equal(HttpStatusCode.Conflict, badProof.StatusCode);
        using var delete = new HttpRequestMessage(HttpMethod.Delete, url) { Content = JsonContent.Create(Delete(input, receipt)) };
        Assert.Equal(HttpStatusCode.OK, (await client.SendAsync(delete)).StatusCode);
        await using var db = f.Context();
        Assert.False((await db.Set<NqrbVoipRegistration>().SingleAsync()).Active);
        writesFail = true;
        var unavailable = await client.PutAsJsonAsync(url, Input());
        Assert.Equal(HttpStatusCode.ServiceUnavailable, unavailable.StatusCode);
        Assert.DoesNotContain("secret", await unavailable.Content.ReadAsStringAsync());
    }

    [Fact]
    public void PostgreSql_model_matches_scoped_DDL_without_connecting_to_a_database()
    {
        using var db = new PairingDbContext(new DbContextOptionsBuilder<PairingDbContext>().UseNpgsql().Options);
        var root = new DirectoryInfo(AppContext.BaseDirectory);
        while (root is not null && !Directory.Exists(Path.Combine(root.FullName, "infra"))) root = root.Parent;
        Assert.NotNull(root);
        var ddl = File.ReadAllText(Path.Combine(root!.FullName, "infra/apps-prod-01/postgres-nqrb-voip/001-nqrb-voip.sql"));
        foreach (var type in new[] { typeof(NqrbVoipRegistration), typeof(NqrbVoipOfferClaim) })
        {
            var entity = db.Model.FindEntityType(type)!;
            Assert.Equal("pairing", entity.GetSchema());
            var table = StoreObjectIdentifier.Table(entity.GetTableName()!, "pairing");
            foreach (var property in entity.GetProperties())
                Assert.Contains($"\"{property.GetColumnName(table)}\" {property.GetColumnType()} NOT NULL", ddl);
            foreach (var index in entity.GetIndexes()) Assert.Contains($"\"{index.GetDatabaseName()}\"", ddl);
        }
        Assert.True(db.Model.FindEntityType(typeof(NqrbVoipRegistration))!.FindProperty("Generation")!.IsConcurrencyToken);
        Assert.True(db.Model.FindEntityType(typeof(NqrbVoipRegistration))!.FindProperty("PreparationVersion")!.IsConcurrencyToken);
        Assert.Empty(db.Model.FindEntityType(typeof(NqrbVoipRegistration))!.GetForeignKeys());
        Assert.Contains("BEGIN;", ddl); Assert.Contains("COMMIT;", ddl);
        Assert.Contains("current_database()", ddl); Assert.Contains("FULL JOIN actual", ddl);
        // Static PostgreSQL 18 catalog guards, not a database rehearsal or claimed apply.
        Assert.Contains("c.contype <> 'n'", ddl);
        Assert.Contains("c.contype='n' AND cardinality(c.conkey)=1", ddl);
        Assert.Contains("EXCEPT ALL SELECT * FROM actual", ddl);
        Assert.Contains("NOT c.convalidated OR c.condeferrable OR c.condeferred", ddl);
        Assert.Contains("current_setting('server_version_num')::integer >= 180000", ddl);
        Assert.Contains("(to_jsonb(c)->>'conenforced') IS DISTINCT FROM 'true'", ddl);
        Assert.True(ddl.IndexOf("RAISE EXCEPTION 'Partial NQRB VoIP indexes", StringComparison.Ordinal) <
            ddl.IndexOf("CREATE UNIQUE INDEX IF NOT EXISTS", StringComparison.Ordinal));
        Assert.Contains("AND i.tablename=required.table_name AND i.indexname=required.index_name", ddl);
        Assert.Contains("OR NOT a.attnotnull", ddl);
    }

    private static string Secret() => Convert.ToBase64String(RandomNumberGenerator.GetBytes(32));
    private static string Token() => Convert.ToHexString(RandomNumberGenerator.GetBytes(32));
    private static PutNqrbVoipRegistration Input() => new() { InstallationId = Guid.NewGuid(), OperationId = Guid.NewGuid(),
        PossessionSecret = Secret(), Token = Token() };
    private static PutNqrbVoipRegistration Next(PutNqrbVoipRegistration original, NqrbVoipRegistrationReceipt r,
        bool rebind = false, string? token = null) => new() { InstallationId = original.InstallationId,
        PossessionSecret = original.PossessionSecret, Token = token ?? original.Token, OperationId = Guid.NewGuid(),
        RegistrationId = r.RegistrationId, ExpectedGeneration = r.Generation, Rebind = rebind };
    private static DeleteNqrbVoipRegistration Delete(PutNqrbVoipRegistration original, NqrbVoipRegistrationReceipt r) => new()
        { InstallationId = original.InstallationId, PossessionSecret = original.PossessionSecret, OperationId = Guid.NewGuid(),
            RegistrationId = r.RegistrationId, ExpectedGeneration = r.Generation };
    private static ApplicationAccountDeletionScope Deletion(NqrbVoipTestSession owner) => new(
        new(owner.Authority.MembershipId, owner.UserId, owner.Authority.SubjectId, "nqrb"), []);
    private static async Task<NqrbVoipRegistrationReceipt> Put(NqrbVoipRegistrationService service,
        NqrbVoipTestSession owner, PutNqrbVoipRegistration input)
    {
        var result = await service.PutAsync(owner.Authority, input, default);
        Assert.Equal(NqrbVoipRegistrationStatus.Success, result.Status);
        return result.Receipt!;
    }

    private sealed class Fixture : IAsyncDisposable
    {
        private readonly string connectionString = $"Data Source=voip-{Guid.NewGuid():N};Mode=Memory;Cache=Shared";
        private SqliteConnection keeper = null!;
        private readonly List<IdentityDbContext> readers = [];
        private readonly IDataProtectionProvider protection = new EphemeralDataProtectionProvider();
        private readonly string key = Secret();
        public NqrbVoipIdentityFixture Identity { get; private set; } = null!;
        public NqrbVoipTestSession Owner { get; private set; } = null!;
        public NqrbVoipRegistrationOptions Options => Configuration();
        public NqrbVoipRegistrationOptions Configuration(string profile = "Development") => new()
            { Enabled = true, StorageProvisioned = true, DurableKeyRingReady = true, DeploymentProfile = profile, FingerprintKeyBase64 = key };
        public static async Task<Fixture> CreateAsync()
        {
            var f = new Fixture { Identity = await NqrbVoipIdentityFixture.CreateAsync() };
            f.Owner = await f.Identity.AddAsync();
            f.keeper = new(f.connectionString);
            await f.keeper.OpenAsync();
            f.keeper.CreateCollation("Latin1_General_100_BIN2", string.CompareOrdinal);
            await using var db = new PairingDbContext(new DbContextOptionsBuilder<PairingDbContext>().UseSqlite(f.keeper).Options);
            await db.Database.EnsureCreatedAsync();
            return f;
        }
        public PairingDbContext Context(params IInterceptor[] interceptors) => new(new DbContextOptionsBuilder<PairingDbContext>()
            .UseSqlite(connectionString).AddInterceptors(interceptors).Options);
        public async Task<WebApplication> ApiAsync()
        {
            var builder = WebApplication.CreateEmptyBuilder(new WebApplicationOptions { EnvironmentName = "Testing" });
            builder.WebHost.UseTestServer();
            builder.Services.AddRouting(); builder.Services.AddLogging(); builder.Logging.ClearProviders();
            builder.Services.AddSingleton<TimeProvider>(Identity.Clock);
            builder.Services.AddScoped<IdentityDbContext>(_ => Identity.Context());
            builder.Services.AddScoped<IMobileApplicationSessionAuthenticator, MobileApplicationSessionAuthenticator>();
            builder.Services.AddScoped<INqrbVoipSessionEligibility>(p => new NqrbVoipSessionEligibility(
                p.GetRequiredService<IdentityDbContext>(), Identity.Applications, p, Identity.Clock));
            builder.Services.AddScoped<PairingDbContext>(_ => Context());
            builder.Services.AddScoped<INqrbVoipRegistrations>(p => Service(p.GetRequiredService<PairingDbContext>()));
            builder.Services.AddAuthentication(ApplicationIdentityDefaults.Scheme)
                .AddScheme<AuthenticationSchemeOptions, MobileApplicationAuthenticationHandler>(ApplicationIdentityDefaults.Scheme, _ => { });
            builder.Services.AddAuthorizationBuilder().AddPolicy(ApplicationIdentityPolicies.For("nqrb"), p =>
                p.AddAuthenticationSchemes(ApplicationIdentityDefaults.Scheme).RequireAuthenticatedUser()
                    .RequireClaim(ApplicationIdentityDefaults.ApplicationKeyClaim, "nqrb"));
            builder.Services.AddRateLimiter(o => o.AddFixedWindowLimiter(PairingModule.NqrbVoipRateLimitPolicy,
                l => { l.PermitLimit = 100; l.Window = TimeSpan.FromMinutes(1); }));
            var app = builder.Build();
            app.UseAuthentication(); app.UseAuthorization(); app.UseRateLimiter(); app.MapNqrbVoipEndpoints();
            await app.StartAsync();
            return app;
        }
        public NqrbVoipRegistrationService Service(PairingDbContext db, NqrbVoipRegistrationOptions? options = null,
            Func<INqrbVoipSessionEligibility, INqrbVoipSessionEligibility>? decorate = null)
        {
            var identity = Identity.Context(); readers.Add(identity);
            var reader = Identity.Reader(identity);
            return new(db, decorate is null ? reader : decorate(reader), Identity.Applications, protection,
                Microsoft.Extensions.Options.Options.Create(options ?? Options), Identity.Clock);
        }
        public IncomingCallNotification Offer(NqrbVoipTestSession? owner = null) => new("nqrb", (owner ?? Owner).Authority.SubjectId,
            Guid.NewGuid(), IncomingCallNotificationKind.Offered, "Not included in VoIP storage", Identity.Clock.Now.AddSeconds(20));
        public async ValueTask DisposeAsync()
        {
            foreach (var reader in readers) await reader.DisposeAsync();
            await keeper.DisposeAsync(); await Identity.DisposeAsync();
        }
    }
    private sealed class BeforeSave(Func<Task> callback) : SaveChangesInterceptor
    {
        private bool called;
        public override async ValueTask<InterceptionResult<int>> SavingChangesAsync(DbContextEventData eventData,
            InterceptionResult<int> result, CancellationToken cancellationToken = default)
        { if (!called) { called = true; await callback(); } return result; }
    }
    private sealed class EligibilityHook(INqrbVoipSessionEligibility inner, Func<Task> callback) : INqrbVoipSessionEligibility
    {
        private bool called;
        public Task<NqrbVoipSession?> AuthenticateAsync(ClaimsPrincipal principal, PresenceConnectionCredential? credential, CancellationToken ct) =>
            inner.AuthenticateAsync(principal, credential, ct);
        public async Task<bool> IsEligibleAsync(NqrbVoipSession session, CancellationToken ct)
        {
            var valid = await inner.IsEligibleAsync(session, ct);
            if (!called) { called = true; await callback(); }
            return valid;
        }
    }
    private sealed class AfterSave(Func<Task> callback) : SaveChangesInterceptor
    {
        public override async ValueTask<int> SavedChangesAsync(SaveChangesCompletedEventData eventData,
            int result, CancellationToken cancellationToken = default)
        { await callback(); return result; }
    }
    private sealed class BeforeTransaction(Func<Task> callback) : DbTransactionInterceptor
    {
        private bool called;
        public override async ValueTask<InterceptionResult<System.Data.Common.DbTransaction>> TransactionStartingAsync(
            System.Data.Common.DbConnection connection, TransactionStartingEventData eventData,
            InterceptionResult<System.Data.Common.DbTransaction> result, CancellationToken cancellationToken = default)
        { if (!called) { called = true; await callback(); } return result; }
    }
    private sealed class SaveBarrier(int count) : SaveChangesInterceptor
    {
        private int arrivals;
        private readonly TaskCompletionSource ready = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public override async ValueTask<InterceptionResult<int>> SavingChangesAsync(DbContextEventData eventData,
            InterceptionResult<int> result, CancellationToken cancellationToken = default)
        {
            if (Interlocked.Increment(ref arrivals) == count) ready.TrySetResult();
            await ready.Task.WaitAsync(TimeSpan.FromSeconds(10), cancellationToken);
            return result;
        }
    }

    private sealed class TestHubContext(ClaimsPrincipal principal) : HubCallerContext
    {
        public override string ConnectionId => "caller";
        public override string? UserIdentifier => null;
        public override ClaimsPrincipal User => principal;
        public override IDictionary<object, object?> Items { get; } = new Dictionary<object, object?>();
        public override IFeatureCollection Features { get; } = new FeatureCollection();
        public override CancellationToken ConnectionAborted => CancellationToken.None;
        public override void Abort() { }
    }

    // Fake authorized session/presence/client boundaries; the real CallingHub creates the envelope.
    private sealed class HubBoundary(NqrbVoipTestSession caller, NqrbVoipTestSession callee, TimeProvider clock)
        : ICallingParticipantDirectory, INqrbCallEligibilityService, IIncomingCallNotificationDispatcher,
          ICallActivityService, IPresenceDecisionReader, IPresenceSessionDirectory, IPresenceAccessPolicy,
          IHubCallerClients, IClientProxy
    {
        public List<IncomingCallNotification> Notifications { get; } = [];
        public List<string> Messages { get; } = [];
        public string ApplicationKey => "nqrb";
        public Task<CallingParticipantDescriptor?> FindAsync(string app, Guid member, CancellationToken ct) =>
            Task.FromResult<CallingParticipantDescriptor?>(app == "nqrb" && member == callee.Authority.MembershipId
                ? new(member, app, callee.Authority.SubjectId, "Callee", true) : null);
        public Task<IReadOnlyList<CallingParticipantDescriptor>> ListCallableAsync(string app, Guid member, CancellationToken ct) => throw new NotSupportedException();
        public Task<NqrbCallEligibilityResult> EvaluateAsync(Guid from, Guid to, CancellationToken ct) =>
            Task.FromResult(new NqrbCallEligibilityResult(from == caller.Authority.MembershipId && to == callee.Authority.MembershipId, true, false));
        public Task<IReadOnlyDictionary<Guid, NqrbCallEligibilityResult>> EvaluateManyAsync(Guid from, IReadOnlyCollection<Guid> ids, CancellationToken ct) => throw new NotSupportedException();
        public Task DispatchAsync(IncomingCallNotification notification, CancellationToken ct)
        { Notifications.Add(notification); return Task.CompletedTask; }
        public bool IsEnabled(string app) => app == "nqrb";
        public Task<PresenceDecision> ObserveAsync(PresenceCounterpartRequest request, CancellationToken ct) =>
            Task.FromResult(new PresenceDecision(PresenceEvidenceState.Connected, clock.GetUtcNow(), true, 1));
        public Task<bool> CanObserveAsync(Guid from, Guid to, CancellationToken ct) => Task.FromResult(true);
        public Task<PresenceValidatedSession?> ValidateConnectionAsync(PresenceConnectionCredential credential, CancellationToken ct) =>
            Task.FromResult<PresenceValidatedSession?>(credential.SessionId == caller.Authority.SessionId
                ? new(new(credential.SessionId, caller.Authority.MembershipId, caller.Authority.ApplicationId,
                    "nqrb", clock.GetUtcNow().AddHours(1), credential.CredentialRevision), caller.Authority.SubjectId, "Caller", false) : null);
        public Task<IReadOnlyList<PresenceSessionAuthority>> ListActiveSessionsAsync(string app, Guid member, int maximumCount, CancellationToken ct) => throw new NotSupportedException();
        public Task<bool> RevalidateAsync(PresenceSessionAuthority authority, CancellationToken ct) => Task.FromResult(true);
        public Task StartAsync(CallSessionRegistry.Session session, CancellationToken ct) => Task.CompletedTask;
        public Task AnswerAsync(CallSessionRegistry.Session session, DateTimeOffset at, CancellationToken ct) => Task.CompletedTask;
        public Task FinishAsync(CallSessionRegistry.Session session, DateTimeOffset at, CancellationToken ct) => Task.CompletedTask;
        public Task JoinedAsync(CallSessionRegistry.Session session, Guid member, DateTimeOffset at, CancellationToken ct) => Task.CompletedTask;
        public Task<CallHistoryPage> ListAsync(string app, Guid member, int page, int pageSize, CallHistoryFilter filter, CancellationToken ct) => throw new NotSupportedException();
        public Task<CallHistoryDetail?> DetailAsync(string app, Guid member, Guid call, CancellationToken ct) => throw new NotSupportedException();
        public Task<FinalizeUsageResult> FinalizeUsageAsync(string app, Guid member, Guid call, UsageSummary usage, CancellationToken ct) => throw new NotSupportedException();
        public Task<UsagePeriodView> CurrentPeriodAsync(string app, Guid member, CancellationToken ct) => throw new NotSupportedException();
        public Task<UsagePeriodView> ResetAsync(string app, Guid member, CancellationToken ct) => throw new NotSupportedException();
        public Task<UsagePeriodView> ScheduleResetAsync(string app, Guid member, DateTime localDateTime, string timeZoneId, CancellationToken ct) => throw new NotSupportedException();
        public IClientProxy Caller => this;
        public IClientProxy Others => this;
        public IClientProxy All => this;
        public IClientProxy Client(string id) => this;
        public IClientProxy AllExcept(IReadOnlyList<string> ids) => this;
        public IClientProxy Clients(IReadOnlyList<string> ids) => this;
        public IClientProxy Group(string id) => this;
        public IClientProxy GroupExcept(string id, IReadOnlyList<string> ids) => this;
        public IClientProxy Groups(IReadOnlyList<string> ids) => this;
        public IClientProxy OthersInGroup(string id) => this;
        public IClientProxy User(string id) => this;
        public IClientProxy Users(IReadOnlyList<string> ids) => this;
        public Task SendCoreAsync(string method, object?[] args, CancellationToken ct = default)
        { Messages.Add(method); return Task.CompletedTask; }
    }
}
