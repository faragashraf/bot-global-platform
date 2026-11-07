using BotGlobal.Communication.Domain.Chat;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;

namespace BotGlobal.Communication.Application.Chat;

internal sealed class NqrbChatAccountDeletionHandler(
    IPlatformClientApplicationResolver applications,
    IPlatformClientDescriptorReader descriptors,
    NqrbChatAccountDataEraser eraser) : IApplicationAccountDeletionHandler
{
    public string StepName => "nqrb-chat-account-data";
    public int Order => 150;
    public bool RevokesAccess => false;

    public async Task DeleteAsync(ApplicationAccountDeletionScope scope, CancellationToken cancellationToken)
    {
        var identity = scope.Identity;
        if (!string.Equals(identity.ApplicationKey, BotGlobalApplications.Nqrb, StringComparison.Ordinal)) return;
        if (scope.Attempt is null || identity.MembershipId == Guid.Empty || identity.GlobalUserId == Guid.Empty ||
            string.IsNullOrWhiteSpace(identity.SubjectId) || identity.SubjectId != ChatConversation.NormalizeSubject(identity.SubjectId))
            throw new InvalidOperationException("chat_deletion_scope_invalid");
        var application = await applications.FindByClientKeyAsync(identity.ApplicationKey, cancellationToken);
        if (application is not { IsActive: true } || application.PlatformClientId == Guid.Empty ||
            !string.Equals(application.ClientKey, identity.ApplicationKey, StringComparison.Ordinal))
            throw new InvalidOperationException("chat_deletion_application_unavailable");
        var byId = await descriptors.FindAsync(application.PlatformClientId, cancellationToken);
        if (byId is not { IsActive: true } || byId.PlatformClientId != application.PlatformClientId ||
            !string.Equals(byId.ClientKey, identity.ApplicationKey, StringComparison.Ordinal))
            throw new InvalidOperationException("chat_deletion_application_mismatch");
        await eraser.EraseAsync(new ChatApplication(application.PlatformClientId, identity.ApplicationKey), scope, cancellationToken);
    }
}
