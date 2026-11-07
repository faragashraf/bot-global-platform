using System.Data.Common;
using System.Text.Json;
using Microsoft.AspNetCore.Identity;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;
using System.Text.RegularExpressions;
using BotGlobal.Communication.Application.Chat;
using BotGlobal.Communication.Domain.Chat;
using BotGlobal.Communication.Infrastructure.Persistence;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Communication;
using BotGlobal.Identity.Application;
using BotGlobal.Identity.Domain;
using BotGlobal.Identity.Infrastructure.Persistence;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Metadata;
using Microsoft.EntityFrameworkCore.Migrations;
using Microsoft.EntityFrameworkCore.Migrations.Operations;
using Microsoft.Extensions.Logging.Abstractions;
using Npgsql;

namespace BotGlobal.UnitTests.Communication;

public sealed class ChatAccountDeletionPostgresTests
{
    [Fact]
    public void Generation_override_changes_no_physical_DDL_and_preserves_SQL_Server_model()
    {
        foreach (var postgres in new[] { true, false })
        {
            var currentOptions = postgres
                ? new DbContextOptionsBuilder<IdentityDbContext>().UseNpgsql("Host=127.0.0.1;Database=unused").Options
                : new DbContextOptionsBuilder<IdentityDbContext>().UseSqlServer("Server=unused;Database=unused").Options;
            var baselineOptions = new DbContextOptionsBuilder<IdentityDbContext>(currentOptions)
                .ReplaceService<IModelCustomizer, BaselineIdentityModelCustomizer>().Options;
            using var current = new IdentityDbContext(currentOptions);
            using var baseline = new IdentityDbContext(baselineOptions);
            Assert.Equal(baseline.Database.GenerateCreateScript(), current.Database.GenerateCreateScript());
            var property = current.Model.FindEntityType(typeof(ApplicationAccountDeletionRequest))!.FindProperty("RowVersion")!;
            Assert.True(property.IsConcurrencyToken); Assert.False(property.IsNullable);
            Assert.Equal(postgres ? ValueGenerated.Never : ValueGenerated.OnAddOrUpdate, property.ValueGenerated);
            Assert.Equal(postgres ? "bytea" : "rowversion", property.GetColumnType());
        }
    }

    [ChatDeletionPostgresTheory]
    [InlineData(BotGlobalApplications.Nqrb)]
    [InlineData(BotGlobalApplications.FamilyGames)]
    public async Task Native_request_insert_update_and_stale_delete_use_existing_bytea_CAS(string app)
    {
        var cs = await AccountPostgresStore.Connection();
        var clock = new AccountClock();
        await using var first = AccountPostgresStore.Identity(cs);
        var seed = await SeedIdentity(first, clock, app);
        var original = seed.Request.RowVersion.ToArray(); Assert.Equal(32, original.Length);
        await using var second = AccountPostgresStore.Identity(cs);
        var winner = await second.AccountDeletionRequests.SingleAsync(x => x.Id == seed.Request.Id);
        winner.MarkAttempt(clock.Now); await second.SaveChangesAsync();
        Assert.NotEqual(original, winner.RowVersion);
        seed.Request.MarkAttempt(clock.Now);
        await Assert.ThrowsAsync<DbUpdateConcurrencyException>(() => first.SaveChangesAsync());
        Assert.Equal(original, first.Entry(seed.Request).Property(x => x.RowVersion).OriginalValue);
        first.Remove(seed.Request);
        await Assert.ThrowsAsync<DbUpdateConcurrencyException>(() => first.SaveChangesAsync());
        Assert.True(await second.AccountDeletionRequests.AnyAsync(x => x.Id == seed.Request.Id));
    }

    [ChatDeletionPostgresTheory]
    [InlineData(BotGlobalApplications.Nqrb)]
    [InlineData(BotGlobalApplications.FamilyGames)]
    public async Task Two_actual_connections_contending_for_expired_lease_have_exactly_one_winner(string app)
    {
        var cs = await AccountPostgresStore.Connection(); var clock = new AccountClock();
        await using var seedDb = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(seedDb, clock, app, expired: true);
        await using var a = AccountPostgresStore.Identity(cs); await using var b = AccountPostgresStore.Identity(cs);
        var ra = await a.AccountDeletionRequests.SingleAsync(x => x.Id == seed.Request.Id);
        var rb = await b.AccountDeletionRequests.SingleAsync(x => x.Id == seed.Request.Id);
        Assert.True(ra.TryAcquireLease(Guid.NewGuid(), clock.Now, TimeSpan.FromMinutes(15)));
        Assert.True(rb.TryAcquireLease(Guid.NewGuid(), clock.Now, TimeSpan.FromMinutes(15)));
        async Task<bool> Claim(IdentityDbContext db) { try { await db.SaveChangesAsync(); return true; } catch (DbUpdateConcurrencyException) { return false; } }
        Assert.Single(await Task.WhenAll(Claim(a), Claim(b)), x => x);
    }

    [ChatDeletionPostgresTheory]
    [InlineData(0)] [InlineData(1)] [InlineData(2)] [InlineData(3)]
    public async Task All_save_overloads_stamp_once_and_preserve_acceptance_and_unrelated_entities(int variant)
    {
        var cs = await AccountPostgresStore.Connection(); var clock = new AccountClock();
        var observer = new TokenObserver();
        await using var db = AccountPostgresStore.Identity(cs, observer);
        var seed = await SeedIdentity(db, clock, BotGlobalApplications.Nqrb);
        var original = seed.Request.RowVersion.ToArray(); seed.Request.MarkAttempt(clock.Now);
        var originalUserId = seed.User.Id;
        if (variant == 0) db.SaveChanges();
        if (variant == 1) db.SaveChanges(false);
        if (variant == 2) await db.SaveChangesAsync();
        if (variant == 3) await db.SaveChangesAsync(false);
        Assert.NotEqual(original, seed.Request.RowVersion);
        Assert.Equal(seed.Request.RowVersion, observer.LastToken); // only one boundary pass before base
        Assert.Equal(1, observer.ModifiedRequestSaves);
        if (variant is 1 or 3)
        {
            Assert.Equal(original, db.Entry(seed.Request).Property(x => x.RowVersion).OriginalValue);
            db.ChangeTracker.AcceptAllChanges();
        }
        var saved = seed.Request.RowVersion.ToArray(); Assert.Equal(0, await db.SaveChangesAsync());
        Assert.Equal(saved, seed.Request.RowVersion); Assert.Equal(originalUserId, seed.User.Id);
        Assert.Equal(saved, (await db.AccountDeletionRequests.AsNoTracking().SingleAsync(x => x.Id == seed.Request.Id)).RowVersion);
    }

