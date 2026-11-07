using BotGlobal.Communication.Infrastructure.Persistence;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using Microsoft.EntityFrameworkCore;

namespace BotGlobal.Communication.Application.Chat;

internal sealed class NqrbChatAccountDataEraser(CommunicationDbContext db, IChatAccountOperationGate gate,
    IApplicationAccountDeletionAuthorityReader authority, IChatVoiceStorage storage, ChatConnectionRegistry connections)
{
    public async Task EraseAsync(ChatApplication application, ApplicationAccountDeletionScope scope, CancellationToken token)
    {
        if (application.ApplicationKey != BotGlobalApplications.Nqrb || scope.Identity.ApplicationKey != BotGlobalApplications.Nqrb ||
            application.ApplicationId == Guid.Empty || scope.Attempt is null)
            throw new InvalidOperationException("chat_deletion_scope_invalid");
        await using var lease = await gate.AcquireAsync(application, [scope.Identity.SubjectId], token);
        // Keep this gate until the physical deletion AND data commit have completed. A takeover
        // worker must enter this same section before it can finish its pipeline and remove Identity.
        // Consequently expiry after this point cannot finalize/recreate a generation beneath us.
        if (!await authority.IsCurrentPendingAsync(scope.Identity, scope.Attempt, token))
            throw new InvalidOperationException("chat_deletion_authority_unavailable");
        if (db.Database.CurrentTransaction is not null) throw new InvalidOperationException("chat_deletion_transaction_invalid");
        db.ChangeTracker.Clear();
        await using var transaction = await db.Database.BeginTransactionAsync(token);
        var appId = application.ApplicationId;
        var subject = scope.Identity.SubjectId;
        var conversations = await db.ChatConversations.AsNoTracking().Where(x => x.ApplicationId == appId &&
            (x.FirstSubjectId == subject || x.SecondSubjectId == subject)).Select(x => x.Id).ToArrayAsync(token);
        var messages = db.ChatMessages.Where(x => x.ApplicationId == appId && conversations.Contains(x.ConversationId));
        var messageIds = await messages.Select(x => x.Id).ToArrayAsync(token);
        var transfers = db.ChatVoiceTransfers.Where(x => x.ApplicationId == appId && conversations.Contains(x.ConversationId));
        var transferIds = await transfers.AsNoTracking().Select(x => x.Id).ToArrayAsync(token);
        var files = await transfers.AsNoTracking().Select(x => x.FileKey).Distinct().ToArrayAsync(token);
        // All ownership and key checks precede the FIRST destructive action, including sockets.
        if (files.Any(key => !SafeFileKey(key)) || await db.ChatVoiceTransfers.AsNoTracking().AnyAsync(x =>
                files.Contains(x.FileKey) && (x.ApplicationId != appId || !conversations.Contains(x.ConversationId)), token) ||
            await db.ChatMessages.AsNoTracking().AnyAsync(x => x.ReplyToMessageId.HasValue && messageIds.Contains(x.ReplyToMessageId.Value) &&
                (x.ApplicationId != appId || !conversations.Contains(x.ConversationId)), token) ||
            await messages.AnyAsync(x => x.ReplyToMessageId.HasValue && !messageIds.Contains(x.ReplyToMessageId.Value), token) ||
            await messages.AnyAsync(x => x.VoiceTransferId.HasValue && !transferIds.Contains(x.VoiceTransferId.Value), token) ||
            await db.ChatMessages.AsNoTracking().AnyAsync(x => x.VoiceTransferId.HasValue && transferIds.Contains(x.VoiceTransferId.Value) &&
                (x.ApplicationId != appId || !conversations.Contains(x.ConversationId)), token) ||
            await transfers.AnyAsync(x => x.MessageId.HasValue && !messageIds.Contains(x.MessageId.Value), token) ||
            await db.ChatVoiceTransfers.AsNoTracking().AnyAsync(x => x.MessageId.HasValue && messageIds.Contains(x.MessageId.Value) &&
                (x.ApplicationId != appId || !conversations.Contains(x.ConversationId)), token))
            throw new InvalidOperationException("chat_deletion_reference_anomaly");
        token.ThrowIfCancellationRequested();
        connections.Invalidate(application, subject);
        foreach (var key in files)
        {
            token.ThrowIfCancellationRequested();
            // References remain durable on failure/rollback; absent files are an idempotent success.
            if (!storage.Delete(key)) throw new IOException("chat_deletion_file_pending");
        }
        await db.ChatDispatches.Where(x => x.ApplicationId == appId && messageIds.Contains(x.MessageId)).ExecuteDeleteAsync(token);
        await db.ChatReceipts.Where(x => x.ApplicationId == appId && conversations.Contains(x.ConversationId)).ExecuteDeleteAsync(token);
        await transfers.ExecuteDeleteAsync(token);
        await messages.ExecuteUpdateAsync(s => s.SetProperty(x => x.ReplyToMessageId, (Guid?)null)
            .SetProperty(x => x.ReplyToSenderSubjectId, (string?)null).SetProperty(x => x.ReplyToText, (string?)null)
            .SetProperty(x => x.ReplyToKind, (Domain.Chat.ChatMessageKind?)null)
            .SetProperty(x => x.ReplyToVoiceDurationMilliseconds, (int?)null), token);
        await messages.ExecuteDeleteAsync(token);
        await db.ChatConversations.Where(x => x.ApplicationId == appId && conversations.Contains(x.Id)).ExecuteDeleteAsync(token);
        await transaction.CommitAsync(token);
    }

    internal static bool SafeFileKey(string key) => !string.IsNullOrWhiteSpace(key) && key.Length <= 200 &&
        key != "." && key != ".." && key == Path.GetFileName(key) &&
        !key.Contains('/') && !key.Contains('\\') && !key.Contains(':') && !key.Any(char.IsControl);
}
