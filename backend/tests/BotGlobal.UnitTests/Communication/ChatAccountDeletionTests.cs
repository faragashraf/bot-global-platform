using System.Collections.Concurrent;
using System.Security.Claims;
using System.Security.Cryptography;
using BotGlobal.Communication.Application.Chat;
using BotGlobal.Communication.Application.MobileNotifications.Push;
using BotGlobal.Communication.Domain.Chat;
using BotGlobal.Communication.Hubs;
using BotGlobal.Communication.Infrastructure.Persistence;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.SignalR;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;

namespace BotGlobal.UnitTests.Communication;

public sealed class ChatAccountDeletionTests
{
    [Fact]
    public async Task Both_participant_positions_all_chat_rows_and_voice_are_purged_with_other_apps_preserved()
    {
        await using var f = await AccountChatFixture.Sqlite();
        var first = await f.Seed("middle", "zulu");
        var second = await f.Seed("alpha", "middle");
        var unrelated = await f.Seed("other", "peer");
        var otherApp = await f.Seed("middle", "zulu", Guid.NewGuid());
        var survivingFiles = (await f.Db.ChatVoiceTransfers.Where(x => x.ConversationId == unrelated || x.ConversationId == otherApp).ToListAsync()).Select(x => x.FileKey).Order().ToArray();
        await f.Erase();
        Assert.Equal(new[] { unrelated, otherApp }.Order(), (await f.Db.ChatConversations.Select(x => x.Id).ToListAsync()).Order());
        Assert.Equal(survivingFiles, f.Storage.Files.Keys.Order());
        Assert.False(await f.Db.ChatMessages.AnyAsync(x => x.ConversationId == first || x.ConversationId == second));
        Assert.Equal(4, await f.Db.ChatMessages.CountAsync());
        Assert.Equal(2, await f.Db.ChatReceipts.CountAsync());
        Assert.Equal(4, await f.Db.ChatDispatches.CountAsync());
        await f.Erase(); // post-commit retry is an empty safe purge while authority remains current.
    }

    [Theory]
    [InlineData("missing")]
    [InlineData("inactive")]
    [InlineData("mismatch")]
    [InlineData("by-id")]
    [InlineData("subject")]
    [InlineData("attempt")]
    [InlineData("authority")]
    public async Task Mapping_and_authority_failures_have_no_destructive_effect(string fault)
    {
        await using var f = await AccountChatFixture.Sqlite();
        await f.Seed("middle", "peer");
        var scope = f.Scope;
        if (fault == "missing") f.Apps.Descriptor = null;
        if (fault == "inactive") f.Apps.Descriptor = f.Apps.Descriptor! with { IsActive = false };
        if (fault == "mismatch") f.Apps.Descriptor = f.Apps.Descriptor! with { ClientKey = "other" };
        if (fault == "by-id") f.Apps.ById = f.Apps.Descriptor! with { ClientKey = "other" };
        if (fault == "subject") scope = new(scope.Identity with { SubjectId = " middle " }, [], scope.Attempt);
        if (fault == "attempt") scope = new(scope.Identity, []);
        if (fault == "authority") f.Authority.Allowed = false;
        var aborted = 0;
        f.Connections.Add("target", f.Actor.Current, new(), new((_, _) => Task.FromResult(true)), () => aborted++);
        await Assert.ThrowsAnyAsync<Exception>(() => f.Handler().DeleteAsync(scope, default));
        Assert.Equal(0, f.Storage.DeleteCalls); Assert.Equal(0, aborted);
        Assert.Equal(1, await f.Db.ChatConversations.CountAsync());
    }

    [Fact]
    public async Task Non_nqrb_scope_never_resolves_mapping_or_authority()
    {
        await using var f = await AccountChatFixture.Sqlite();
        f.Apps.Throw = true; f.Authority.Allowed = false;
        await f.Handler().DeleteAsync(new(f.Scope.Identity with { ApplicationKey = BotGlobalApplications.FamilyGames }, []), default);
        Assert.Equal(0, f.Authority.Calls); Assert.Equal(0, f.Storage.DeleteCalls);
    }

