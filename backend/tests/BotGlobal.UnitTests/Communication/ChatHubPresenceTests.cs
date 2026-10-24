using System.Security.Claims;
using BotGlobal.Communication.Application.Chat;
using BotGlobal.Communication.Domain.Chat;
using BotGlobal.Communication.Hubs;
using BotGlobal.Communication.Infrastructure.Persistence;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Notifications;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Connections.Features;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.AspNetCore.SignalR;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.Extensions.DependencyInjection;

namespace BotGlobal.UnitTests.Communication;

public sealed class ChatHubPresenceTests
{
    private const string ApplicationKey = "test-app";

    [Theory]
    [InlineData(ChatActorMechanism.ApplicationSession, ChatPresenceStates.Typing)]
    [InlineData(ChatActorMechanism.ApplicationSession, ChatPresenceStates.Recording)]
    [InlineData(ChatActorMechanism.ApplicationSession, ChatPresenceStates.Idle)]
    [InlineData(ChatActorMechanism.PairedDevice, ChatPresenceStates.Typing)]
    public async Task RevokedOrReplacedConnectedSenderCannotPublishPresence(
        ChatActorMechanism mechanism,
        string state)
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var applicationSessionValid = true;
        var currentDeviceCredential = Guid.NewGuid();
        var capturedDeviceCredential = currentDeviceCredential;
        var sender = await fixture.ConnectSenderAsync(mechanism, (_, _) => Task.FromResult(
            mechanism == ChatActorMechanism.ApplicationSession
                ? applicationSessionValid
                : currentDeviceCredential == capturedDeviceCredential));

        applicationSessionValid = false;
        currentDeviceCredential = Guid.NewGuid();

