using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;
using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Mobile;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;

namespace BotGlobal.Communication.Application.MobileNotifications.Voip;

internal enum NqrbApnsOutcome
{
    Accepted, BadRequest, Authentication, InvalidToken, Throttled, ProviderFailure,
    Timeout, NetworkFailure, Malformed, Redirect, WrongHttpVersion, Unavailable
}
internal sealed record NqrbApnsResult(NqrbApnsOutcome Outcome, bool Invalidate = false,
    DateTimeOffset? InvalidatedAtUtc = null);

// Provider-only boundary: neither HttpClient nor HttpMessageInvoker.SendAsync may see
// this request. Both publish standard HTTP telemetry containing the token-bearing URI.
// .NET 10 omits its socket DiagnosticsHandler when ActivityHeadersPropagator is null.
internal sealed class NqrbApnsTransport : IDisposable
{
    private readonly ProviderForwarder forwarder;
    private sealed class ProviderForwarder(HttpMessageHandler terminal) : DelegatingHandler(terminal)
    {
        internal Task<HttpResponseMessage> ForwardAsync(HttpRequestMessage request, CancellationToken ct) =>
            base.SendAsync(request, ct);
    }
    private readonly SemaphoreSlim slots = new(8, 8);
    internal bool Available => slots.CurrentCount > 0;
    public NqrbApnsTransport() : this(CreateHandler()) { }
    internal NqrbApnsTransport(HttpMessageHandler handler) => forwarder = new(handler);
    internal Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct) =>
        forwarder.ForwardAsync(request, ct); // Headers-read; the caller owns bounded body consumption.
    internal static SocketsHttpHandler CreateHandler() => new()
    {
        AllowAutoRedirect = false, UseCookies = false, UseProxy = false,
        AutomaticDecompression = DecompressionMethods.None, MaxConnectionsPerServer = 8,
        PooledConnectionLifetime = TimeSpan.FromMinutes(10), ConnectTimeout = TimeSpan.FromSeconds(1),
        ActivityHeadersPropagator = null
    };
    internal bool TryEnter() => slots.Wait(0);
    internal void Exit() => slots.Release();
    public void Dispose() => forwarder.Dispose();
}

// Constructing this facade never constructs a signer, key, transport or optional store.
internal sealed class NqrbVoipDeliveryReadiness(IServiceProvider services,
    IOptions<NqrbApnsVoipOptions> options) : INqrbVoipDeliveryReadiness
{
    public bool IsReady(string deploymentProfile)
    {
        try
        {
            if (!options.Value.Valid || options.Value.DeploymentProfile != deploymentProfile) return false;
            return services.GetRequiredService<NqrbApnsVoipSender>().IsReady(deploymentProfile);
        }
        catch { return false; }
    }
}

