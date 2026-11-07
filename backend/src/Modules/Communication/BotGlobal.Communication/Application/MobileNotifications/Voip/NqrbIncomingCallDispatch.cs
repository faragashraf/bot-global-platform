using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Mobile;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;

namespace BotGlobal.Communication.Application.MobileNotifications.Voip;

internal sealed class NqrbIncomingCallDispatch(IncomingCallNotificationDispatcher original,
    IServiceProvider services, IOptions<NqrbApnsVoipOptions> options) : IIncomingCallNotificationDispatcher
{
    public async Task DispatchAsync(IncomingCallNotification notification, CancellationToken cancellationToken)
    {
        // Terminal bookkeeping cancels local in-flight sends even if legacy delivery is slow.
        // No terminal event creates a provider request or accesses the registration tables.
        if (notification.ApplicationKey == BotGlobalApplications.Nqrb && notification.Kind != IncomingCallNotificationKind.Offered)
        {
            try
            {
                if (options.Value.Enabled) services.GetRequiredService<NqrbVoipDispatchCoordinator>().Stop(notification.CallId);
            }
            catch { /* Optional route only. */ }
        }
        // Deliberately outside the isolation catch: preserve the original error behavior.
        await original.DispatchAsync(notification, cancellationToken);
        if (notification.ApplicationKey != BotGlobalApplications.Nqrb || notification.Kind != IncomingCallNotificationKind.Offered)
            return;
        try
        {
            if (options.Value.Enabled)
                await services.GetRequiredService<NqrbVoipDispatchCoordinator>().DispatchAsync(notification, cancellationToken);
        }
        catch { /* VoIP failure never cancels a healthy call or suppresses legacy notification. */ }
    }
}

// Singleton, process-local bounded admission/cancellation only, never a replay queue.
// Persistent deduplication and send authority remain exclusively in Pairing's U1 service.
internal sealed class NqrbVoipDispatchCapacity(TimeProvider clock)
{
    private readonly SemaphoreSlim slots = new(8, 8);
    private long ledgerAvailableAt;
    internal bool Available => slots.CurrentCount > 0 && clock.GetUtcNow().ToUnixTimeMilliseconds() >= Volatile.Read(ref ledgerAvailableAt);
    internal void SetLedgerAvailability(DateTimeOffset? at) => Volatile.Write(ref ledgerAvailableAt, at?.ToUnixTimeMilliseconds() ?? 0);
    internal bool TryEnter() => slots.Wait(0);
    internal void Exit() => slots.Release();
}