    [Theory]
    [InlineData("shared-key")]
    [InlineData("unsafe-key")]
    [InlineData("reply")]
    [InlineData("voice-reference")]
    public async Task All_reference_anomalies_fail_before_first_blob_or_socket_deletion(string kind)
    {
        await using var f = await AccountChatFixture.Sqlite();
        var target = await f.Seed("middle", "peer");
        var other = await f.Seed("other", "peer", kind == "shared-key" ? Guid.NewGuid() : null);
        var targetVoice = await f.Db.ChatVoiceTransfers.SingleAsync(x => x.ConversationId == target);
        if (kind == "shared-key")
            await f.Db.ChatVoiceTransfers.Where(x => x.ConversationId == other).ExecuteUpdateAsync(x => x.SetProperty(v => v.FileKey, targetVoice.FileKey));
        if (kind == "unsafe-key")
            await f.Db.ChatVoiceTransfers.Where(x => x.Id == targetVoice.Id).ExecuteUpdateAsync(x => x.SetProperty(v => v.FileKey, "../unsafe.m4a"));
        if (kind == "reply")
        {
            var message = await f.Db.ChatMessages.FirstAsync(x => x.ConversationId == target);
            await f.Db.ChatMessages.Where(x => x.ConversationId == other).ExecuteUpdateAsync(x => x.SetProperty(v => v.ReplyToMessageId, message.Id));
        }
        if (kind == "voice-reference")
            await f.Db.ChatMessages.Where(x => x.ConversationId == other).ExecuteUpdateAsync(x => x.SetProperty(v => v.VoiceTransferId, targetVoice.Id));
        await Assert.ThrowsAsync<InvalidOperationException>(() => f.Erase());
        Assert.Equal(0, f.Storage.DeleteCalls); Assert.Equal(2, await f.Db.ChatConversations.CountAsync());
    }

    [Fact]
    public async Task Partial_file_failure_cancellation_and_restart_preserve_references_until_retry_success()
    {
        await using var f = await AccountChatFixture.Sqlite();
        await f.Seed("middle", "alpha"); await f.Seed("middle", "zulu");
        f.Storage.FailOnCall = 2;
        await Assert.ThrowsAsync<IOException>(() => f.Erase());
        Assert.Single(f.Storage.Files);
        Assert.Equal(2, await f.Db.ChatVoiceTransfers.CountAsync());
        using var cancelled = new CancellationTokenSource(); cancelled.Cancel();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => f.Erase(cancelled.Token));
        Assert.Equal(2, await f.Db.ChatVoiceTransfers.CountAsync());
        f.Storage.FailOnCall = null;
        await using var restarted = new CommunicationDbContext(f.Options);
        await f.Eraser(restarted).EraseAsync(f.Application, f.Scope, default);
        Assert.Empty(f.Storage.Files); Assert.Equal(0, await f.Db.ChatConversations.CountAsync());
    }

    [Fact]
    public void Subject_lock_keys_are_stable_case_sensitive_and_application_scoped()
    {
        var app = Guid.Parse("ebf164df-129a-4d68-9799-8db4e63e3623");
        Assert.Equal(ChatAccountOperationGate.LockKey(app, "subject"), ChatAccountOperationGate.LockKey(app, "subject"));
        Assert.NotEqual(ChatAccountOperationGate.LockKey(app, "subject"), ChatAccountOperationGate.LockKey(app, "Subject"));
        Assert.NotEqual(ChatAccountOperationGate.LockKey(app, "subject"), ChatAccountOperationGate.LockKey(Guid.NewGuid(), "subject"));
        Assert.Throws<InvalidOperationException>(() => ChatAccountOperationGate.LockKey(app, " subject "));
    }
}

