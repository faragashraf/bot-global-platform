using System.Collections.Concurrent;
using System.Security.Claims;
using BotGlobal.Contracts.Communication;
using BotGlobal.Communication.Hubs;
using Microsoft.AspNetCore.SignalR;
using Microsoft.Extensions.DependencyInjection;

namespace BotGlobal.Communication.Application.Chat;

// No unvalidated subject group broadcasts. Each currently connected credential is
// checked through a fresh authoritative module service immediately before its hint.
public sealed class ChatConnectionRegistry
{
    public sealed class Registration
    {
        internal Registration(ChatActor actor, ClaimsPrincipal principal, ChatConnectionCredential credential, Action abort)
        {
            Actor = actor;
            Principal = principal;
            Credential = credential;
            Abort = abort;
        }

        internal ChatActor Actor { get; }
        internal ClaimsPrincipal Principal { get; }
        internal ChatConnectionCredential Credential { get; }
        internal Action Abort { get; }
    }

    private readonly ConcurrentDictionary<string, Registration> _connections = new();

    public Registration Add(string id, ChatActor actor, ClaimsPrincipal principal, ChatConnectionCredential credential, Action abort)
    {
        var registration = new Registration(actor, principal, credential, abort);
        _connections[id] = registration;
        return registration;
    }

    public void Remove(string id, Registration? registration)
    {
        if (registration is not null)
            TryRemove(id, registration);
    }

    public bool IsCurrent(string id, Registration? registration) =>
        registration is not null && _connections.TryGetValue(id, out var current) && ReferenceEquals(current, registration);

    public async Task<ChatActor?> ValidateSenderAsync(string id, Registration? registration,
        IServiceProvider services, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (!IsCurrent(id, registration)) return null;

        try
        {
            var valid = await registration!.Credential.ValidateAsync(services, token);
            token.ThrowIfCancellationRequested();
            if (!valid)
            {
                Invalidate(id, registration);
                return null;
            }

            if (!IsCurrent(id, registration)) return null;

            var actor = await services.GetRequiredService<IChatActorResolver>()
                .ResolveAsync(registration.Principal, token);
            token.ThrowIfCancellationRequested();
            if (actor != registration.Actor)
            {
                Invalidate(id, registration);
                return null;
            }

            return IsCurrent(id, registration) ? registration.Actor : null;
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            token.ThrowIfCancellationRequested();
            Invalidate(id, registration!);
            return null;
        }
    }

    public void Invalidate(ChatApplication application, string subject)
    {
        foreach (var (id, subscription) in _connections.ToArray())
        {
            if (subscription.Actor.Application != application ||
                !string.Equals(subscription.Actor.SubjectId, subject, StringComparison.Ordinal)) continue;
            Invalidate(id, subscription);
        }
    }

    public async Task SendAsync(ChatMessageHint hint, string subject, IServiceProvider services, IHubContext<ChatHub> hub, CancellationToken token)
    {
        foreach (var (id, subscription) in _connections.ToArray())
        {
            if (subscription.Actor.Application.ApplicationId != hint.ApplicationId || subscription.Actor.SubjectId != subject) continue;
            if (await ValidateRecipientAsync(id, subscription, subject, services, token) &&
                IsCurrent(id, subscription))
                await hub.Clients.Client(id).SendAsync(ChatContract.MessageEvent, hint, token);
        }
    }

    public async Task SendPresenceAsync(ChatPresenceChangedEvent hint, string subject, IServiceProvider services,
        Func<string, IClientProxy> client, CancellationToken token)
    {
        await SendPresenceCoreAsync(hint, subject, services, client, null, null, token);
    }

    public Task<bool> SendPresenceAsync(ChatPresenceChangedEvent hint, string subject, IServiceProvider services,
        Func<string, IClientProxy> client, string senderConnectionId, Registration senderRegistration,
        CancellationToken token) =>
        SendPresenceCoreAsync(hint, subject, services, client, senderConnectionId, senderRegistration, token);

    private async Task<bool> SendPresenceCoreAsync(ChatPresenceChangedEvent hint, string subject, IServiceProvider services,
        Func<string, IClientProxy> client, string? senderConnectionId, Registration? senderRegistration,
        CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (!IsSenderCurrent(senderConnectionId, senderRegistration)) return false;

        foreach (var (id, subscription) in _connections.ToArray())
        {
            if (subscription.Actor.Application.ApplicationId != hint.ApplicationId || subscription.Actor.SubjectId != subject) continue;
            if (!IsSenderCurrent(senderConnectionId, senderRegistration)) return false;
            if (!await ValidateRecipientAsync(id, subscription, subject, services, token)) continue;
            token.ThrowIfCancellationRequested();
            if (!IsCurrent(id, subscription)) continue;
            if (!IsSenderCurrent(senderConnectionId, senderRegistration)) return false;
            await client(id).SendAsync(ChatContract.PresenceEvent, hint, token);
        }

        token.ThrowIfCancellationRequested();
        return IsSenderCurrent(senderConnectionId, senderRegistration);
    }

    private async Task<bool> ValidateRecipientAsync(string id, Registration registration, string subject,
        IServiceProvider services, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        if (!IsCurrent(id, registration)) return false;

        try
        {
            var valid = await registration.Credential.ValidateAsync(services, token);
            token.ThrowIfCancellationRequested();
            if (!valid)
            {
                Invalidate(id, registration);
                return false;
            }

            if (!IsCurrent(id, registration)) return false;
            valid = await services.GetRequiredService<IChatActorResolver>()
                .ResolveAsync(registration.Principal, token) == registration.Actor;
            token.ThrowIfCancellationRequested();
            if (!valid)
            {
                Invalidate(id, registration);
                return false;
            }

            if (!IsCurrent(id, registration)) return false;
            var adapters = services.GetRequiredService<ChatPolicyRegistry>()
                .Resolve(registration.Actor.Application.ApplicationKey);
            valid = adapters is not null && await adapters.Value.Directory
                .FindBySubjectAsync(registration.Actor.Application, subject, token) is not null;
            token.ThrowIfCancellationRequested();
            if (!valid)
            {
                Invalidate(id, registration);
                return false;
            }

            return IsCurrent(id, registration);
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            token.ThrowIfCancellationRequested();
            Invalidate(id, registration);
            return false;
        }
    }

    private bool IsSenderCurrent(string? id, Registration? registration) =>
        registration is null || id is not null && IsCurrent(id, registration);

    private bool TryRemove(string id, Registration registration) =>
        ((ICollection<KeyValuePair<string, Registration>>)_connections)
            .Remove(new KeyValuePair<string, Registration>(id, registration));

    private void Invalidate(string id, Registration registration)
    {
        if (!TryRemove(id, registration)) return;
        registration.Abort();
    }
}