internal sealed class NqrbApnsVoipSender(IOptions<NqrbApnsVoipOptions> options,
    INqrbApnsTokenSigner signer, NqrbApnsTransport transport, TimeProvider clock,
    NqrbVoipDispatchCapacity capacity) : INqrbVoipDeliveryReadiness
{
    public bool IsReady(string deploymentProfile) => IsConfiguredReady(deploymentProfile) && capacity.Available;
    internal bool IsConfiguredReady(string deploymentProfile) => options.Value.Valid &&
        options.Value.DeploymentProfile == deploymentProfile && signer.IsReady && transport.Available;

    internal string? Authorize(CancellationToken ct) => signer.GetToken(ct);

    internal async Task<NqrbApnsResult> SendAsync(IncomingCallNotification offer,
        NqrbVoipSendTarget target, string authorization, CancellationToken ct)
    {
        var o = options.Value;
        if (ct.IsCancellationRequested || !o.Valid || !signer.IsReady ||
            offer.ApplicationKey != BotGlobalApplications.Nqrb || offer.Kind != IncomingCallNotificationKind.Offered ||
            offer.CallId == Guid.Empty || offer.CallId != target.Claim.CallId ||
            target.Claim.RegistrationId == Guid.Empty || target.Claim.Generation <= 0 ||
            target.Claim.DeadlineUtc <= clock.GetUtcNow() || offer.ExpiresAtUtc <= clock.GetUtcNow() ||
            target.Environment != o.Environment || target.Topic != o.Topic ||
            target.Token.Length is < 32 or > 512 || target.Token.Length % 2 != 0 || !target.Token.All(Uri.IsHexDigit) ||
            !transport.TryEnter()) return new(NqrbApnsOutcome.Unavailable);

        // This task owns ONLY immutable request data and singleton transport; never a DbContext
        // or request scope. If a hostile/noncooperative handler ignores cancellation, its bounded
        // slot stays occupied until completion and its response/fault is observed and disposed.
        var pending = ExchangeAsync(offer, target, authorization, ct);
        try { return await pending.WaitAsync(ct); }
        catch (OperationCanceledException) { _ = ObserveAsync(pending); return new(NqrbApnsOutcome.Timeout); }
    }

    private async Task<NqrbApnsResult> ExchangeAsync(IncomingCallNotification offer,
        NqrbVoipSendTarget target, string authorization, CancellationToken ct)
    {
        try
        {
            var o = options.Value;
            using var request = new HttpRequestMessage(HttpMethod.Post,
                new Uri($"https://{o.Host}:443/3/device/{target.Token}"))
            { Version = HttpVersion.Version20, VersionPolicy = HttpVersionPolicy.RequestVersionExact };
            request.Headers.Authorization = new AuthenticationHeaderValue("bearer", authorization);
            request.Headers.Add("apns-push-type", "voip");
            request.Headers.Add("apns-topic", o.Topic);
            request.Headers.Add("apns-expiration", "0");
            request.Headers.Add("apns-priority", "10");
            request.Headers.Add("apns-id", offer.CallId.ToString("D"));
            request.Content = JsonContent.Create(new
            {
                aps = new { }, version = 1, callId = offer.CallId.ToString("D"),
                expiresAtUtc = offer.ExpiresAtUtc, registrationId = target.Claim.RegistrationId.ToString("D"),
                generation = target.Claim.Generation
            });
            ct.ThrowIfCancellationRequested();
            using var response = await transport.SendAsync(request, ct);
            if (response.Version != HttpVersion.Version20) return new(NqrbApnsOutcome.WrongHttpVersion);
            var status = (int)response.StatusCode;
            if (status == 200) return new(NqrbApnsOutcome.Accepted);
            if (status is >= 300 and < 400) return new(NqrbApnsOutcome.Redirect);
            // APNs error responses are tiny. Bound bytes BEFORE parsing even chunked content.
            if (response.Content.Headers.ContentLength > 1024) return new(NqrbApnsOutcome.Malformed);
            using var stream = await response.Content.ReadAsStreamAsync(ct);
            var bytes = new byte[1025];
            var length = 0;
            while (length < bytes.Length)
            {
                var read = await stream.ReadAsync(bytes.AsMemory(length), ct);
                if (read == 0) break;
                length += read;
            }
            if (length is 0 or > 1024) return new(NqrbApnsOutcome.Malformed);
            using var json = JsonDocument.Parse(bytes.AsMemory(0, length), new JsonDocumentOptions { MaxDepth = 4 });
            if (json.RootElement.ValueKind != JsonValueKind.Object) return new(NqrbApnsOutcome.Malformed);
            string? reason = null;
            long? timestamp = null;
            var names = new HashSet<string>(StringComparer.Ordinal);
            foreach (var property in json.RootElement.EnumerateObject())
            {
                if (!names.Add(property.Name)) return new(NqrbApnsOutcome.Malformed);
                if (property.Name == "reason" && property.Value.ValueKind == JsonValueKind.String)
                    reason = property.Value.GetString();
                if (property.Name == "timestamp" && property.Value.ValueKind == JsonValueKind.Number &&
                    property.Value.TryGetInt64(out var value)) timestamp = value;
            }
            if (!KnownReason(reason)) return new(NqrbApnsOutcome.Malformed);
            if (status == 400 && reason is "BadDeviceToken" or "DeviceTokenNotForTopic")
                return new(NqrbApnsOutcome.InvalidToken, true);
            if (status == 410 && reason is "Unregistered" or "ExpiredToken" && timestamp is > 0 &&
                timestamp <= clock.GetUtcNow().ToUnixTimeMilliseconds())
                return new(NqrbApnsOutcome.InvalidToken, true, DateTimeOffset.FromUnixTimeMilliseconds(timestamp.Value));
            return new(status switch
            {
                400 => NqrbApnsOutcome.BadRequest,
                403 => NqrbApnsOutcome.Authentication,
                429 => NqrbApnsOutcome.Throttled,
                >= 500 and <= 599 => NqrbApnsOutcome.ProviderFailure,
                _ => NqrbApnsOutcome.Malformed
            });
        }
        catch (OperationCanceledException) { return new(NqrbApnsOutcome.Timeout); }
        catch (HttpRequestException) { return new(NqrbApnsOutcome.NetworkFailure); }
        catch (IOException) { return new(NqrbApnsOutcome.NetworkFailure); }
        catch { return new(NqrbApnsOutcome.Malformed); } // No exception/URL/body/identity logging.
        finally { transport.Exit(); }
    }
    private static async Task ObserveAsync(Task<NqrbApnsResult> task)
    { try { await task; } catch { /* No raw exceptions escape the transport boundary. */ } }

    private static bool KnownReason(string? reason) => reason is "BadCollapseId" or "BadDeviceToken" or
        "BadExpirationDate" or "BadMessageId" or "BadPriority" or "BadTopic" or "BadPayload" or
        "DeviceTokenNotForTopic" or "DuplicateHeaders" or "IdleTimeout" or "MissingDeviceToken" or
        "MissingTopic" or "PayloadEmpty" or "TopicDisallowed" or "BadCertificate" or
        "BadCertificateEnvironment" or "ExpiredProviderToken" or "Forbidden" or "InvalidProviderToken" or
        "MissingProviderToken" or "BadEnvironmentKeyIdInToken" or "UnrelatedKeyIdInToken" or
        "BadPath" or "MethodNotAllowed" or "Unregistered" or "ExpiredToken" or "PayloadTooLarge" or
        "TooManyProviderTokenUpdates" or "TooManyRequests" or "InternalServerError" or "ServiceUnavailable" or
        "Shutdown";
}