    [ChatDeletionPostgresFact]
    public async Task Cancellation_failure_rollback_and_reload_never_rebase_original_tokens()
    {
        var cs = await AccountPostgresStore.Connection(); var clock = new AccountClock();
        await using var db = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(db, clock, BotGlobalApplications.Nqrb);
        var original = seed.Request.RowVersion.ToArray(); seed.Request.MarkAttempt(clock.Now);
        using var cts = new CancellationTokenSource(); cts.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => db.SaveChangesAsync(cts.Token));
        Assert.Equal(original, seed.Request.RowVersion);
        await using (var tx = await db.Database.BeginTransactionAsync())
        {
            await db.SaveChangesAsync(false);
            Assert.Equal(original, db.Entry(seed.Request).Property(x => x.RowVersion).OriginalValue);
            await tx.RollbackAsync();
        }
        await db.Entry(seed.Request).ReloadAsync(); Assert.Equal(original, seed.Request.RowVersion);
        seed.Request.MarkAttempt(clock.Now); await db.SaveChangesAsync(); Assert.NotEqual(original, seed.Request.RowVersion);
        // A real database failure must not advance the persisted version or silently accept state.
        var saved = seed.Request.RowVersion.ToArray(); seed.Request.MarkAttempt(clock.Now);
        db.Entry(seed.Request).Property(x => x.ApplicationKey).CurrentValue = new string('x', 81);
        await Assert.ThrowsAsync<DbUpdateException>(() => db.SaveChangesAsync());
        Assert.Equal(saved, db.Entry(seed.Request).Property(x => x.RowVersion).OriginalValue);
        await db.Entry(seed.Request).ReloadAsync(); Assert.Equal(saved, seed.Request.RowVersion);
    }

    [ChatDeletionPostgresFact]
    public async Task Current_authority_rejects_stale_tracked_and_every_identity_attempt_mismatch()
    {
        var cs = await AccountPostgresStore.Connection(); var clock = new AccountClock();
        await using var db = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(db, clock, BotGlobalApplications.Nqrb);
        var reader = new ApplicationAccountDeletionAuthorityReader(db, clock);
        Assert.True(await reader.IsCurrentPendingAsync(seed.Scope.Identity, seed.Scope.Attempt!, default));
        var identity = seed.Scope.Identity; var attempt = seed.Scope.Attempt!;
        foreach (var bad in new[] { identity with { MembershipId = Guid.NewGuid() }, identity with { GlobalUserId = Guid.NewGuid() },
            identity with { SubjectId = identity.SubjectId.ToUpperInvariant() }, identity with { ApplicationKey = BotGlobalApplications.FamilyGames } })
            Assert.False(await reader.IsCurrentPendingAsync(bad, attempt, default));
        Assert.False(await reader.IsCurrentPendingAsync(identity, attempt with { OperationId = Guid.NewGuid() }, default));
        Assert.False(await reader.IsCurrentPendingAsync(identity, attempt with { ProcessorLeaseId = Guid.NewGuid() }, default));
        await using var fresh = AccountPostgresStore.Identity(cs);
        var operation = await fresh.AccountDeletionRequests.SingleAsync(x => x.Id == attempt.OperationId);
        operation.MarkRetry(clock.Now, "synthetic-retry"); await fresh.SaveChangesAsync();
        Assert.False(await reader.IsCurrentPendingAsync(identity, attempt, default));
        Assert.NotNull(seed.Request.ProcessorLeaseId); // intentionally stale tracked state was not consulted.
    }

    [ChatDeletionPostgresFact]
    public async Task Actual_FKs_reply_chains_and_post_file_database_rollback_are_recoverable()
    {
        await using var f = await AccountPostgresStore.Fixture();
        var conversation = await f.Seed("middle", "peer");
        var rollback = new ErasureCommitFault();
        await using var failedDb = new CommunicationDbContext(new DbContextOptionsBuilder<CommunicationDbContext>(f.Options).AddInterceptors(rollback).Options);
        await Assert.ThrowsAsync<IOException>(() => f.Eraser(failedDb).EraseAsync(f.Application, f.Scope, default));
        Assert.Empty(f.Storage.Files);
        Assert.True(await f.Db.ChatConversations.AnyAsync(x => x.Id == conversation));
        Assert.True(await f.Db.ChatVoiceTransfers.AnyAsync(x => x.ConversationId == conversation));
        await f.Erase();
        Assert.False(await f.Db.ChatConversations.AnyAsync(x => x.Id == conversation));
        await f.Erase(); // crash-equivalent after SQL commit, before finalization.
    }

    [ChatDeletionPostgresTheory]
    [InlineData(false, false)] [InlineData(true, false)] [InlineData(false, true)] [InlineData(true, true)]
    public async Task Send_waiting_before_or_after_gate_cannot_write_across_deletion(bool recipientDeletes, bool afterLock)
    {
        await using var f = await AccountPostgresStore.Fixture();
        var id = await f.Seed("middle", "peer");
        if (recipientDeletes) f.Actor.Current = f.Actor.Current with { SubjectId = "peer" };
        await using var sendDb = new CommunicationDbContext(f.Options);
        var pause = new PausingGate(new ChatAccountOperationGate(sendDb), afterLock);
        var sending = f.Engine(sendDb, pause).SendTextAsync(id, "late", "synthetic", default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        f.Directory.Inactive["middle"] = 0;
        var erase = f.Erase();
        if (!afterLock) await erase.WaitAsync(TimeSpan.FromSeconds(10));
        pause.Release.TrySetResult();
        Assert.True((await sending.WaitAsync(TimeSpan.FromSeconds(10))).Forbidden);
        await erase.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.False(await f.Db.ChatMessages.AnyAsync(x => x.ConversationId == id));
    }

    [ChatDeletionPostgresFact]
    public async Task Direct_creation_paused_before_gate_cannot_recreate_purged_account_history()
    {
        await using var f = await AccountPostgresStore.Fixture();
        await using var creatingDb = new CommunicationDbContext(f.Options);
        var pause = new PausingGate(new ChatAccountOperationGate(creatingDb), false);
        var creation = f.Engine(creatingDb, pause).CreateOrGetDirectAsync("peer", default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        f.Directory.Inactive["middle"] = 0; await f.Erase(); pause.Release.TrySetResult();
        Assert.Null(await creation.WaitAsync(TimeSpan.FromSeconds(10)));
        Assert.False(await f.Db.ChatConversations.AnyAsync(x => x.ApplicationId == f.AppId));
    }

    [ChatDeletionPostgresFact]
    public async Task PostgreSQL_cross_conversation_reply_FK_anomaly_preserves_every_blob()
    {
        await using var f = await AccountPostgresStore.Fixture();
        var target = await f.Seed("middle", "peer"); var other = await f.Seed("other", "peer");
        var root = await f.Db.ChatMessages.FirstAsync(x => x.ConversationId == target);
        await f.Db.ChatMessages.Where(x => x.ConversationId == other).ExecuteUpdateAsync(x => x.SetProperty(v => v.ReplyToMessageId, root.Id));
        await Assert.ThrowsAsync<InvalidOperationException>(() => f.Erase());
        Assert.Equal(0, f.Storage.DeleteCalls); Assert.Equal(2, f.Storage.Files.Count);
    }

    [ChatDeletionPostgresFact]
    public async Task Reversed_participant_lock_order_and_cancellation_release_real_connections()
    {
        await using var f = await AccountPostgresStore.Fixture();
        await using var second = new CommunicationDbContext(f.Options);
        var a = f.Gate(); var b = new ChatAccountOperationGate(second);
        var lease = await a.AcquireAsync(f.Application, ["middle", "peer"], default);
        using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(300));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => b.AcquireAsync(f.Application, ["peer", "middle"], cts.Token));
        await lease.DisposeAsync();
        await using var next = await b.AcquireAsync(f.Application, ["peer", "middle"], default).WaitAsync(TimeSpan.FromSeconds(10));
    }

    [ChatDeletionPostgresFact]
    public async Task Claimed_cached_dispatch_is_not_sent_after_deletion_barrier()
    {
        await using var f = await AccountPostgresStore.Fixture(); var id = await f.Seed("middle", "peer");
        await using var delivery = new CommunicationDbContext(f.Options);
        var pause = new PausingGate(new ChatAccountOperationGate(delivery), false);
        var sending = f.Dispatcher(delivery, pause).ProcessAsync(default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        f.Directory.Inactive["middle"] = 0; await f.Erase(); pause.Release.TrySetResult();
        await sending.WaitAsync(TimeSpan.FromSeconds(10)); Assert.Equal(0, f.Push.Calls);
        Assert.False(await f.Db.ChatMessages.AnyAsync(x => x.ConversationId == id));
    }

    [ChatDeletionPostgresFact]
    public async Task Already_started_fake_dispatch_drains_before_erasure_and_fresh_route_check_denies_revocation()
    {
        await using var f = await AccountPostgresStore.Fixture(); await f.Seed("middle", "peer");
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        f.Push.BeforeReturn = () => { entered.TrySetResult(); return release.Task; };
        await using var delivery = new CommunicationDbContext(f.Options);
        var sending = f.Dispatcher(delivery).ProcessAsync(default); await entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        f.Directory.Inactive["middle"] = 0; var erase = f.Erase();
        Assert.False(erase.IsCompleted); release.TrySetResult();
        await Task.WhenAll(sending, erase).WaitAsync(TimeSpan.FromSeconds(10)); Assert.Equal(1, f.Push.Calls);

        await using var next = await AccountPostgresStore.Fixture(); await next.Seed("middle", "peer");
        next.Routes.BeforeDestination = () => { next.Directory.Inactive["middle"] = 0; return Task.CompletedTask; };
        await using var nextDb = new CommunicationDbContext(next.Options);
        await next.Dispatcher(nextDb).ProcessAsync(default); Assert.Equal(0, next.Push.Calls);
    }

    [ChatDeletionPostgresFact]
    public async Task Voice_publish_across_revocation_ack_download_and_sweeper_do_not_resurrect()
    {
        await using var f = await AccountPostgresStore.Fixture(); var id = await f.Seed("middle", "peer");
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        f.Storage.BeforePublish = () => { entered.TrySetResult(); return release.Task; };
        await using var uploadDb = new CommunicationDbContext(f.Options);
        var upload = f.Engine(uploadDb).SendVoiceAsync(id, "late-voice", new MemoryStream([1, 2, 3]), "audio/mp4", 1000, default);
        await entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        var transfer = await f.Db.ChatVoiceTransfers.SingleAsync(x => x.ConversationId == id);
        await using var stale = new CommunicationDbContext(f.Options);
        _ = await stale.ChatVoiceTransfers.SingleAsync(x => x.Id == transfer.Id);
        f.Directory.Inactive["middle"] = 0; await f.Erase(); release.TrySetResult();
        Assert.True((await upload.WaitAsync(TimeSpan.FromSeconds(10))).Forbidden);
        Assert.Empty(f.Storage.Files);
        f.Actor.Current = f.Actor.Current with { SubjectId = "peer" };
        Assert.False(await f.Engine(stale).AcknowledgeVoiceAsync(transfer.Id, f.Routes.Device, transfer.Sha256, transfer.Length, default));
        Assert.Null(await f.Engine(stale).DownloadVoiceAsync(transfer.Id, default));
        await new ChatVoiceSweeper(stale, f.Storage, f.Clock).SweepAsync(default);
        Assert.False(await f.Db.ChatConversations.AnyAsync(x => x.Id == id));
    }

    [ChatDeletionPostgresFact]
    public async Task Processor_revocation_failure_retry_and_finalization_use_current_attempt_authority()
    {
        var cs = await AccountPostgresStore.Connection(); await using var f = await AccountPostgresStore.Fixture();
        await using var identity = AccountPostgresStore.Identity(cs);
        var seed = await SeedIdentity(identity, f.Clock, BotGlobalApplications.Nqrb, expired: true, subject: "scope:" + Guid.NewGuid().ToString("N"));
        await f.Seed(seed.Scope.Identity.SubjectId, "peer");
        var seen = new List<int>(); var authority = new ApplicationAccountDeletionAuthorityReader(identity, f.Clock);
        var actual = new NqrbChatAccountDeletionHandler(f.Apps, f.Apps, f.Eraser(authority: authority));
        var handlers = Pipeline(seen, async scope => {
            Assert.True(await authority.IsCurrentPendingAsync(scope.Identity, scope.Attempt!, default));
            await actual.DeleteAsync(scope, default);
        });
        var processor = Processor(identity, handlers, f.Clock); f.Storage.FailOnCall = 1;
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.AccessRevokedPending, await processor.TryProcessAsync(seed.Request.Id, default));
        Assert.DoesNotContain(400, seen); Assert.False((await identity.ApplicationMemberships.AsNoTracking().SingleAsync(x => x.Id == seed.Member.Id)).IsActive);
        Assert.True(await identity.AccountDeletionRequests.AnyAsync(x => x.Id == seed.Request.Id));
        f.Storage.FailOnCall = null; seen.Clear();
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.Completed, await processor.TryProcessAsync(seed.Request.Id, default));
        Assert.Equal(new[] { 50, 75, 100, 110, 150, 400 }, seen);
        Assert.False(await identity.AccountDeletionRequests.AnyAsync(x => x.Id == seed.Request.Id));
        Assert.False(await identity.ApplicationMemberships.AnyAsync(x => x.Id == seed.Member.Id));
    }

    [ChatDeletionPostgresFact]
    public async Task Expired_worker_cannot_purge_recreated_then_inactive_generation()
    {
        var cs = await AccountPostgresStore.Connection(); await using var f = await AccountPostgresStore.Fixture();
        await using var a = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(a, f.Clock, BotGlobalApplications.Nqrb, expired: true);
        a.ApplicationMemberships.Add(new(Guid.NewGuid(), BotGlobalApplications.FamilyGames, seed.Member.SubjectId, "Synthetic", seed.User.Id, false, f.Clock.Now));
        await a.SaveChangesAsync(); await f.Seed(seed.Member.SubjectId, "peer");
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var release = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var old = Processor(a, Pipeline([], async scope => { entered.TrySetResult(); await release.Task;
            await f.Eraser(authority: new ApplicationAccountDeletionAuthorityReader(a, f.Clock)).EraseAsync(f.Application, scope, default); }), f.Clock)
            .TryProcessAsync(seed.Request.Id, default);
        await entered.Task.WaitAsync(TimeSpan.FromSeconds(10)); f.Clock.Now += TimeSpan.FromMinutes(16);
        await using var b = AccountPostgresStore.Identity(cs); await using var chatB = new CommunicationDbContext(f.Options);
        var winner = Processor(b, Pipeline([], scope => f.Eraser(chatB, new ApplicationAccountDeletionAuthorityReader(b, f.Clock)).EraseAsync(f.Application, scope, default)), f.Clock);
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.Completed, await winner.TryProcessAsync(seed.Request.Id, default));
        // Retained global user => sequential replacement uses the same exact opaque subject.
        var replacement = new ApplicationMembership(Guid.NewGuid(), BotGlobalApplications.Nqrb, seed.Member.SubjectId, "Synthetic", seed.User.Id, false, f.Clock.Now);
        b.ApplicationMemberships.Add(replacement); await b.SaveChangesAsync();
        var newerConversation = await f.Seed(replacement.SubjectId, "peer");
        replacement.Deactivate();
        var newer = NewRequest(replacement, seed.User.Id, f.Clock, expired: false); b.AccountDeletionRequests.Add(newer); await b.SaveChangesAsync();
        var fileCount = f.Storage.Files.Count; var deletes = f.Storage.DeleteCalls;
        release.TrySetResult(); await old.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.True(await f.Db.ChatConversations.AnyAsync(x => x.Id == newerConversation));
        Assert.Equal(fileCount, f.Storage.Files.Count); Assert.Equal(deletes, f.Storage.DeleteCalls);
        Assert.True(await b.AccountDeletionRequests.AnyAsync(x => x.Id == newer.Id));
    }

    [ChatDeletionPostgresFact]
    public async Task Takeover_during_physical_delete_cannot_finalize_before_old_gate_releases()
    {
        var cs = await AccountPostgresStore.Connection(); await using var f = await AccountPostgresStore.Fixture();
        await using var a = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(a, f.Clock, BotGlobalApplications.Nqrb, expired: true);
        await f.Seed(seed.Member.SubjectId, "peer");
        using var entered = new ManualResetEventSlim(); using var release = new ManualResetEventSlim();
        f.Storage.BeforeDelete = () => { entered.Set(); if (!release.Wait(TimeSpan.FromSeconds(15))) throw new TimeoutException(); };
        var old = Task.Run(() => Processor(a, Pipeline([], scope => f.Eraser(authority: new ApplicationAccountDeletionAuthorityReader(a, f.Clock))
            .EraseAsync(f.Application, scope, default)), f.Clock).TryProcessAsync(seed.Request.Id, default));
        Assert.True(entered.Wait(TimeSpan.FromSeconds(10))); f.Clock.Now += TimeSpan.FromMinutes(16);
        await using var b = AccountPostgresStore.Identity(cs); await using var chatB = new CommunicationDbContext(f.Options);
        var gate = new ObservedGate(new ChatAccountOperationGate(chatB));
        var winner = Processor(b, Pipeline([], scope => f.Eraser(chatB, new ApplicationAccountDeletionAuthorityReader(b, f.Clock), gate)
            .EraseAsync(f.Application, scope, default)), f.Clock).TryProcessAsync(seed.Request.Id, default);
        await gate.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.False(winner.IsCompleted); Assert.True(await b.ApplicationMemberships.AsNoTracking().AnyAsync(x => x.Id == seed.Member.Id));
        f.Storage.BeforeDelete = null; release.Set();
        await Task.WhenAll(old, winner).WaitAsync(TimeSpan.FromSeconds(15));
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.Completed, winner.Result);
        Assert.False(await b.AccountDeletionRequests.AnyAsync(x => x.Id == seed.Request.Id)); Assert.Empty(f.Storage.Files);
    }


    [ChatDeletionPostgresTheory]
    [InlineData("before-context")] [InlineData("before-gate")] [InlineData("after-gate")]
    public async Task Old_authenticated_membership_never_inherits_recreated_active_subject(string stage)
    {
        var cs = await AccountPostgresStore.Connection(); await using var f = await AccountPostgresStore.Fixture();
        await using var identity = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(identity, f.Clock, BotGlobalApplications.Nqrb);
        var subject = seed.Member.SubjectId;
        f.Actor.Current = f.Actor.Current with { SubjectId = subject };
        f.Directory.References[subject] = seed.Member.Id.ToString("D");
        var request = f.Request(); // authenticates M1 before any engine/gate wait
        await using var oldDb = new CommunicationDbContext(f.Options);
        var pause = new PausingGate(new ChatAccountOperationGate(oldDb), stage == "after-gate");
        var engine = f.Engine(oldDb, pause, request);
        Task<ChatConversationView?>? pending = null;
        if (stage != "before-context")
        {
            pending = engine.CreateOrGetDirectAsync("peer", default);
            await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        }
        f.Directory.Inactive[subject] = 0;
        var erasing = f.Eraser(authority: new ApplicationAccountDeletionAuthorityReader(identity, f.Clock)).EraseAsync(f.Application, seed.Scope, default);
        if (stage == "after-gate")
        {
            Assert.False(erasing.IsCompleted); pause.Release.TrySetResult();
            Assert.Null(await pending!.WaitAsync(TimeSpan.FromSeconds(10)));
        }
        await erasing.WaitAsync(TimeSpan.FromSeconds(10));
        identity.Remove(seed.Request); identity.Remove(seed.Member); await identity.SaveChangesAsync();
        var replacement = new ApplicationMembership(Guid.NewGuid(), BotGlobalApplications.Nqrb, subject, "New generation", seed.User.Id, false, f.Clock.Now);
        identity.ApplicationMemberships.Add(replacement); await identity.SaveChangesAsync();
        f.Directory.References[subject] = replacement.Id.ToString("D"); f.Directory.Inactive.TryRemove(subject, out _);
        if (stage == "before-context") { pause.Release.TrySetResult(); Assert.Null(await engine.CreateOrGetDirectAsync("peer", default)); }
        if (stage == "before-gate") { pause.Release.TrySetResult(); Assert.Null(await pending!.WaitAsync(TimeSpan.FromSeconds(10))); }
        Assert.False(await f.Db.ChatConversations.AnyAsync(x => x.ApplicationId == f.AppId));
        var valid = await f.Engine().CreateOrGetDirectAsync("peer", default); Assert.NotNull(valid);
        Assert.Null(await engine.ListMessagesAsync(valid.ConversationId, 0, 10, default));
        Assert.True((await engine.SendTextAsync(valid.ConversationId, "old", "denied", default)).Forbidden);
    }

    [ChatDeletionPostgresTheory]
    [InlineData("active")] [InlineData("guest")] [InlineData("unrevoked")] [InlineData("expired")]
    [InlineData("missing-member")] [InlineData("member-user")] [InlineData("member-app")] [InlineData("member-subject")]
    [InlineData("expired-after-gate-wait")]
    public async Task Persisted_authority_negatives_block_every_destructive_side_effect(string fault)
    {
        var cs = await AccountPostgresStore.Connection(); await using var f = await AccountPostgresStore.Fixture();
        await using var identity = AccountPostgresStore.Identity(cs); var seed = await SeedIdentity(identity, f.Clock, BotGlobalApplications.Nqrb);
        var conversation = await f.Seed(seed.Member.SubjectId, "peer");
        if (fault == "active") identity.Entry(seed.Member).Property(x => x.IsActive).CurrentValue = true;
        if (fault == "guest") identity.Entry(seed.Member).Property(x => x.IsGuest).CurrentValue = true;
        if (fault == "unrevoked") identity.Entry(seed.Request).Property(x => x.AccessRevokedAtUtc).CurrentValue = null;
        if (fault == "expired") f.Clock.Now += TimeSpan.FromMinutes(16);
        if (fault == "missing-member") identity.Remove(seed.Member);
        if (fault == "member-app") identity.Entry(seed.Member).Property(x => x.ApplicationKey).CurrentValue = "synthetic-other";
        if (fault == "member-subject") identity.Entry(seed.Member).Property(x => x.SubjectId).CurrentValue = "changed:" + Guid.NewGuid();
        if (fault == "member-user")
        {
            var other = new ApplicationUser(Guid.NewGuid(), "other" + Guid.NewGuid(), Guid.NewGuid() + "@example.test", "Other");
            identity.Users.Add(other); identity.Entry(seed.Member).Property(x => x.GlobalUserId).CurrentValue = other.Id;
        }
        await identity.SaveChangesAsync();
        var aborts = 0; f.Connections.Add("protected", new(f.Application, seed.Scope.Identity.SubjectId, ChatActorMechanism.ApplicationSession), new(), new((_, _) => Task.FromResult(true)), () => aborts++);
        var before = await Snapshot(f, [conversation]);
        var pause = new PausingGate(f.Gate(), false);
        var erase = f.Eraser(authority: new ApplicationAccountDeletionAuthorityReader(identity, f.Clock), gate: pause).EraseAsync(f.Application, seed.Scope, default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        if (fault == "expired-after-gate-wait") f.Clock.Now += TimeSpan.FromMinutes(16);
        pause.Release.TrySetResult(); await Assert.ThrowsAsync<InvalidOperationException>(() => erase);
        Assert.Equal(before, await Snapshot(f, [conversation])); Assert.Equal(0, aborts); Assert.Equal(0, f.Storage.DeleteCalls);
    }

    [ChatDeletionPostgresFact]
    public async Task Nqrb_positive_engine_flow_uses_real_gate_and_protects_full_other_conversation_rows()
    {
        await using var f = await AccountPostgresStore.Fixture();
        var unrelated = await f.Seed("unrelated", "peer"); var other = await f.Seed("middle", "peer", Guid.NewGuid());
        var protectedBefore = await Snapshot(f, [unrelated, other]);
        var engine = f.Engine(); var conversation = (await engine.CreateOrGetDirectAsync("peer", default))!; Assert.NotNull(conversation);
        var text = (await engine.SendTextAsync(conversation.ConversationId, "text", "original", default)).Message!; Assert.NotNull(text);
        var reply = (await engine.SendTextAsync(conversation.ConversationId, "reply", "reply", text.MessageId, default)).Message!;
        Assert.Equal(text.MessageId, reply.ReplyToMessageId);
        Assert.Equal("edited", (await engine.EditTextAsync(conversation.ConversationId, text.MessageId, "edited", default)).Message!.Text);
        Assert.NotNull((await engine.DeleteMessageAsync(conversation.ConversationId, reply.MessageId, default)).Message!.DeletedAtUtc);
        var voice = (await engine.SendVoiceAsync(conversation.ConversationId, "voice", new MemoryStream([1, 2, 3]), "audio/mp4", 1000, default)).Message!;
        var transfer = await f.Db.ChatVoiceTransfers.AsNoTracking().SingleAsync(x => x.Id == voice.VoiceTransferId);
        f.Actor.Current = f.Actor.Current with { SubjectId = "peer" }; var recipient = f.Engine();
        Assert.Equal(voice.Sequence, await recipient.AdvanceReadReceiptAsync(conversation.ConversationId, voice.Sequence, default));
        Assert.Equal(3, (await recipient.ListMessagesAsync(conversation.ConversationId, 0, 10, default))!.Items.Count);
        var download = await recipient.DownloadVoiceAsync(transfer.Id, default); Assert.NotNull(download); await download.Value.Content.DisposeAsync();
        Assert.True(await recipient.AcknowledgeVoiceAsync(transfer.Id, f.Routes.Device, transfer.Sha256, transfer.Length, default));
        await f.Db.ChatDispatches.Where(x => x.ApplicationId == f.AppId && x.MessageId == text.MessageId)
            .ExecuteUpdateAsync(x => x.SetProperty(d => d.LeaseId, Guid.NewGuid()).SetProperty(d => d.NextAttemptAtUtc, f.Clock.Now.AddMinutes(2)));
        await f.Erase(); Assert.Equal(protectedBefore, await Snapshot(f, [unrelated, other]));
        Assert.False(await f.Db.ChatConversations.AnyAsync(x => x.Id == conversation.ConversationId));
    }

    [ChatDeletionPostgresTheory]
    [InlineData("ack-candidate")] [InlineData("download-before-open")]
    public async Task Voice_candidate_paused_before_gate_cannot_ack_or_open_after_barrier(string operation)
    {
        await using var f = await AccountPostgresStore.Fixture(); var id = await f.Seed("middle", "peer");
        var transfer = await f.Db.ChatVoiceTransfers.AsNoTracking().SingleAsync(x => x.ConversationId == id);
        // Seed voice is sent by peer to middle, so current actor is the recipient.
        await using var db = new CommunicationDbContext(f.Options); var pause = new PausingGate(new ChatAccountOperationGate(db), false);
        var engine = f.Engine(db, pause);
        Task<bool>? ack = null; Task<(ChatVoiceTransfer Transfer, Stream Content)?>? download = null;
        if (operation == "ack-candidate") ack = engine.AcknowledgeVoiceAsync(transfer.Id, f.Routes.Device, transfer.Sha256, transfer.Length, default);
        else download = engine.DownloadVoiceAsync(transfer.Id, default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10));
        f.Directory.Inactive["middle"] = 0; await f.Erase(); pause.Release.TrySetResult();
        if (ack is not null) Assert.False(await ack.WaitAsync(TimeSpan.FromSeconds(10)));
        if (download is not null) Assert.Null(await download.WaitAsync(TimeSpan.FromSeconds(10)));
        Assert.Equal(0, f.Storage.OpenCalls); Assert.False(await db.ChatVoiceTransfers.AnyAsync(x => x.Id == transfer.Id));
    }

    [ChatDeletionPostgresFact]
    public async Task Ack_save_holds_gate_and_already_open_download_is_not_claimed_recalled()
    {
        await using var f = await AccountPostgresStore.Fixture(); var id = await f.Seed("middle", "peer");
        var transfer = await f.Db.ChatVoiceTransfers.AsNoTracking().SingleAsync(x => x.ConversationId == id);
        var opened = await f.Engine().DownloadVoiceAsync(transfer.Id, default); Assert.NotNull(opened);
        var pause = new SavePause();
        await using var ackDb = new CommunicationDbContext(new DbContextOptionsBuilder<CommunicationDbContext>(f.Options).AddInterceptors(pause).Options);
        var ack = f.Engine(ackDb).AcknowledgeVoiceAsync(transfer.Id, f.Routes.Device, transfer.Sha256, transfer.Length, default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10)); var erase = f.Erase();
        Assert.False(erase.IsCompleted); pause.Release.TrySetResult();
        Assert.True(await ack.WaitAsync(TimeSpan.FromSeconds(10))); await erase.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.Equal(1, opened.Value.Content.ReadByte()); await opened.Value.Content.DisposeAsync();
        Assert.False(await f.Db.ChatVoiceTransfers.AnyAsync(x => x.Id == transfer.Id));
    }

    [ChatDeletionPostgresFact]
    public async Task Sweeper_stale_save_after_purge_cannot_resurrect_and_mid_purge_cancellation_retries()
    {
        await using var f = await AccountPostgresStore.Fixture(); var id = await f.Seed("middle", "peer");
        var pause = new SavePause();
        await using var sweepDb = new CommunicationDbContext(new DbContextOptionsBuilder<CommunicationDbContext>(f.Options).AddInterceptors(pause).Options);
        f.Clock.Now += TimeSpan.FromDays(8);
        var sweeping = new ChatVoiceSweeper(sweepDb, f.Storage, f.Clock).SweepAsync(default);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10)); await f.Erase(); pause.Release.TrySetResult();
        await Assert.ThrowsAsync<DbUpdateConcurrencyException>(() => sweeping);
        Assert.False(await f.Db.ChatVoiceTransfers.AnyAsync(x => x.ConversationId == id));
        await using var retry = await AccountPostgresStore.Fixture(); await retry.Seed("middle", "alpha"); await retry.Seed("middle", "zulu");
        using var cts = new CancellationTokenSource(); retry.Storage.BeforeDelete = () => { if (retry.Storage.DeleteCalls == 0) cts.Cancel(); };
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => retry.Erase(cts.Token));
        Assert.Single(retry.Storage.Files); Assert.Equal(2, await retry.Db.ChatVoiceTransfers.CountAsync(x => x.ApplicationId == retry.AppId));
        retry.Storage.BeforeDelete = null; await retry.Erase(); Assert.Empty(retry.Storage.Files);
    }

    [ChatDeletionPostgresFact]
    public async Task Unrelated_identity_save_and_mid_save_cancellation_preserve_request_original_token()
    {
        var cs = await AccountPostgresStore.Connection(); var clock = new AccountClock();
        var pause = new RequestCommandPause(); await using var db = AccountPostgresStore.Identity(cs, pause);
        var seed = await SeedIdentity(db, clock, BotGlobalApplications.Nqrb); var original = seed.Request.RowVersion.ToArray();
        seed.User.SetDisplayName("Changed unrelated user"); await db.SaveChangesAsync();
        Assert.Equal(original, seed.Request.RowVersion);
        Assert.Equal("Changed unrelated user", (await db.Users.AsNoTracking().SingleAsync(x => x.Id == seed.User.Id)).DisplayName);
        pause.Enabled = true; seed.Request.MarkAttempt(clock.Now);
        using var cts = new CancellationTokenSource(); var saving = db.SaveChangesAsync(cts.Token);
        await pause.Entered.Task.WaitAsync(TimeSpan.FromSeconds(10)); cts.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => saving);
        Assert.Equal(original, db.Entry(seed.Request).Property(x => x.RowVersion).OriginalValue);
        await using var fresh = AccountPostgresStore.Identity(cs);
        Assert.Equal(original, (await fresh.AccountDeletionRequests.SingleAsync(x => x.Id == seed.Request.Id)).RowVersion);
        pause.Enabled = false; await db.Entry(seed.Request).ReloadAsync(); seed.Request.MarkAttempt(clock.Now); await db.SaveChangesAsync();
        Assert.NotEqual(original, seed.Request.RowVersion);
    }

    [ChatDeletionPostgresFact]
    public async Task Fresh_pipeline_commits_revocation_only_after110_before_chat_and_denies_old_login_until_success()
    {
        var cs = await AccountPostgresStore.Connection(); await using var f = await AccountPostgresStore.Fixture();
        await using var db = AccountPostgresStore.Identity(cs);
        var user = new ApplicationUser(Guid.NewGuid(), "fresh" + Guid.NewGuid(), Guid.NewGuid() + "@example.test", "Synthetic");
        var member = new ApplicationMembership(Guid.NewGuid(), BotGlobalApplications.Nqrb, "user:" + user.Id.ToString("N"), "Synthetic", user.Id, false, f.Clock.Now);
        var request = new ApplicationAccountDeletionRequest(Guid.NewGuid(), member.Id, user.Id, member.ApplicationKey, member.SubjectId, [], f.Clock.Now);
        var session = new MobileApplicationSession(Guid.NewGuid(), member.Id, MobileApplicationTokenService.Hash("synthetic-access" + user.Id),
            MobileApplicationTokenService.Hash("synthetic-refresh" + user.Id), f.Clock.Now.AddHours(1), f.Clock.Now.AddDays(1), f.Clock.Now);
        db.Users.Add(user); db.ApplicationMemberships.Add(member); db.AccountDeletionRequests.Add(request); db.MobileApplicationSessions.Add(session);
        db.Set<IdentityUserLogin<Guid>>().Add(new() { UserId = user.Id, LoginProvider = "google", ProviderKey = user.Id.ToString(), ProviderDisplayName = "Google" });
        await db.SaveChangesAsync(); await f.Seed(member.SubjectId, "peer");
        var failBeforeBarrier = true; var failChat = true; var seen = new List<int>();
        var handlers = new[] { 50, 60, 75, 100, 110, 150, 400 }.Select(order => (IApplicationAccountDeletionHandler)new PipelineHandler(order, seen, async scope => {
            await using var observer = AccountPostgresStore.Identity(cs);
            var persisted = await observer.AccountDeletionRequests.AsNoTracking().SingleAsync(x => x.Id == request.Id);
            Assert.False((await observer.ApplicationMemberships.AsNoTracking().SingleAsync(x => x.Id == member.Id)).IsActive);
            Assert.NotNull((await observer.MobileApplicationSessions.AsNoTracking().SingleAsync(x => x.Id == session.Id)).RevokedAtUtc);
            if (order <= 110 && persisted.AttemptCount == 1) Assert.Null(persisted.AccessRevokedAtUtc);
            if (order == 110 && failBeforeBarrier) { failBeforeBarrier = false; throw new IOException("synthetic-before-barrier"); }
            if (order == 150)
            {
                Assert.NotNull(persisted.AccessRevokedAtUtc);
                Assert.True(await new ApplicationAccountDeletionAuthorityReader(observer, f.Clock).IsCurrentPendingAsync(scope.Identity, scope.Attempt!, default));
                if (failChat) { failChat = false; throw new IOException("synthetic-chat-failure"); }
                await f.Eraser(authority: new ApplicationAccountDeletionAuthorityReader(observer, f.Clock)).EraseAsync(f.Application, scope, default);
            }
        })).ToArray();
        var processor = Processor(db, handlers, f.Clock);
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.BusyBeforeAccessRevocation, await processor.TryProcessAsync(request.Id, default));
        await using (var observer = AccountPostgresStore.Identity(cs))
        {
            Assert.Null((await observer.AccountDeletionRequests.SingleAsync(x => x.Id == request.Id)).AccessRevokedAtUtc);
            Assert.Null(await new MobileApplicationSessionAuthenticator(observer, f.Clock).AuthenticateAsync("synthetic-access" + user.Id, default));
            using var users = UserManager(observer);
            var login = new MobileFederatedIdentityService(observer, users, new AccountValidator(user), new MobileApplicationTokenService(observer, f.Clock), f.Clock);
            var result = await login.AuthenticateAsync(BotGlobalApplications.Nqrb, new("google", "synthetic-token"), default);
            Assert.Contains("account_deletion_pending", result.Errors["account"]);
        }
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.AccessRevokedPending, await processor.TryProcessAsync(request.Id, default));
        Assert.True(await db.AccountDeletionRequests.AnyAsync(x => x.Id == request.Id));
        Assert.Equal(ApplicationAccountDeletionProcessOutcome.Completed, await processor.TryProcessAsync(request.Id, default));
        Assert.False(await db.ApplicationMemberships.AnyAsync(x => x.Id == member.Id));
    }

    private static UserManager<ApplicationUser> UserManager(IdentityDbContext db) => new(
        new Microsoft.AspNetCore.Identity.EntityFrameworkCore.UserStore<ApplicationUser, IdentityRole<Guid>, IdentityDbContext, Guid>(db),
        Options.Create(new IdentityOptions()), new PasswordHasher<ApplicationUser>(), [], [], new UpperInvariantLookupNormalizer(),
        new IdentityErrorDescriber(), new ServiceCollection().BuildServiceProvider(), NullLogger<UserManager<ApplicationUser>>.Instance);
    private sealed class AccountValidator(ApplicationUser user) : IFederatedIdentityTokenValidator
    {
        public Task<FederatedIdentityValidationResult> ValidateAsync(string app, string provider, string token, CancellationToken cancellation) =>
            Task.FromResult(FederatedIdentityValidationResult.Success(new("google", user.Id.ToString(), user.Email!, user.DisplayName)));
    }
    private static async Task<string> Snapshot(AccountChatFixture f, Guid[] ids)
    {
        var messages = await f.Db.ChatMessages.AsNoTracking().Where(x => ids.Contains(x.ConversationId)).OrderBy(x => x.Id).ToArrayAsync();
        var mids = messages.Select(x => x.Id).ToArray();
        var voices = await f.Db.ChatVoiceTransfers.AsNoTracking().Where(x => ids.Contains(x.ConversationId)).OrderBy(x => x.Id).ToArrayAsync();
        return JsonSerializer.Serialize(new {
            Conversations = await f.Db.ChatConversations.AsNoTracking().Where(x => ids.Contains(x.Id)).OrderBy(x => x.Id).ToArrayAsync(),
            Messages = messages, Voices = voices,
            Receipts = await f.Db.ChatReceipts.AsNoTracking().Where(x => ids.Contains(x.ConversationId)).OrderBy(x => x.ConversationId).ThenBy(x => x.SubjectId).ToArrayAsync(),
            Dispatches = await f.Db.ChatDispatches.AsNoTracking().Where(x => mids.Contains(x.MessageId)).OrderBy(x => x.Id).ToArrayAsync(),
            Bytes = voices.Select(x => new { x.FileKey, Bytes = f.Storage.Files.TryGetValue(x.FileKey, out var bytes) ? Convert.ToHexString(bytes) : null }).ToArray()
        });
    }
    private sealed class SavePause : SaveChangesInterceptor
    {
        public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Release { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private int calls;
        public override async ValueTask<InterceptionResult<int>> SavingChangesAsync(DbContextEventData data, InterceptionResult<int> result, CancellationToken token = default)
        { if (Interlocked.Increment(ref calls) == 1) { Entered.TrySetResult(); await Release.Task.WaitAsync(TimeSpan.FromSeconds(15), token); } return result; }
    }
    private sealed class RequestCommandPause : DbCommandInterceptor
    {
        public bool Enabled;
        public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public override async ValueTask<InterceptionResult<DbDataReader>> ReaderExecutingAsync(DbCommand command, CommandEventData data, InterceptionResult<DbDataReader> result, CancellationToken token = default)
        {
            if (Enabled && command.CommandText.Contains("UPDATE", StringComparison.Ordinal) && command.CommandText.Contains("ApplicationAccountDeletionRequests", StringComparison.Ordinal))
            { Entered.TrySetResult(); await Task.Delay(Timeout.InfiniteTimeSpan, token); }
            return result;
        }
    }

    internal static ApplicationAccountDeletionProcessor Processor(IdentityDbContext db, IEnumerable<IApplicationAccountDeletionHandler> handlers, TimeProvider clock) =>
        new(db, handlers, clock, NullLogger<ApplicationAccountDeletionProcessor>.Instance);
    internal static IApplicationAccountDeletionHandler[] Pipeline(List<int> seen, Func<ApplicationAccountDeletionScope, Task> chat) =>
        new[] { 50, 75, 100, 110, 150, 400 }.Select(order => (IApplicationAccountDeletionHandler)new PipelineHandler(order, seen, order == 150 ? chat : _ => Task.CompletedTask)).ToArray();
    internal static async Task<IdentitySeed> SeedIdentity(IdentityDbContext db, AccountClock clock, string app, bool expired = false, string? subject = null)
    {
        var user = new ApplicationUser(Guid.NewGuid(), "synthetic" + Guid.NewGuid().ToString("N"), Guid.NewGuid() + "@example.test", "Synthetic");
        var member = new ApplicationMembership(Guid.NewGuid(), app, subject ?? $"user:{user.Id:N}", "Synthetic", user.Id, false, clock.Now);
        member.Deactivate(); var request = NewRequest(member, user.Id, clock, expired);
        db.Users.Add(user); db.ApplicationMemberships.Add(member); db.AccountDeletionRequests.Add(request); await db.SaveChangesAsync();
        return new(user, member, request, new(new(member.Id, user.Id, member.SubjectId, app), [], new(request.Id, request.ProcessorLeaseId!.Value)));
    }
    internal static ApplicationAccountDeletionRequest NewRequest(ApplicationMembership member, Guid userId, AccountClock clock, bool expired)
    {
        var request = new ApplicationAccountDeletionRequest(Guid.NewGuid(), member.Id, userId, member.ApplicationKey, member.SubjectId, [], clock.Now);
        request.MarkAccessRevoked(clock.Now);
        Assert.True(request.TryAcquireLease(Guid.NewGuid(), expired ? clock.Now.AddMinutes(-20) : clock.Now, TimeSpan.FromMinutes(15)));
        return request;
    }
    internal sealed record IdentitySeed(ApplicationUser User, ApplicationMembership Member, ApplicationAccountDeletionRequest Request, ApplicationAccountDeletionScope Scope);
    private sealed class PipelineHandler(int order, List<int> seen, Func<ApplicationAccountDeletionScope, Task> action) : IApplicationAccountDeletionHandler
    {
        public int Order => order; public string StepName => "synthetic-" + order; public bool RevokesAccess => order is 50 or 75 or 100 or 110;
        public Task DeleteAsync(ApplicationAccountDeletionScope scope, CancellationToken token) { seen.Add(order); return action(scope); }
    }
    private sealed class TokenObserver : SaveChangesInterceptor
    {
        public byte[]? LastToken; public int ModifiedRequestSaves;
        private void Observe(DbContextEventData data) { var entry = data.Context!.ChangeTracker.Entries<ApplicationAccountDeletionRequest>().SingleOrDefault(x => x.State == EntityState.Modified); if (entry is not null) { ModifiedRequestSaves++; LastToken = entry.Entity.RowVersion.ToArray(); } }
        public override InterceptionResult<int> SavingChanges(DbContextEventData data, InterceptionResult<int> result) { Observe(data); return result; }
        public override ValueTask<InterceptionResult<int>> SavingChangesAsync(DbContextEventData data, InterceptionResult<int> result, CancellationToken token = default) { Observe(data); return ValueTask.FromResult(result); }
    }
    private sealed class ErasureCommitFault : DbTransactionInterceptor
    {
        public override ValueTask<InterceptionResult> TransactionCommittingAsync(DbTransaction transaction, TransactionEventData data, InterceptionResult result, CancellationToken token = default) =>
            throw new IOException("synthetic_pre_commit_failure");
    }
}

