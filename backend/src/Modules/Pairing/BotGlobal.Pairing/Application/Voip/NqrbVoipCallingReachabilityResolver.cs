using BotGlobal.Contracts.Calling;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Pairing.Application.Calling;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Options;

namespace BotGlobal.Pairing.Application.Voip;

internal sealed class NqrbVoipCallingReachabilityResolver(
    PairingCallingReachabilityResolver legacy,
    IServiceProvider services,
    IOptions<NqrbVoipRegistrationOptions> options) : ICallingReachabilityResolver
{
    public async Task<IReadOnlySet<Guid>> FindReachableMembershipsAsync(string applicationKey,
        IReadOnlyCollection<CallingParticipantDescriptor> participants, CancellationToken cancellationToken)
    {
        // Preserve legacy exceptions and every legacy result, including other applications.
        var original = await legacy.FindReachableMembershipsAsync(applicationKey, participants, cancellationToken);
        if (applicationKey != BotGlobalApplications.Nqrb || participants.Count == 0) return original;
        try
        {
            var configuration = options.Value;
            if (!configuration.Enabled) return original;
            var readiness = services.GetRequiredService<INqrbVoipDeliveryReadiness>();
            if (!readiness.IsReady(configuration.DeploymentProfile)) return original;
            var registrations = services.GetRequiredService<NqrbVoipRegistrationService>();
            var added = await registrations.FindReachableMembershipsAsync(participants, cancellationToken);
            if (!readiness.IsReady(configuration.DeploymentProfile)) return original;
            return original.Concat(added).ToHashSet();
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { throw; }
        catch { return original; } // The optional route cannot change healthy legacy reachability.
    }
}

internal sealed class NqrbVoipEnrollmentReadiness(IOptions<NqrbVoipRegistrationOptions> options)
    : INqrbVoipEnrollmentReadiness
{
    public bool IsEnabledFor(string deploymentProfile)
    {
        var o = options.Value;
        return o.Enabled && o.StorageProvisioned && o.DurableKeyRingReady &&
            deploymentProfile is "Development" or "Production" && o.DeploymentProfile == deploymentProfile;
    }
}