internal sealed class NqrbVoipDispatchCoordinator(IServiceScopeFactory scopes,
    IOptions<NqrbApnsVoipOptions> options, TimeProvider clock,
    ILogger<NqrbVoipDispatchCoordinator> logger, NqrbVoipDispatchCapacity capacity)
{
    private readonly object sync = new();
    private readonly Dictionary<Guid, Entry> entries = [];
    private DateTimeOffset suppressedUntil;
    internal int LedgerCount { get { lock (sync) return entries.Count; } }
    private sealed class Entry(DateTimeOffset until)
    {
        public DateTimeOffset Until { get; } = until;
        public bool Running { get; set; }
        private readonly object cancellationSync = new();
        private readonly CancellationTokenSource cancellation = new();
        private Task callbacks = Task.CompletedTask;
        private bool finished;
        public CancellationToken Token => cancellation.Token;
        public TaskCompletionSource Cancelled { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public void Cancel()
        {
            lock (cancellationSync)
            {
                if (Cancelled.Task.IsCompleted) return;
                // Signal the bounded waiter independently of callback order. In particular,
                // never link the caller CTS to a child that synchronously invokes user code.
                Cancelled.TrySetResult();
                if (finished) return; // Still release the deadline waiter during scope disposal.
                callbacks = cancellation.CancelAsync();
            }
        }
        public async Task DrainAsync()
        {
            Task pending;
            lock (cancellationSync) { finished = true; pending = callbacks; }
            try { await pending; } catch { /* Observe arbitrary callback failures without logging. */ }
        }
        public void Dispose() => cancellation.Dispose();
    }

    internal void Stop(Guid callId)
    {
        if (callId == Guid.Empty) return;
        Entry? cancel;
        lock (sync)
        {
            Prune();
            if (!entries.TryGetValue(callId, out var entry))
            {
                if (entries.Count >= 1024)
                {
                    // The dropped terminal can precede any delayed offer by its entire
                    // remaining 45s validity. Never evict live authority to make room.
                    var horizon = clock.GetUtcNow().AddSeconds(60);
                    if (horizon > suppressedUntil) suppressedUntil = horizon;
                    UpdateLedgerCapacity();
                    return;
                }
                entries[callId] = entry = new(clock.GetUtcNow().AddSeconds(60));
                entry.Dispose(); // A tombstone never owns work/callbacks.
                UpdateLedgerCapacity();
            }
            cancel = entry.Running ? entry : null;
        }
        cancel?.Cancel(); // CancelAsync queues callbacks; no shared monitor or legacy wait.
    }

    internal async Task DispatchAsync(IncomingCallNotification offer, CancellationToken cancellationToken)
    {
        var o = options.Value;
        if (offer.ApplicationKey != BotGlobalApplications.Nqrb || offer.Kind != IncomingCallNotificationKind.Offered ||
            offer.CallId == Guid.Empty || string.IsNullOrWhiteSpace(offer.RecipientSubjectId) ||
            offer.ExpiresAtUtc <= clock.GetUtcNow() || offer.ExpiresAtUtc > clock.GetUtcNow().AddSeconds(45) ||
            cancellationToken.IsCancellationRequested || !o.Valid) return;
        Entry entry;
        lock (sync)
        {
            Prune();
            if (clock.GetUtcNow() < suppressedUntil || entries.ContainsKey(offer.CallId) || entries.Count >= 1024 || !capacity.TryEnter()) return;
            entry = new(offer.ExpiresAtUtc.AddSeconds(15)) { Running = true };
            entries.Add(offer.CallId, entry);
            UpdateLedgerCapacity();
        }
        // Start the clock BEFORE optional factories/readiness/signing. At most eight workers
        // and eight callback tasks can exist; their slots survive a bounded caller return.
        var timer = new Timer(_ => entry.Cancel(), null, o.OfferBudgetMilliseconds, Timeout.Infinite);
        var callerRegistration = cancellationToken.UnsafeRegister(_ => entry.Cancel(), null);
        var work = Task.Run(async () =>
        {
            try
            {
                await using var scope = scopes.CreateAsyncScope();
                try
                {
                    var ct = entry.Token;
                    ct.ThrowIfCancellationRequested();
                    if (scope.ServiceProvider.GetService<INqrbVoipEnrollmentReadiness>()?.IsEnabledFor(o.DeploymentProfile) != true) return;
                    ct.ThrowIfCancellationRequested();
                    var sender = scope.ServiceProvider.GetRequiredService<NqrbApnsVoipSender>();
                    if (!sender.IsConfiguredReady(o.DeploymentProfile)) return;
                    ct.ThrowIfCancellationRequested();
                    var offers = scope.ServiceProvider.GetRequiredService<INqrbVoipOffers>();
                    var targets = await offers.ResolveAsync(offer, ct);
                    foreach (var target in targets.Take(o.MaximumTargets))
                    {
                        ct.ThrowIfCancellationRequested();
                        if (offer.ExpiresAtUtc <= clock.GetUtcNow()) break;
                        // Sign BEFORE consuming the one-shot preparation. No later I/O or key load
                        // is inserted between preparation and HTTP. All scoped DB uses are serial.
                        var authorization = sender.Authorize(ct);
                        if (authorization is null) break;
                        ct.ThrowIfCancellationRequested();
                        var claim = await offers.TryClaimAsync(offer, target, ct);
                        if (claim is null) continue;
                        ct.ThrowIfCancellationRequested();
                        var prepared = await offers.PrepareSendAsync(claim, ct);
                        if (prepared is null) continue;
                        ct.ThrowIfCancellationRequested();
                        var result = await sender.SendAsync(offer, prepared, authorization, ct);
                        // Metadata only, no call, recipient, registration, URL, token or exception.
                        logger.LogDebug("NQRB VoIP provider outcome {Outcome}", result.Outcome);
                        if (result.Invalidate)
                            await offers.InvalidateAsync(claim, result.InvalidatedAtUtc, ct);
                    }
                    ct.ThrowIfCancellationRequested();
                    await offers.PruneClaimsAsync(ct); // U1 bounds pruning to 256 expired claims.
                }
                finally
                {
                    // A registered callback may still use scoped resources after the async
                    // operation returns. Retain the scope, CTS and slot until both finish.
                    await entry.DrainAsync();
                }
            }
            catch { /* Observe all scoped errors without exposing sensitive provider data. */ }
            finally
            {
                await timer.DisposeAsync();
                await callerRegistration.DisposeAsync();
                await entry.DrainAsync();
                entry.Dispose();
                lock (sync) { entry.Running = false; UpdateLedgerCapacity(); }
                capacity.Exit();
            }
        });
        // No cancellation registration on the provider token: a blocking callback cannot
        // delay this waiter. Work owns and observes every exception and scoped cleanup.
        await Task.WhenAny(ObserveWorkerAsync(work), entry.Cancelled.Task);
    }

    private static async Task ObserveWorkerAsync(Task work)
    { try { await work; } catch { /* Observe cleanup faults as well as operation faults. */ } }

    private void Prune()
    {
        foreach (var item in entries.Where(p => !p.Value.Running && p.Value.Until <= clock.GetUtcNow()).ToArray())
            entries.Remove(item.Key);
        UpdateLedgerCapacity();
    }

    private void UpdateLedgerCapacity()
    {
        var ledger = entries.Count < 1024 ? DateTimeOffset.MinValue :
            entries.Values.Where(e => !e.Running).Select(e => e.Until).DefaultIfEmpty(DateTimeOffset.MaxValue).Min();
        capacity.SetLedgerAvailability(ledger > suppressedUntil ? ledger : suppressedUntil);
    }
}