        await Assert.ThrowsAsync<HubException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, state)));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, state)));

        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(1, sender.Context.AbortCount);
    }

    [Theory]
    [InlineData(ChatActorMechanism.ApplicationSession, ChatPresenceStates.Typing)]
    [InlineData(ChatActorMechanism.PairedDevice, ChatPresenceStates.Idle)]
    public async Task ActiveSenderPublishesExactlyOneScopedPresenceEvent(
        ChatActorMechanism mechanism,
        string state)
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var sender = await fixture.ConnectSenderAsync(mechanism, ValidCredential);

        await sender.Hub.SetChatPresence(new ChatPresenceRequest(fixture.ConversationId, state));

        var sent = Assert.Single(fixture.Clients.Sent);
        Assert.Equal(Fixture.RecipientConnectionId, sent.ConnectionId);
        Assert.Equal(ChatContract.PresenceEvent, sent.Method);
        var presence = Assert.IsType<ChatPresenceChangedEvent>(Assert.Single(sent.Arguments));
        Assert.Equal(fixture.ApplicationId, presence.ApplicationId);
        Assert.Equal(fixture.ConversationId, presence.ConversationId);
        Assert.Equal(Fixture.SenderSubject, presence.SubjectId);
        Assert.Equal(state, presence.State);
        Assert.Equal(fixture.Clock.Now, presence.ChangedAtUtc);
        Assert.Equal(state == ChatPresenceStates.Idle ? fixture.Clock.Now : fixture.Clock.Now.AddSeconds(8),
            presence.ExpiresAtUtc);
        Assert.Equal(0, sender.Context.AbortCount);
    }

    [Fact]
    public async Task ThrowingSenderValidatorFailsClosedAndAbortsOnlyCurrentRegistration()
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession,
            (_, _) => throw new InvalidOperationException("Synthetic validator failure."));

        await Assert.ThrowsAsync<HubException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing)));

        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(1, sender.Context.AbortCount);
    }

    [Fact]
    public async Task MissingRegistrationRejectsWithoutRecipientDelivery()
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, ValidCredential);
        await sender.Hub.OnDisconnectedAsync(null);

        await Assert.ThrowsAsync<HubException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Recording)));

        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, sender.Context.AbortCount);
    }

    [Fact]
    public async Task ActorInstallationMismatchFailsClosed()
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.PairedDevice, ValidCredential);
        fixture.Actors.Register(sender.Context.User,
            sender.Actor with { InstallationId = Guid.NewGuid() });

        await Assert.ThrowsAsync<HubException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing)));

        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(1, sender.Context.AbortCount);
    }

    [Fact]
    public async Task CancellationBeforeInvocationPropagatesWithoutInvalidatingSender()
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, ValidCredential);
        sender.Context.Cancel();

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing)));

        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, sender.Context.AbortCount);
        fixture.AssertRegistrationCurrent(sender);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task CancellationDuringValidatorThatIgnoresTokenStillPropagates(bool validationResult)
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var entered = NewSignal();
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, async (_, _) =>
        {
            entered.TrySetResult();
            return await release.Task;
        });

        var invocation = sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));
        await entered.Task;
        sender.Context.Cancel();
        release.TrySetResult(validationResult);

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => invocation);
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, sender.Context.AbortCount);
        fixture.AssertRegistrationCurrent(sender);
    }

    [Fact]
    public async Task CancellationDuringThrowingSenderValidatorDoesNotInvalidateSender()
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var entered = NewSignal();
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, async (_, _) =>
        {
            entered.TrySetResult();
            return await release.Task;
        });

        var invocation = sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));
        await entered.Task;
        sender.Context.Cancel();
        release.TrySetException(new InvalidOperationException("Synthetic validator failure after cancellation."));

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => invocation);
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, sender.Context.AbortCount);
        fixture.AssertRegistrationCurrent(sender);
    }

    [Fact]
    public async Task CancellationDuringThrowingRecipientValidatorDoesNotInvalidateEitherRegistration()
    {
        await using var fixture = await Fixture.CreateAsync();
        var entered = NewSignal();
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var recipient = await fixture.ConnectRecipientAsync(async (_, _) =>
        {
            entered.TrySetResult();
            return await release.Task;
        });
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, ValidCredential);

        var invocation = sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));
        await entered.Task;
        sender.Context.Cancel();
        release.TrySetException(new InvalidOperationException("Synthetic recipient failure after cancellation."));

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => invocation);
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, sender.Context.AbortCount);
        Assert.Equal(0, recipient.Context.AbortCount);
        fixture.AssertRegistrationCurrent(sender);
        fixture.AssertRegistrationCurrent(recipient);
    }

    [Fact]
    public async Task MissingHandshakeCredentialAbortsWithoutRegistrationOrDelivery()
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();

        var sender = await fixture.ConnectSenderWithoutCredentialAsync(
            ChatActorMechanism.ApplicationSession);

        Assert.Equal(1, sender.Context.AbortCount);
        Assert.Empty(sender.Context.Items);
        Assert.Empty(fixture.Clients.Sent);
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing)));
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(1, sender.Context.AbortCount);
    }

    [Theory]
    [InlineData(ChatActorMechanism.ApplicationSession)]
    [InlineData(ChatActorMechanism.PairedDevice)]
    public async Task ExpiredCapturedCredentialRejectsWithUnchangedActorClaims(ChatActorMechanism mechanism)
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var expiresAt = fixture.Clock.Now.AddSeconds(1);
        var sender = await fixture.ConnectSenderAsync(mechanism,
            (_, _) => Task.FromResult(fixture.Clock.Now < expiresAt));
        fixture.Clock.Advance(TimeSpan.FromSeconds(2));

        await Assert.ThrowsAsync<HubException>(() => sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Recording)));

        Assert.Equal(sender.Actor,
            await fixture.Actors.ResolveAsync(sender.Context.User, CancellationToken.None));
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(1, sender.Context.AbortCount);
    }

    [Fact]
    public async Task RevokedRecipientIsInvalidatedWithoutInvalidatingValidSender()
    {
        await using var fixture = await Fixture.CreateAsync();
        var recipientValid = true;
        var recipient = await fixture.ConnectRecipientAsync((_, _) => Task.FromResult(recipientValid));
        var sender = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, ValidCredential);
        recipientValid = false;

        await sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));

        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(1, recipient.Context.AbortCount);
        Assert.Equal(0, sender.Context.AbortCount);
        fixture.AssertRegistrationCurrent(sender);

        var replacement = await fixture.ConnectRecipientAsync();
        await sender.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Recording));

        var sent = Assert.Single(fixture.Clients.Sent);
        Assert.Equal(Fixture.RecipientConnectionId, sent.ConnectionId);
        Assert.Equal(ChatContract.PresenceEvent, sent.Method);
        Assert.Equal(0, replacement.Context.AbortCount);
        Assert.Equal(0, sender.Context.AbortCount);
        fixture.AssertRegistrationCurrent(sender);
        fixture.AssertRegistrationCurrent(replacement);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task StaleValidatorCannotAbortOrRemoveReplacement(bool staleValidationResult)
    {
        await using var fixture = await Fixture.CreateAsync();
        await fixture.ConnectRecipientAsync();
        var entered = NewSignal();
        var release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var stale = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, async (_, _) =>
        {
            entered.TrySetResult();
            return await release.Task;
        });

        var staleInvocation = stale.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));
        await entered.Task;
        var replacement = await fixture.ConnectSenderAsync(
            ChatActorMechanism.ApplicationSession, ValidCredential, Fixture.SenderConnectionId);
        release.TrySetResult(staleValidationResult);

        await Assert.ThrowsAsync<HubException>(() => staleInvocation);
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, stale.Context.AbortCount);
        Assert.Equal(0, replacement.Context.AbortCount);

        await stale.Hub.OnDisconnectedAsync(null);
        await replacement.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Recording));
        Assert.Single(fixture.Clients.Sent);
        Assert.Equal(0, replacement.Context.AbortCount);
    }

    [Fact]
    public async Task ReplacementDuringRecipientValidationCannotPublishFromStaleSender()
    {
        await using var fixture = await Fixture.CreateAsync();
        var recipientEntered = NewSignal();
        var recipientRelease = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        await fixture.ConnectRecipientAsync(async (_, _) =>
        {
            recipientEntered.TrySetResult();
            return await recipientRelease.Task;
        });
        var stale = await fixture.ConnectSenderAsync(ChatActorMechanism.ApplicationSession, ValidCredential);

        var staleInvocation = stale.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));
        await recipientEntered.Task;
        var replacement = await fixture.ConnectSenderAsync(
            ChatActorMechanism.ApplicationSession, ValidCredential, Fixture.SenderConnectionId);
        recipientRelease.TrySetResult(true);

        await Assert.ThrowsAsync<HubException>(() => staleInvocation);
        Assert.Empty(fixture.Clients.Sent);
        Assert.Equal(0, replacement.Context.AbortCount);

        await replacement.Hub.SetChatPresence(
            new ChatPresenceRequest(fixture.ConversationId, ChatPresenceStates.Typing));
        Assert.Single(fixture.Clients.Sent);
    }

    private static Task<bool> ValidCredential(IServiceProvider _, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        return Task.FromResult(true);
    }

    private static TaskCompletionSource NewSignal() =>
        new(TaskCreationOptions.RunContinuationsAsynchronously);

    private sealed class Fixture : IAsyncDisposable
    {
        public const string SenderSubject = "staff:sender";
        public const string RecipientSubject = "staff:recipient";
        public const string SenderConnectionId = "sender-connection";
        public const string RecipientConnectionId = "recipient-connection";
        private readonly SqliteConnection _connection;
        private readonly ServiceProvider _services;
        private readonly ChatConnectionRegistry _connections = new();
        private readonly ChatPolicyRegistry _policies;
        private readonly CommunicationDbContext _db;

        private Fixture(SqliteConnection connection, CommunicationDbContext db, ControlledActorResolver actors,
            ParticipantDirectory directory, RecordingClients clients, TestClock clock)
        {
            _connection = connection;
            _db = db;
            Actors = actors;
            Clients = clients;
            Clock = clock;
            _policies = new ChatPolicyRegistry([directory], [new AllowPolicy()], new Applications());
            _services = new ServiceCollection()
                .AddSingleton<IChatActorResolver>(Actors)
                .AddSingleton(_policies)
                .BuildServiceProvider();
        }

        public Guid ApplicationId { get; } = Guid.NewGuid();
        public Guid ConversationId { get; private set; }
        public ControlledActorResolver Actors { get; }
        public RecordingClients Clients { get; }
        public TestClock Clock { get; }

        public static async Task<Fixture> CreateAsync()
        {
            var connection = new SqliteConnection("Data Source=:memory:");
            await connection.OpenAsync();
            connection.CreateCollation("Latin1_General_100_BIN2", StringComparer.Ordinal.Compare);
            var options = new DbContextOptionsBuilder<CommunicationDbContext>()
                .UseSqlite(connection)
                .ReplaceService<IModelCustomizer, SqliteChatModelCustomizer>()
                .Options;
            var db = new CommunicationDbContext(options);
            await db.Database.EnsureCreatedAsync();
            var fixture = new Fixture(connection, db, new ControlledActorResolver(),
                new ParticipantDirectory(), new RecordingClients(), new TestClock());
            var conversation = new ChatConversation(
                fixture.ApplicationId, SenderSubject, RecipientSubject, fixture.Clock.Now);
            db.ChatConversations.Add(conversation);
            await db.SaveChangesAsync();
            db.ChangeTracker.Clear();
            fixture.ConversationId = conversation.Id;
            return fixture;
        }

        public Task<ConnectedHub> ConnectSenderAsync(
            ChatActorMechanism mechanism,
            Func<IServiceProvider, CancellationToken, Task<bool>> validate,
            string connectionId = SenderConnectionId) =>
            ConnectAsync(connectionId, SenderSubject, mechanism, validate);

        public Task<ConnectedHub> ConnectSenderWithoutCredentialAsync(ChatActorMechanism mechanism) =>
            ConnectAsync(SenderConnectionId, SenderSubject, mechanism, null);

        public Task<ConnectedHub> ConnectRecipientAsync(
            Func<IServiceProvider, CancellationToken, Task<bool>>? validate = null) =>
            ConnectAsync(RecipientConnectionId, RecipientSubject, ChatActorMechanism.ApplicationSession,
                validate ?? ValidCredential);

        private async Task<ConnectedHub> ConnectAsync(
            string connectionId,
            string subject,
            ChatActorMechanism mechanism,
            Func<IServiceProvider, CancellationToken, Task<bool>>? validate)
        {
            var actor = new ChatActor(new ChatApplication(ApplicationId, ChatHubPresenceTests.ApplicationKey), subject, mechanism,
                mechanism == ChatActorMechanism.PairedDevice ? Guid.NewGuid() : null);
            var principal = new ClaimsPrincipal(new ClaimsIdentity(
                [new Claim(ClaimTypes.NameIdentifier, subject)], "synthetic"));
            Actors.Register(principal, actor);
            var httpContext = new DefaultHttpContext();
            if (validate is not null)
                httpContext.Items[ChatConnectionCredential.Key(mechanism)] = new ChatConnectionCredential(validate);
            var context = new TestHubCallerContext(connectionId, principal, httpContext);
            var hub = new ChatHub(Actors, _policies, _connections, _db, Clock, _services)
            {
                Context = context,
                Clients = Clients,
                Groups = new NoopGroups()
            };
            await hub.OnConnectedAsync();
            return new ConnectedHub(hub, context, actor);
        }

        public void AssertRegistrationCurrent(ConnectedHub connection)
        {
            var registration = Assert.IsType<ChatConnectionRegistry.Registration>(
                Assert.Single(connection.Context.Items).Value);
            Assert.True(_connections.IsCurrent(connection.Context.ConnectionId, registration));
        }

        public async ValueTask DisposeAsync()
        {
            await _db.DisposeAsync();
            await _services.DisposeAsync();
            await _connection.DisposeAsync();
        }
    }

    private sealed record ConnectedHub(ChatHub Hub, TestHubCallerContext Context, ChatActor Actor);

    private sealed class ControlledActorResolver : IChatActorResolver
    {
        private readonly Dictionary<ClaimsPrincipal, ChatActor?> _actors = new(ReferenceEqualityComparer.Instance);
        private readonly object _sync = new();

        public void Register(ClaimsPrincipal principal, ChatActor? actor)
        {
            lock (_sync) _actors[principal] = actor;
        }

        public Task<ChatActor?> ResolveAsync(ClaimsPrincipal principal, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            lock (_sync) return Task.FromResult(_actors.GetValueOrDefault(principal));
        }
    }

    private sealed class ParticipantDirectory : IChatParticipantDirectory
    {
        public string ApplicationKey => ChatHubPresenceTests.ApplicationKey;

        public Task<ChatParticipant?> FindByReferenceAsync(
            ChatApplication application, string opaqueReference, CancellationToken cancellationToken) =>
            FindBySubjectAsync(application, opaqueReference, cancellationToken);

        public Task<ChatParticipant?> FindBySubjectAsync(
            ChatApplication application, string subjectId, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            var active = application.ApplicationKey == ChatHubPresenceTests.ApplicationKey &&
                subjectId is Fixture.SenderSubject or Fixture.RecipientSubject;
            return Task.FromResult(active ? new ChatParticipant(subjectId, subjectId, subjectId) : null);
        }
    }

    private sealed class AllowPolicy : IChatAccessPolicy
    {
        public string ApplicationKey => ChatHubPresenceTests.ApplicationKey;

        public Task<bool> CanStartDirectConversationAsync(ChatActor actor, ChatParticipant actorParticipant,
            ChatParticipant counterpart, CancellationToken cancellationToken)
        {
            cancellationToken.ThrowIfCancellationRequested();
            return Task.FromResult(true);
        }

        public Task<bool> IsBidirectionallyBlockedAsync(ChatApplication application, ChatParticipant first,
            ChatParticipant second, CancellationToken cancellationToken) => Task.FromResult(false);
    }

    private sealed class Applications : IPlatformClientDescriptorReader
    {
        public Task<PlatformClientDescriptor?> FindAsync(Guid applicationId, CancellationToken cancellationToken) =>
            Task.FromResult<PlatformClientDescriptor?>(null);
    }

    private sealed class TestClock : TimeProvider
    {
        public DateTimeOffset Now { get; private set; } = DateTimeOffset.Parse("2026-10-24T12:00:00Z");
        public override DateTimeOffset GetUtcNow() => Now;
        public void Advance(TimeSpan duration) => Now = Now.Add(duration);
    }

    private sealed class TestHubCallerContext : HubCallerContext
    {
        private readonly CancellationTokenSource _connectionAborted = new();
        private readonly FeatureCollection _features = new();

        public TestHubCallerContext(string connectionId, ClaimsPrincipal user, HttpContext httpContext)
        {
            ConnectionId = connectionId;
            User = user;
            _features.Set<IHttpContextFeature>(new TestHttpContextFeature(httpContext));
        }

        public int AbortCount { get; private set; }
        public override string ConnectionId { get; }
        public override string? UserIdentifier => null;
        public override ClaimsPrincipal User { get; }
        public override IDictionary<object, object?> Items { get; } = new Dictionary<object, object?>();
        public override IFeatureCollection Features => _features;
        public override CancellationToken ConnectionAborted => _connectionAborted.Token;

        public void Cancel() => _connectionAborted.Cancel();

        public override void Abort()
        {
            AbortCount++;
            _connectionAborted.Cancel();
        }
    }

    private sealed class TestHttpContextFeature(HttpContext context) : IHttpContextFeature
    {
        public HttpContext? HttpContext { get; set; } = context;
    }

    private sealed class RecordingClients : IHubCallerClients
    {
        public List<SentCall> Sent { get; } = [];
        public IClientProxy Caller => Client("caller");
        public IClientProxy Others => throw new NotSupportedException();
        public IClientProxy All => throw new NotSupportedException();
        public IClientProxy Client(string connectionId) => new RecordingClient(this, connectionId);
        public IClientProxy AllExcept(IReadOnlyList<string> excludedConnectionIds) => throw new NotSupportedException();
        public IClientProxy Clients(IReadOnlyList<string> connectionIds) => throw new NotSupportedException();
        public IClientProxy Group(string groupName) => throw new NotSupportedException();
        public IClientProxy GroupExcept(string groupName, IReadOnlyList<string> excludedConnectionIds) => throw new NotSupportedException();
        public IClientProxy Groups(IReadOnlyList<string> groupNames) => throw new NotSupportedException();
        public IClientProxy OthersInGroup(string groupName) => throw new NotSupportedException();
        public IClientProxy User(string userId) => throw new NotSupportedException();
        public IClientProxy Users(IReadOnlyList<string> userIds) => throw new NotSupportedException();

        private sealed class RecordingClient(RecordingClients owner, string connectionId) : IClientProxy
        {
            public Task SendCoreAsync(string method, object?[] args, CancellationToken cancellationToken = default)
            {
                cancellationToken.ThrowIfCancellationRequested();
                owner.Sent.Add(new SentCall(connectionId, method, args));
                return Task.CompletedTask;
            }
        }
    }

    private sealed record SentCall(string ConnectionId, string Method, object?[] Arguments);

    private sealed class NoopGroups : IGroupManager
    {
        public Task AddToGroupAsync(string connectionId, string groupName, CancellationToken cancellationToken = default) =>
            Task.CompletedTask;

        public Task RemoveFromGroupAsync(string connectionId, string groupName, CancellationToken cancellationToken = default) =>
            Task.CompletedTask;
    }
}
