using System.Buffers.Binary;
using System.Data;
using System.Security.Cryptography;
using System.Text;
using BotGlobal.Communication.Infrastructure.Persistence;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using Microsoft.EntityFrameworkCore;
using Npgsql;

namespace BotGlobal.Communication.Application.Chat;

internal interface IChatAccountOperationGate
{
    Task<IAsyncDisposable> AcquireAsync(ChatApplication application, IEnumerable<string> subjects, CancellationToken token);
}

internal sealed class ChatAccountOperationGate(CommunicationDbContext db) : IChatAccountOperationGate
{
    public async Task<IAsyncDisposable> AcquireAsync(ChatApplication application, IEnumerable<string> subjects, CancellationToken token)
    {
        if (!string.Equals(application.ApplicationKey, BotGlobalApplications.Nqrb, StringComparison.Ordinal))
            return ChatAccountOperationLease.None;
        if (application.ApplicationId == Guid.Empty || !db.Database.IsNpgsql())
            throw new InvalidOperationException("chat_account_gate_unavailable");
        var keys = subjects.Select(subject => LockKey(application.ApplicationId, subject)).Distinct().Order().ToArray();
        if (keys.Length == 0) throw new InvalidOperationException("chat_account_gate_subject_required");
        // A separate owned connection/transaction deliberately precedes all data transactions.
        // SendAsync's Serializable snapshot is established AFTER this acquisition, never while
        // waiting for another worker. No nested transactions, pooled session locks, or process locks.
        var settings = new NpgsqlConnectionStringBuilder(db.Database.GetConnectionString()) { Pooling = false };
        var connection = new NpgsqlConnection(settings.ConnectionString);
        try
        {
            await connection.OpenAsync(token);
            var transaction = await connection.BeginTransactionAsync(IsolationLevel.ReadCommitted, token);
            foreach (var key in keys)
            {
                await using var command = new NpgsqlCommand("SELECT pg_advisory_xact_lock(@key)", connection, transaction);
                command.Parameters.AddWithValue("key", key);
                await command.ExecuteNonQueryAsync(token);
            }
            return new ChatAccountOperationLease(connection);
        }
        catch { await connection.DisposeAsync(); throw; }
    }

    internal static long LockKey(Guid applicationId, string subject)
    {
        if (string.IsNullOrWhiteSpace(subject) || subject != subject.Trim())
            throw new InvalidOperationException("chat_account_gate_subject_invalid");
        var bytes = SHA256.HashData(Encoding.UTF8.GetBytes($"botglobal:nqrb-chat-account:v1:{applicationId:N}:{subject}"));
        // Explicit byte order and SHA256 are stable across nodes/runtimes. Collisions only serialize;
        // they never select data, whose predicates still use exact application and opaque subject.
        return BinaryPrimitives.ReadInt64BigEndian(bytes);
    }
}

internal sealed class ChatAccountOperationLease(NpgsqlConnection? connection) : IAsyncDisposable
{
    internal static IAsyncDisposable None { get; } = new ChatAccountOperationLease(null);
    public async ValueTask DisposeAsync()
    {
        // Closing the owned physical connection rolls back its lock-only transaction, even on
        // cancellation or a failed data commit. Process death has the same server-side release.
        if (connection is not null) await connection.DisposeAsync();
    }
}