internal sealed class PausingGate(IChatAccountOperationGate inner, bool afterLock) : IChatAccountOperationGate
{
    public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public TaskCompletionSource Release { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public async Task<IAsyncDisposable> AcquireAsync(ChatApplication app, IEnumerable<string> subjects, CancellationToken token)
    {
        IAsyncDisposable? lease = null;
        if (afterLock) lease = await inner.AcquireAsync(app, subjects, token);
        try
        {
            Entered.TrySetResult(); await Release.Task.WaitAsync(TimeSpan.FromSeconds(15), token);
            return lease ?? await inner.AcquireAsync(app, subjects, token);
        }
        catch { if (lease is not null) await lease.DisposeAsync(); throw; }
    }
}
internal sealed class ObservedGate(IChatAccountOperationGate inner) : IChatAccountOperationGate
{
    public TaskCompletionSource Entered { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public Task<IAsyncDisposable> AcquireAsync(ChatApplication app, IEnumerable<string> subjects, CancellationToken token)
    { Entered.TrySetResult(); return inner.AcquireAsync(app, subjects, token); }
}
public sealed class BaselineIdentityModelCustomizer(ModelCustomizerDependencies dependencies) : ModelCustomizer(dependencies)
{
    public override void Customize(ModelBuilder builder, DbContext context)
    { base.Customize(builder, context); builder.Entity<ApplicationAccountDeletionRequest>().Property(x => x.RowVersion).IsRowVersion(); }
}
internal static class AccountPostgresStore
{
    private static readonly Lazy<Task<string>> Ready = new(Initialize);
    public static Task<string> Connection() => Ready.Value;
    public static IdentityDbContext Identity(string cs, params IInterceptor[] interceptors) => new(new DbContextOptionsBuilder<IdentityDbContext>().UseNpgsql(cs).AddInterceptors(interceptors).Options);
    public static async Task<AccountChatFixture> Fixture()
    {
        var cs = await Connection(); var options = new DbContextOptionsBuilder<CommunicationDbContext>().UseNpgsql(cs).Options;
        var fixture = new AccountChatFixture { Options = options, Db = new(options) }; fixture.Initialize(); return fixture;
    }
    private static async Task<string> Initialize()
    {
        var builder = new NpgsqlConnectionStringBuilder(Environment.GetEnvironmentVariable("BOTGLOBAL_CHAT_DELETION_TEST_POSTGRES"));
        string[] allowed = ["Host", "Port", "Database", "Username", "Password", "SSL Mode", "Include Error Detail"];
        if (builder.Keys.Cast<string>().Any(x => !allowed.Contains(x, StringComparer.OrdinalIgnoreCase)) || builder.Host is not ("127.0.0.1" or "localhost") ||
            !Regex.IsMatch(builder.Database ?? "", "^chat_rehearsal_deletion_[a-z0-9_]+$") || string.IsNullOrWhiteSpace(builder.Username) || string.IsNullOrWhiteSpace(builder.Password))
            throw new InvalidOperationException("Dedicated parent-provisioned local deletion database required.");
        builder.IncludeErrorDetail = false; builder.SslMode = SslMode.Disable; builder.Pooling = false; builder.Timeout = 5; builder.CommandTimeout = 30;
        var cs = builder.ConnectionString;
        await using var connection = new NpgsqlConnection(cs); await connection.OpenAsync();
        await using (var check = new NpgsqlCommand("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND n.nspname NOT LIKE 'pg_toast%' AND c.relkind IN ('r','p','v','m','f','S')", connection))
            Assert.Equal(0L, (long)(await check.ExecuteScalarAsync())!);
        await using var identity = Identity(cs); await identity.Database.ExecuteSqlRawAsync(identity.Database.GenerateCreateScript());
        await using var chat = new CommunicationDbContext(new DbContextOptionsBuilder<CommunicationDbContext>().UseNpgsql(cs).Options);
        // Derive only the real application-scoped Chat tables. Legacy Communication tables
        // have independent provider assumptions and are not part of account chat erasure.
        // Keep every native Chat column/index/FK/collation; do not rewrite generated SQL.
        string[] tables = ["ChatConversations", "ChatMessages", "ChatVoiceTransfers", "ChatReceipts", "ChatDispatches"];
        var model = chat.GetService<IDesignTimeModel>().Model;
        var operations = chat.GetService<IMigrationsModelDiffer>().GetDifferences(null, model.GetRelationalModel())
            .Where(x => x is CreateTableOperation table && tables.Contains(table.Name) ||
                x is CreateIndexOperation index && tables.Contains(index.Table)).ToArray();
        Assert.Equal(tables.Order(), operations.OfType<CreateTableOperation>().Select(x => x.Name).Order());
        await chat.Database.ExecuteSqlRawAsync("CREATE SCHEMA communication");
        foreach (var command in chat.GetService<IMigrationsSqlGenerator>().Generate(operations, model))
            await chat.Database.ExecuteSqlRawAsync(command.CommandText);
        await using var catalog = new NpgsqlCommand("SELECT a.attnotnull, pg_get_expr(d.adbin,d.adrelid), (SELECT count(*) FROM pg_trigger WHERE tgrelid=a.attrelid AND NOT tgisinternal) FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum WHERE a.attrelid='identity.\"ApplicationAccountDeletionRequests\"'::regclass AND a.attname='RowVersion'", connection);
        await using var reader = await catalog.ExecuteReaderAsync(); Assert.True(await reader.ReadAsync()); Assert.True(reader.GetBoolean(0)); Assert.True(reader.IsDBNull(1)); Assert.Equal(0L, reader.GetInt64(2));
        return cs;
    }
}
public sealed class ChatDeletionPostgresFactAttribute : FactAttribute
{
    public ChatDeletionPostgresFactAttribute() { if (string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable("BOTGLOBAL_CHAT_DELETION_TEST_POSTGRES"))) Skip = "Parent must provision a fresh isolated chat_rehearsal_deletion_ database."; }
}
public sealed class ChatDeletionPostgresTheoryAttribute : TheoryAttribute
{
    public ChatDeletionPostgresTheoryAttribute() { if (string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable("BOTGLOBAL_CHAT_DELETION_TEST_POSTGRES"))) Skip = "Parent must provision a fresh isolated chat_rehearsal_deletion_ database."; }
}