// Synthetic adapters shared by local SQLite and real PostgreSQL schedule tests. Production gate
// never has an implicit SQLite fallback: only this explicitly injected test adapter bypasses it.
internal sealed class AccountChatFixture : IAsyncDisposable
{
    public required DbContextOptions<CommunicationDbContext> Options { get; init; }
    public required CommunicationDbContext Db { get; init; }
    public SqliteConnection? SqliteConnection { get; init; }
    public Guid AppId { get; init; } = Guid.NewGuid();
    private readonly HashSet<Guid> seededApplications = [];
    public ChatApplication Application => new(AppId, BotGlobalApplications.Nqrb);
    public AccountClock Clock { get; } = new();
    public AccountDirectory Directory { get; } = new();
    public AccountVoiceStorage Storage { get; } = new();
    public AccountAuthority Authority { get; } = new();
    public AccountRoutes Routes { get; } = new();
    public AccountPush Push { get; } = new();
    public ChatConnectionRegistry Connections { get; } = new();
    public AccountActor Actor { get; private set; } = null!;
    public AccountApplications Apps { get; private set; } = null!;
    public ApplicationAccountDeletionScope Scope { get; private set; } = null!;
    public IChatAccountOperationGate? TestGate { get; set; }
    public IChatAccountOperationGate Gate(CommunicationDbContext? db = null) => TestGate ?? new ChatAccountOperationGate(db ?? Db);
    public ChatPolicyRegistry Registry => new([Directory], [new AccountPolicy()], Apps);
    public void Initialize()
    {
        Actor = new(new(Application, "middle", ChatActorMechanism.ApplicationSession));
        Apps = new(AppId);
        Scope = new(new(Guid.NewGuid(), Guid.NewGuid(), "middle", BotGlobalApplications.Nqrb), [], new(Guid.NewGuid(), Guid.NewGuid()));
    }
    public static async Task<AccountChatFixture> Sqlite()
    {
        var connection = new SqliteConnection("Data Source=:memory:"); await connection.OpenAsync();
        var options = new DbContextOptionsBuilder<CommunicationDbContext>().UseSqlite(connection)
            .ReplaceService<IModelCustomizer, SqliteChatModelCustomizer>().Options;
        var db = new CommunicationDbContext(options); await db.Database.EnsureCreatedAsync();
        var fixture = new AccountChatFixture { Options = options, Db = db, SqliteConnection = connection, TestGate = new AccountNoopGate() };
        fixture.Initialize(); return fixture;
    }
    public ChatEngine Engine(CommunicationDbContext? db = null, IChatAccountOperationGate? gate = null, HttpContext? request = null) => new(db ?? Db,
        new AccountHttp { HttpContext = request ?? Request() }, Actor, Registry, Storage, Routes,
        Microsoft.Extensions.Options.Options.Create(new ChatVoiceOptions()), Clock, operationGate: gate ?? Gate(db));
    public DefaultHttpContext Request()
    {
        var request = new DefaultHttpContext();
        request.User = new ClaimsPrincipal(new ClaimsIdentity(new[] {
            new Claim(ClaimTypes.NameIdentifier, Actor.Current.SubjectId),
            new Claim(ApplicationIdentityDefaults.ApplicationKeyClaim, BotGlobalApplications.Nqrb),
            new Claim(ApplicationIdentityDefaults.MembershipIdClaim, Directory.Reference(Actor.Current.SubjectId))
        }, ApplicationIdentityDefaults.Scheme));
        return request;
    }
    public NqrbChatAccountDataEraser Eraser(CommunicationDbContext? db = null, IApplicationAccountDeletionAuthorityReader? authority = null,
        IChatAccountOperationGate? gate = null) => new(db ?? Db, gate ?? Gate(db), authority ?? Authority, Storage, Connections);
    public NqrbChatAccountDeletionHandler Handler() => new(Apps, Apps, Eraser());
    public Task Erase(CancellationToken token = default) => Eraser().EraseAsync(Application, Scope, token);
    public ChatDispatchProcessor Dispatcher(CommunicationDbContext db, IChatAccountOperationGate? gate = null) => new(db, Registry,
        Routes, Routes, Push, Connections, new AccountHub(), new ServiceCollection().BuildServiceProvider(), Clock, gate ?? Gate(db));
    public async Task<Guid> Seed(string first, string second, Guid? appId = null)
    {
        var app = appId ?? AppId; seededApplications.Add(app); var conversation = new ChatConversation(app, first, second, Clock.Now);
        var text = new ChatMessage(app, conversation.Id, conversation.AllocateSequence(Clock.Now), first, Guid.NewGuid().ToString(),
            ChatMessageKind.Text, ChatMessage.FingerprintText("synthetic"), Clock.Now, "synthetic");
        var key = Guid.NewGuid().ToString("N") + ".m4a"; Storage.Files[key] = [1, 2, 3];
        var transfer = new ChatVoiceTransfer(Guid.NewGuid(), app, conversation.Id, second, first, key, new string('a', 64), 3, 1000, Clock.Now, Clock.Now.AddDays(7));
        var voice = new ChatMessage(app, conversation.Id, conversation.AllocateSequence(Clock.Now), second, Guid.NewGuid().ToString(),
            ChatMessageKind.Voice, new string('a',64), Clock.Now, voiceTransferId: transfer.Id,
            replyToMessageId: text.Id, replyToSenderSubjectId: first, replyToKind: ChatMessageKind.Text, replyToText: "snapshot");
        transfer.AttachMessage(voice.Id);
        var dispatch = new ChatDispatch(app, text.Id, second, Clock.Now); dispatch.Delivered();
        Db.ChatConversations.Add(conversation); Db.ChatMessages.AddRange(text, voice); Db.ChatVoiceTransfers.Add(transfer);
        Db.ChatDispatches.AddRange(dispatch, new(app, voice.Id, first, Clock.Now));
        Db.ChatReceipts.Add(new(app, conversation.Id, first, 1, Clock.Now));
        await Db.SaveChangesAsync(); Db.ChangeTracker.Clear(); return conversation.Id;
    }
    public async ValueTask DisposeAsync()
    {
        if (SqliteConnection is null)
        {
            var applications = seededApplications.Append(AppId).ToArray();
            await Db.ChatDispatches.Where(x => applications.Contains(x.ApplicationId)).ExecuteUpdateAsync(x => x.SetProperty(d => d.State, ChatDispatchState.Terminal));
        }
        await Db.DisposeAsync(); if (SqliteConnection is not null) await SqliteConnection.DisposeAsync();
    }
}
internal sealed class AccountNoopGate : IChatAccountOperationGate
{
    public Task<IAsyncDisposable> AcquireAsync(ChatApplication app, IEnumerable<string> subjects, CancellationToken token)
    { token.ThrowIfCancellationRequested(); return Task.FromResult(ChatAccountOperationLease.None); }
}
internal sealed class AccountClock : TimeProvider
{
    public DateTimeOffset Now = DateTimeOffset.UtcNow;
    public override DateTimeOffset GetUtcNow() => Now;
}
internal sealed class AccountAuthority : IApplicationAccountDeletionAuthorityReader
{
    public bool Allowed = true; public int Calls;
    public Task<bool> IsCurrentPendingAsync(ApplicationAccountDeletionIdentity identity, ApplicationAccountDeletionAttempt attempt, CancellationToken token)
    { Calls++; return Task.FromResult(Allowed); }
}
internal sealed class AccountActor(ChatActor actor) : IChatActorResolver
{
    public ChatActor Current = actor;
    public Task<ChatActor?> ResolveAsync(ClaimsPrincipal principal, CancellationToken token) => Task.FromResult<ChatActor?>(Current);
}
internal sealed class AccountHttp : IHttpContextAccessor { public HttpContext? HttpContext { get; set; } }
internal sealed class AccountDirectory : IChatParticipantDirectory
{
    public ConcurrentDictionary<string, byte> Inactive { get; } = new();
    public ConcurrentDictionary<string, string> References { get; } = new();
    public string Reference(string subject) => References.GetOrAdd(subject, _ => Guid.NewGuid().ToString("D"));
    public string ApplicationKey => BotGlobalApplications.Nqrb;
    public Task<ChatParticipant?> FindBySubjectAsync(ChatApplication app, string subject, CancellationToken token) =>
        Task.FromResult<ChatParticipant?>(Inactive.ContainsKey(subject) ? null : new(subject, Reference(subject), "Synthetic"));
    public Task<ChatParticipant?> FindByReferenceAsync(ChatApplication app, string reference, CancellationToken token) => FindBySubjectAsync(app, References.FirstOrDefault(x => x.Value == reference).Key ?? reference, token);
}
internal sealed class AccountPolicy : IChatAccessPolicy
{
    public string ApplicationKey => BotGlobalApplications.Nqrb;
    public Task<bool> CanStartDirectConversationAsync(ChatActor actor, ChatParticipant first, ChatParticipant second, CancellationToken token) => Task.FromResult(true);
    public Task<bool> IsBidirectionallyBlockedAsync(ChatApplication app, ChatParticipant first, ChatParticipant second, CancellationToken token) => Task.FromResult(false);
}
internal sealed class AccountApplications(Guid app) : IPlatformClientApplicationResolver, IPlatformClientDescriptorReader
{
    public PlatformClientDescriptor? Descriptor = new(app, BotGlobalApplications.Nqrb, "Synthetic", true);
    public bool Throw;
    public PlatformClientDescriptor? ById;
    public Task<PlatformClientDescriptor?> FindByClientKeyAsync(string key, CancellationToken token) => Throw ? throw new InvalidOperationException() : Task.FromResult(Descriptor);
    public Task<PlatformClientDescriptor?> FindAsync(Guid id, CancellationToken token) => ById is not null ? Task.FromResult<PlatformClientDescriptor?>(ById) : FindByClientKeyAsync("", token);
}
internal sealed class AccountVoiceStorage : IChatVoiceStorage
{
    public ConcurrentDictionary<string, byte[]> Files { get; } = new();
    public int DeleteCalls; public int OpenCalls; public int? FailOnCall; public Action? BeforeDelete; public Func<Task>? BeforePublish;
    public async Task<ChatVoiceUpload> PublishAsync(Stream input, string contentType, CancellationToken token)
    {
        if (BeforePublish is not null) await BeforePublish();
        using var buffer = new MemoryStream(); await input.CopyToAsync(buffer, token);
        var bytes = buffer.ToArray(); var key = Guid.NewGuid().ToString("N") + ".m4a"; Files[key] = bytes;
        return new(key, Convert.ToHexString(SHA256.HashData(bytes)).ToLowerInvariant(), bytes.Length, 1000);
    }
    public Stream OpenRead(string key) { Interlocked.Increment(ref OpenCalls); return Files.TryGetValue(key, out var bytes) ? new MemoryStream(bytes) : throw new FileNotFoundException(); }
    public bool Delete(string key) { BeforeDelete?.Invoke(); if (Interlocked.Increment(ref DeleteCalls) == FailOnCall) return false; Files.TryRemove(key, out _); return true; }
    public IReadOnlyCollection<string> EnumerateFileKeys() => Files.Keys.ToArray();
    public DateTimeOffset? LastWriteTimeUtc(string key) => DateTimeOffset.UtcNow;
}
internal sealed class AccountRoutes : IMobileRecipientResolver, IMobilePushDestinationResolver
{
    public Guid Device = Guid.NewGuid(); public Func<Task>? BeforeDestination; public bool Active = true;
    public Task<IReadOnlyList<MobileRecipientDevice>> ResolveActiveDevicesAsync(NotificationApplicationContext app, string subject, CancellationToken token) =>
        Task.FromResult<IReadOnlyList<MobileRecipientDevice>>(Active ? [new(Device, "synthetic", "android", null)] : []);
    public async Task<MobilePushDestination?> ResolveActiveAsync(NotificationApplicationContext app, Guid id, string provider, CancellationToken token)
    { if (BeforeDestination is not null) await BeforeDestination(); return new(id, provider, "synthetic-no-network"); }
}
internal sealed class AccountPush : IApplicationPushNotificationDispatcher
{
    public int Calls; public Func<Task>? BeforeReturn;
    public async Task<ApplicationPushDispatchResult> DispatchAsync(ApplicationPushMessage message, CancellationToken token)
    { Interlocked.Increment(ref Calls); if (BeforeReturn is not null) await BeforeReturn(); return new(ApplicationPushDispatchKind.Accepted); }
}
internal sealed class AccountHub : IHubContext<ChatHub>
{
    public IHubClients Clients => throw new InvalidOperationException("No unregistered socket sends allowed");
    public IGroupManager Groups => throw new InvalidOperationException();
}
