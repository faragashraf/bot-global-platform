using System.Security.Claims;
using System.Text.Json;
using System.Text.RegularExpressions;
using BotGlobal.Communication.Application.Chat;
using BotGlobal.Communication.Domain.Chat;
using BotGlobal.Communication.Infrastructure.Persistence;
using BotGlobal.Communication.Infrastructure.Persistence.Migrations;
using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using BotGlobal.Contracts.Notifications;
using Microsoft.AspNetCore.Http;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Infrastructure;
using Microsoft.EntityFrameworkCore.Metadata;
using Microsoft.EntityFrameworkCore.Migrations;
using Microsoft.EntityFrameworkCore.Migrations.Operations;
using Microsoft.Extensions.Options;
using Npgsql;

namespace BotGlobal.UnitTests.Communication;

public sealed class ChatPostgresTests
{
    private const string Provider = "Npgsql.EntityFrameworkCore.PostgreSQL";
    private static readonly string[] Tables =
        ["ChatConversations", "ChatDispatches", "ChatMessages", "ChatReceipts", "ChatVoiceTransfers"];

    [Fact]
    public void Chat_migration_stages_are_discoverable_and_match_their_historical_models()
    {
        using var db = new CommunicationDesignTimeDbContextFactory().CreateDbContext([]);
        Assert.Equal(Provider, db.Database.ProviderName);
        var initial = new ChatOnlyAddApplicationScopedChat { ActiveProvider = Provider };
        var replies = new ChatOnlyAddChatMessageReplies { ActiveProvider = Provider };
        var mutations = new ChatOnlyAddChatMessageEditDelete { ActiveProvider = Provider };
        var current = InitializeModel(db, db.GetService<IDesignTimeModel>().Model);
        var initialModel = InitializeModel(db, initial.TargetModel);
        var replyModel = InitializeModel(db, replies.TargetModel);
        var mutationModel = InitializeModel(db, mutations.TargetModel);
        var snapshot = InitializeModel(db, db.GetService<IMigrationsAssembly>().ModelSnapshot!.Model);
        var discovered = db.GetService<IMigrationsAssembly>().Migrations;

        Assert.Equal(typeof(AddApplicationScopedChat), discovered["20261007153116_AddApplicationScopedChat"].AsType());
        Assert.Equal(typeof(AddChatMessageReplies), discovered["20261010172000_AddChatMessageReplies"].AsType());
        Assert.Equal(typeof(AddChatMessageEditDelete), discovered["20261010183000_AddChatMessageEditDelete"].AsType());

        var initialOperations = ChatOperations(db, initialModel);
        Assert.Equal(SchemaSignature(initialOperations), SchemaSignature(initial.UpOperations));
        Assert.Equal(Tables, initialOperations.OfType<CreateTableOperation>().Select(x => x.Name).Order().ToArray());
        Assert.Throws<NotSupportedException>(() => initial.DownOperations);

        Assert.Equal(
            StageOperationSignature(ChatDifferences(db, initialModel, replyModel)),
            StageOperationSignature(replies.UpOperations));
        Assert.Equal(
            StageOperationSignature(ChatDifferences(db, replyModel, mutationModel)),
            StageOperationSignature(mutations.UpOperations));

        var messageName = typeof(ChatMessage).FullName!;
        var initialMessage = initialModel.FindEntityType(messageName)!;
        var replyMessage = replyModel.FindEntityType(messageName)!;
        Assert.Null(initialMessage.FindProperty(nameof(ChatMessage.ReplyToMessageId)));
        Assert.Null(initialMessage.FindProperty(nameof(ChatMessage.EditedAtUtc)));
        Assert.NotNull(replyMessage.FindProperty(nameof(ChatMessage.ReplyToMessageId)));
        Assert.Null(replyMessage.FindProperty(nameof(ChatMessage.EditedAtUtc)));
        Assert.Null(replyMessage.FindProperty(nameof(ChatMessage.DeletedAtUtc)));
        Assert.Equal(ModelSignature(current), ModelSignature(snapshot));
        Assert.Equal(ModelSignature(current), ModelSignature(mutationModel));

        foreach (var model in new[] { initialModel, replyModel, mutationModel, snapshot, current })
        {
            Assert.True(model.FindEntityType(typeof(ChatConversation))!.FindProperty("Version")!.IsConcurrencyToken);
            Assert.True(model.FindEntityType(typeof(ChatDispatch))!.FindProperty("LeaseId")!.IsConcurrencyToken);
        }

        var sqlGenerator = db.GetService<IMigrationsSqlGenerator>();
        var sql = string.Join("\n",
            sqlGenerator.Generate(initial.UpOperations, initialModel).Concat(
            sqlGenerator.Generate(replies.UpOperations, replyModel)).Concat(
            sqlGenerator.Generate(mutations.UpOperations, mutationModel)).Select(x => x.CommandText));
        Assert.Contains("uuid", sql);
        Assert.Contains("timestamp with time zone", sql);
        Assert.Contains("COLLATE \"C\"", sql);
        foreach (var forbidden in new[] { "uniqueidentifier", "nvarchar", "datetimeoffset", "Latin1_", "[MessageId]", "CallSessions" })
            Assert.DoesNotContain(forbidden, sql);
    }

    [Theory]
    [InlineData("Host=prod;Database=chat_rehearsal_safe;Username=test;Password=synthetic")]
    [InlineData("Host=127.0.0.1;Database=botglobal_communication;Username=test;Password=synthetic")]
    [InlineData("Host=localhost,prod;Database=chat_rehearsal_safe;Username=test;Password=synthetic")]
    [InlineData("Host=/tmp;Database=chat_rehearsal_safe;Username=test;Password=synthetic")]
    [InlineData("Host=localhost;Database=chat_rehearsal_;Username=test;Password=synthetic")]
    [InlineData("Host=localhost;Database=chat_rehearsal_safe;Username=test")]
    [InlineData("Host=localhost;Database=chat_rehearsal_safe;Username=test;Password=synthetic;Options=-c search_path=foreign")]
    public void Integration_guard_rejects_non_dedicated_or_implicit_targets(string value) =>
        Assert.Throws<InvalidOperationException>(() => GuardConnection(value));

    [PostgresFact]
    public async Task Standalone_artifact_rehearsal_guards_schema_and_actual_chat_persistence()
    {
        // Parent provisions ONE fresh dedicated database. No containers, database creation,
        // providers, EnsureCreated or migrations are started here. Leave evidence for parent teardown.
        var connectionString = GuardConnection(Environment.GetEnvironmentVariable("BOTGLOBAL_CHAT_TEST_POSTGRES")!);
        await using var connection = new NpgsqlConnection(connectionString);
        await connection.OpenAsync();
        Assert.Equal(0L, await Scalar<long>(connection,
            "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND n.nspname NOT LIKE 'pg_toast%' AND c.relkind IN ('r','p','v','m','f','S')"));
        var artifact001 = File.ReadAllText(FindArtifact("001-application-scoped-chat.sql"));
        var artifact002 = File.ReadAllText(FindArtifact("002-chat-message-replies.sql"));
        var artifact003 = File.ReadAllText(FindArtifact("003-chat-message-edit-delete.sql"));
        var database = new NpgsqlConnectionStringBuilder(connectionString).Database!;
        await Execute(connection, "SELECT set_config('botglobal.chat_activation_database', @database, false)", database);
        await Execute(connection, "SET botglobal.chat_activation_version = 'wrong'");
        await RejectArtifact(connection, artifact001, "chat_activation_target_or_version_not_approved");
        Assert.False(await Scalar<bool>(connection, "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='communication')"));
        await Execute(connection, "SET botglobal.chat_activation_version = '001'");

        // Fixtures and failed application share a transaction. ROLLBACK must preserve the
        // original empty database, with no table repair/drop required by this test.
        await Execute(connection, "BEGIN; CREATE SCHEMA communication; CREATE TABLE communication.\"ChatMessages\" (wrong integer)");
        await RejectArtifact(connection, artifact001, "chat_activation_existing_objects_rejected");
        Assert.False(await Scalar<bool>(connection, "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='communication')"));

        await Execute(connection, "BEGIN; CREATE SCHEMA communication; CREATE TABLE communication.\"__EFMigrationsHistory\" (\"MigrationId\" text); INSERT INTO communication.\"__EFMigrationsHistory\" VALUES ('20261007153116_AddApplicationScopedChat')");
        await RejectArtifact(connection, artifact001, "chat_activation_existing_ef_history_rejected");
        Assert.False(await Scalar<bool>(connection, "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='communication')"));

        // Late DDL failure: conflicting index name after some tables were created must
        // also roll back the whole activation, rather than leaving a partial schema.
        await Execute(connection, "BEGIN; CREATE SCHEMA communication; CREATE TABLE communication.\"IX_ChatVoiceTransfers_ApplicationId_FileKey\" (wrong integer)");
        var collision = await Assert.ThrowsAsync<PostgresException>(() => Execute(connection, artifact001));
        Assert.Equal(PostgresErrorCodes.DuplicateTable, collision.SqlState);
        await Execute(connection, "ROLLBACK");
        Assert.False(await Scalar<bool>(connection, "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname='communication')"));

        await Execute(connection, artifact001);
        Assert.Equal(5L, await Scalar<long>(connection, "SELECT count(*) FROM pg_tables WHERE schemaname='communication'"));
        Assert.Equal("botglobal-chat:001:20261007153116_AddApplicationScopedChat:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        Assert.False(await Scalar<bool>(connection, "SELECT to_regclass('communication.\"__EFMigrationsHistory\"') IS NOT NULL"));
        await RejectArtifact(connection, artifact001, "chat_activation_existing_objects_rejected");
        Assert.Equal(5L, await Scalar<long>(connection, "SELECT count(*) FROM pg_tables WHERE schemaname='communication'"));

        await Execute(connection, "SET botglobal.chat_activation_version = 'wrong'");
        await RejectArtifact(connection, artifact002, "chat_reply_activation_target_or_version_not_approved");
        Assert.Equal("botglobal-chat:001:20261007153116_AddApplicationScopedChat:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        await Execute(connection, "SET botglobal.chat_activation_version = '002'");

        // A rejected v002 attempt must roll back its fixture and leave committed v001 intact.
        await Execute(connection, "BEGIN; CREATE TABLE communication.\"IX_ChatMessages_ApplicationId_ReplyToMessageId\" (wrong integer)");
        await RejectArtifact(connection, artifact002, "chat_reply_activation_existing_index_rejected");
        Assert.Equal("botglobal-chat:001:20261007153116_AddApplicationScopedChat:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        Assert.False(await Scalar<bool>(connection,
            "SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema='communication' AND table_name='ChatMessages' AND column_name='ReplyToMessageId')"));

        await Execute(connection, artifact002);
        Assert.Equal("botglobal-chat:002:20261010172000_AddChatMessageReplies:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        await RejectArtifact(connection, artifact002, "chat_reply_activation_unexpected_schema_marker");

        await Execute(connection, "SET botglobal.chat_activation_version = 'wrong'");
        await RejectArtifact(connection, artifact003, "chat_mutation_activation_target_or_version_not_approved");
        Assert.Equal("botglobal-chat:002:20261010172000_AddChatMessageReplies:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        await Execute(connection, "SET botglobal.chat_activation_version = '003'");

        // A rejected v003 attempt must remove its fixture and retain the committed reply stage.
        await Execute(connection, "BEGIN; ALTER TABLE communication.\"ChatMessages\" ADD COLUMN \"EditedAtUtc\" timestamp with time zone");
        await RejectArtifact(connection, artifact003, "chat_mutation_activation_existing_columns_rejected");
        Assert.Equal("botglobal-chat:002:20261010172000_AddChatMessageReplies:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        Assert.False(await Scalar<bool>(connection,
            "SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema='communication' AND table_name='ChatMessages' AND column_name IN ('EditedAtUtc','DeletedAtUtc'))"));

        await Execute(connection, artifact003);
        Assert.Equal("botglobal-chat:003:20261010183000_AddChatMessageEditDelete:standalone-postgresql",
            await Scalar<string>(connection, "SELECT obj_description('communication.\"ChatConversations\"'::regclass)"));
        await RejectArtifact(connection, artifact003, "chat_mutation_activation_unexpected_schema_marker");

        await using var db = Context(connectionString);
        await AssertCatalogMatchesModel(connection, db);
        await ExerciseChat(connectionString, db);
        var messageCount = await db.ChatMessages.CountAsync();
        await Execute(connection, "SET botglobal.chat_activation_version = '001'");
        await RejectArtifact(connection, artifact001, "chat_activation_existing_objects_rejected");
        Assert.Equal(messageCount, await db.ChatMessages.CountAsync());
    }

    private static async Task ExerciseChat(string connectionString, CommunicationDbContext db)
    {
        var app = Guid.NewGuid();
        var actor = new Actor(new ChatActor(new ChatApplication(app, "rehearsal"), "عضو:Alpha", ChatActorMechanism.ApplicationSession));
        var engine = Engine(db, actor);
        var conversation = (await engine.CreateOrGetDirectAsync("عضو:Beta", default))!;
        Assert.NotNull(conversation);
        Assert.Equal(conversation.ConversationId, (await engine.CreateOrGetDirectAsync("عضو:Beta", default))!.ConversationId);
        var first = (await engine.SendTextAsync(conversation.ConversationId, "Client:أA", "رسالة", default)).Message!;
        var retry = (await engine.SendTextAsync(conversation.ConversationId, "Client:أA", "رسالة", default)).Message!;
        Assert.Equal(first.MessageId, retry.MessageId);
        Assert.True((await engine.SendTextAsync(conversation.ConversationId, "Client:أA", "different", default)).Conflict);
        var second = (await engine.SendTextAsync(conversation.ConversationId, "Client:أa", "رسالة ثانية", default)).Message!;
        Assert.Equal(first.Sequence + 1, second.Sequence);
        var reply = (await engine.SendTextAsync(conversation.ConversationId, "reply", "رد", first.MessageId, default)).Message!;
        Assert.Equal(first.MessageId, reply.ReplyToMessageId);
        Assert.Equal(first.SenderSubjectId, reply.ReplyToSenderSubjectId);
        Assert.Equal("text", reply.ReplyToKind);
        Assert.Equal("رسالة", reply.ReplyToText);
        Assert.Null(reply.ReplyToVoiceDurationMilliseconds);
        var edited = await engine.EditTextAsync(conversation.ConversationId, reply.MessageId, "رد معدل", default);
        Assert.Equal("رد معدل", edited.Message!.Text);
        Assert.NotNull(edited.Message.EditedAtUtc);
        var deleted = await engine.DeleteMessageAsync(conversation.ConversationId, second.MessageId, default);
        Assert.NotNull(deleted.Message!.DeletedAtUtc);
        Assert.Null(deleted.Message.Text);
        Assert.Equal(3, await db.ChatMessages.CountAsync());
        Assert.Equal(3, await db.ChatDispatches.CountAsync());

        await using (var persisted = Context(connectionString))
        {
            var persistedReply = await persisted.ChatMessages.AsNoTracking().SingleAsync(x => x.Id == reply.MessageId);
            Assert.Equal(first.MessageId, persistedReply.ReplyToMessageId);
            Assert.Equal(first.SenderSubjectId, persistedReply.ReplyToSenderSubjectId);
            Assert.Equal(ChatMessageKind.Text, persistedReply.ReplyToKind);
            Assert.Equal("رسالة", persistedReply.ReplyToText);
            Assert.Equal("رد معدل", persistedReply.Text);
            Assert.NotNull(persistedReply.EditedAtUtc);
            Assert.Null(persistedReply.DeletedAtUtc);

            var persistedDeleted = await persisted.ChatMessages.AsNoTracking().SingleAsync(x => x.Id == second.MessageId);
            Assert.Null(persistedDeleted.Text);
            Assert.NotNull(persistedDeleted.DeletedAtUtc);
        }

        var lower = new ChatConversation(app, "عضو:alpha", "عضو:Beta", DateTimeOffset.UtcNow);
        var composed = new ChatConversation(app, "café", "peer", DateTimeOffset.UtcNow);
        var decomposed = new ChatConversation(app, "cafe\u0301", "peer", DateTimeOffset.UtcNow);
        db.ChatConversations.AddRange(lower, composed, decomposed);
        await db.SaveChangesAsync();
        Assert.NotEqual(conversation.ConversationId, lower.Id);
        Assert.Equal(1, await db.ChatConversations.CountAsync(x => x.ApplicationId == app && x.DirectPairKey == composed.DirectPairKey));

        var otherApp = Guid.NewGuid();
        actor.Current = actor.Current with { Application = new ChatApplication(otherApp, "rehearsal") };
        Assert.True((await engine.SendTextAsync(conversation.ConversationId, "foreign", "denied", default)).Forbidden);
        var other = (await engine.CreateOrGetDirectAsync("عضو:Beta", default))!;
        Assert.NotEqual(conversation.ConversationId, other.ConversationId);
        Assert.NotNull((await engine.SendTextAsync(other.ConversationId, "Client:أA", "رسالة", default)).Message);
        actor.Current = actor.Current with { Application = new ChatApplication(app, "rehearsal") };

        // Assert actual PostgreSQL errors, including cross-app composite relationships.
        await ConstraintError(connectionString, x => x.ChatMessages.Add(new ChatMessage(app, conversation.ConversationId,
            99, "عضو:Alpha", "Client:أA", ChatMessageKind.Text, new string('a', 64), DateTimeOffset.UtcNow, "duplicate")), PostgresErrorCodes.UniqueViolation);
        await ConstraintError(connectionString, x => x.ChatMessages.Add(new ChatMessage(app, conversation.ConversationId,
            first.Sequence, "عضو:Alpha", "new-key-same-sequence", ChatMessageKind.Text, new string('a', 64), DateTimeOffset.UtcNow, "duplicate sequence")), PostgresErrorCodes.UniqueViolation);
        await ConstraintError(connectionString, x => x.ChatMessages.Add(new ChatMessage(otherApp, conversation.ConversationId,
            99, "subject", "wrong-app", ChatMessageKind.Text, new string('a', 64), DateTimeOffset.UtcNow, "bad fk")), PostgresErrorCodes.ForeignKeyViolation);
        await ConstraintError(connectionString, x => x.ChatDispatches.Add(new ChatDispatch(otherApp, first.MessageId, "peer", DateTimeOffset.UtcNow)), PostgresErrorCodes.ForeignKeyViolation);
        await ConstraintError(connectionString, x => x.ChatReceipts.Add(new ChatReceipt(otherApp, conversation.ConversationId, "peer", 1, DateTimeOffset.UtcNow)), PostgresErrorCodes.ForeignKeyViolation);

        Assert.Equal(1, await engine.AdvanceReadReceiptAsync(conversation.ConversationId, 1, default));
        _ = await db.ChatReceipts.SingleAsync(x => x.ConversationId == conversation.ConversationId);
        await using (var fresh = Context(connectionString))
            Assert.Equal(2, await Engine(fresh, actor).AdvanceReadReceiptAsync(conversation.ConversationId, 2, default));
        Assert.Equal(2, await engine.AdvanceReadReceiptAsync(conversation.ConversationId, 1, default));
        Assert.Equal(2, (await db.ChatReceipts.AsNoTracking().SingleAsync(x => x.ConversationId == conversation.ConversationId)).LastReadSequence);

        await using var writer1 = Context(connectionString);
        await using var writer2 = Context(connectionString);
        var one = await writer1.ChatConversations.SingleAsync(x => x.Id == conversation.ConversationId);
        var stale = await writer2.ChatConversations.SingleAsync(x => x.Id == conversation.ConversationId);
        one.AllocateSequence(DateTimeOffset.UtcNow);
        stale.AllocateSequence(DateTimeOffset.UtcNow);
        await writer1.SaveChangesAsync();
        await Assert.ThrowsAsync<DbUpdateConcurrencyException>(() => writer2.SaveChangesAsync());

        // Lease compare-and-swap and EF concurrency use actual PostgreSQL affected rows.
        var lease = Guid.NewGuid();
        await using var leased = Context(connectionString);
        var intent = await leased.ChatDispatches.SingleAsync(x => x.MessageId == first.MessageId);
        Assert.Equal(1, await db.ChatDispatches.Where(x => x.Id == intent.Id && x.LeaseId == null)
            .ExecuteUpdateAsync(s => s.SetProperty(x => x.LeaseId, lease)));
        Assert.Equal(0, await db.ChatDispatches.Where(x => x.Id == intent.Id && x.LeaseId == null)
            .ExecuteUpdateAsync(s => s.SetProperty(x => x.LeaseId, Guid.NewGuid())));
        intent.Delivered();
        await Assert.ThrowsAsync<DbUpdateConcurrencyException>(() => leased.SaveChangesAsync());

        var now = DateTimeOffset.UtcNow;
        var voice = new ChatVoiceTransfer(Guid.NewGuid(), app, conversation.ConversationId, "عضو:Alpha", "عضو:Beta",
            "ملف:A.m4a", new string('a', 64), 100, 1000, now, now.AddDays(7));
        var caseVoice = new ChatVoiceTransfer(Guid.NewGuid(), app, conversation.ConversationId, "عضو:Alpha", "عضو:Beta",
            "ملف:a.m4a", new string('a', 64), 100, 1000, now, now.AddDays(7));
        db.ChatVoiceTransfers.AddRange(voice, caseVoice);
        await db.SaveChangesAsync(); // multiple nullable MessageId values remain legal.
        await ConstraintError(connectionString, x => x.ChatVoiceTransfers.Add(new ChatVoiceTransfer(Guid.NewGuid(),
            otherApp, conversation.ConversationId, "sender", "peer", "foreign.m4a", new string('a', 64), 100, 1000, now, now.AddDays(7))), PostgresErrorCodes.ForeignKeyViolation);
        await ConstraintError(connectionString, x =>
        {
            var foreignMessage = new ChatVoiceTransfer(Guid.NewGuid(), otherApp, other.ConversationId,
                "sender", "peer", "foreign-message.m4a", new string('a', 64), 100, 1000, now, now.AddDays(7));
            foreignMessage.AttachMessage(first.MessageId);
            x.ChatVoiceTransfers.Add(foreignMessage);
        }, PostgresErrorCodes.ForeignKeyViolation);
        Assert.True(voice.Acknowledge("عضو:Beta", null, voice.Sha256, voice.Length, now));
        await db.SaveChangesAsync();
        await using var reloaded = Context(connectionString);
        var savedVoice = await reloaded.ChatVoiceTransfers.SingleAsync(x => x.FileKey == "ملف:A.m4a");
        Assert.Equal(ChatVoiceTransferState.AcknowledgedDeletionPending, savedVoice.State);
        Assert.False(savedVoice.IsDownloadable(now));
        Assert.True(savedVoice.Acknowledge("عضو:Beta", null, voice.Sha256, voice.Length, now));
        Assert.Equal(2, await reloaded.ChatVoiceTransfers.CountAsync());
    }

    private static async Task ConstraintError(string connectionString, Action<CommunicationDbContext> add, string expected)
    {
        await using var db = Context(connectionString);
        add(db);
        var error = await Assert.ThrowsAsync<DbUpdateException>(() => db.SaveChangesAsync());
        Assert.Equal(expected, Assert.IsType<PostgresException>(error.InnerException).SqlState);
    }

    private static bool IsChat(IReadOnlyEntityType entity) => Tables.Contains(entity.GetTableName());
    private static CommunicationDbContext Context(string value) => new(new DbContextOptionsBuilder<CommunicationDbContext>().UseNpgsql(value).Options);
    private static IModel InitializeModel(CommunicationDbContext db, IModel model) =>
        db.GetService<IModelRuntimeInitializer>().Initialize(model, designTime: true, validationLogger: null);

    private static void KeepChatOnly(ModelBuilder builder)
    {
        var chatEntities = builder.Model.GetEntityTypes().Where(IsChat).ToArray();
        Assert.Equal(Tables, chatEntities.Select(x => x.GetTableName()).Order().ToArray());
        Assert.All(chatEntities, entity => Assert.Equal("communication", entity.GetSchema()));

        foreach (var foreignKey in builder.Model.GetEntityTypes().SelectMany(x => x.GetForeignKeys()))
        {
            Assert.Equal(IsChat(foreignKey.DeclaringEntityType), IsChat(foreignKey.PrincipalEntityType));
        }

        var chatSignature = ModelSignature(builder.Model);
        var nonChatEntities = builder.Model.GetEntityTypes().Where(x => !IsChat(x)).Select(x => x.Name).ToArray();
        foreach (var entityName in nonChatEntities)
        {
            builder.Ignore(entityName);
        }

        var projectedEntities = builder.Model.GetEntityTypes().ToArray();
        Assert.Equal(Tables, projectedEntities.Select(x => x.GetTableName()).Order().ToArray());
        Assert.All(projectedEntities, entity => Assert.True(IsChat(entity)));
        Assert.Equal(chatSignature, ModelSignature(builder.Model));
    }

    private static IReadOnlyList<MigrationOperation> ChatOperations(CommunicationDbContext db, IModel model) =>
        db.GetService<IMigrationsModelDiffer>().GetDifferences(null, model.GetRelationalModel())
            .Where(x => x is CreateTableOperation table && Tables.Contains(table.Name)
                || x is CreateIndexOperation index && Tables.Contains(index.Table)).ToArray();

    private static IReadOnlyList<MigrationOperation> ChatDifferences(CommunicationDbContext db, IModel from, IModel to) =>
        db.GetService<IMigrationsModelDiffer>().GetDifferences(from.GetRelationalModel(), to.GetRelationalModel())
            .Where(x => x switch
            {
                AddColumnOperation column => Tables.Contains(column.Table),
                DropColumnOperation column => Tables.Contains(column.Table),
                CreateIndexOperation index => Tables.Contains(index.Table),
                DropIndexOperation index => Tables.Contains(index.Table),
                AddForeignKeyOperation foreign => Tables.Contains(foreign.Table),
                DropForeignKeyOperation foreign => Tables.Contains(foreign.Table),
                _ => false,
            }).ToArray();

    private static string StageOperationSignature(IEnumerable<MigrationOperation> operations) => JsonSerializer.Serialize(
        operations.Select(x => x switch
        {
            AddColumnOperation column => $"add-column:{column.Schema}:{column.Table}:{column.Name}:{column.ColumnType}:{column.IsNullable}:{column.MaxLength}:{column.IsUnicode ?? (Regex.IsMatch(column.ColumnType ?? "", @"\A(?:text|character varying(?:\([1-9][0-9]*\))?)\z", RegexOptions.CultureInvariant) ? true : null)}:{column.Collation}:{column.DefaultValueSql}",
            DropColumnOperation column => $"drop-column:{column.Schema}:{column.Table}:{column.Name}",
            CreateIndexOperation index => $"create-index:{index.Schema}:{index.Table}:{index.Name}:{string.Join(',', index.Columns)}:{index.IsUnique}:{index.Filter}",
            DropIndexOperation index => $"drop-index:{index.Schema}:{index.Table}:{index.Name}",
            AddForeignKeyOperation foreign => $"add-foreign:{foreign.Schema}:{foreign.Table}:{foreign.Name}:{string.Join(',', foreign.Columns)}:{foreign.PrincipalSchema}:{foreign.PrincipalTable}:{string.Join(',', foreign.PrincipalColumns)}:{foreign.OnDelete}",
            DropForeignKeyOperation foreign => $"drop-foreign:{foreign.Schema}:{foreign.Table}:{foreign.Name}",
            _ => throw new InvalidOperationException($"Unexpected Chat stage operation {x.GetType().Name}.")
        }).Order().ToArray());

    private static string SchemaSignature(IEnumerable<MigrationOperation> operations) => JsonSerializer.Serialize(
        operations.Where(x => x is CreateTableOperation or CreateIndexOperation).Select(x => x switch
        {
            CreateTableOperation table => "table:" + table.Name + ":" + table.Schema + ":" + JsonSerializer.Serialize(new
            {
                Columns = table.Columns.OrderBy(c => c.Name).Select(c => new { c.Name, c.ColumnType, c.IsNullable, c.Collation, c.DefaultValueSql }),
                Primary = table.PrimaryKey!.Name + ":" + string.Join(",", table.PrimaryKey.Columns),
                Unique = table.UniqueConstraints.Select(c => c.Name + ":" + string.Join(",", c.Columns)).Order(),
                Foreign = table.ForeignKeys.Select(c => c.Name + ":" + string.Join(",", c.Columns) + ":" + c.PrincipalSchema + ":" + c.PrincipalTable + ":" + string.Join(",", c.PrincipalColumns!) + ":" + c.OnDelete).Order()
            }),
            CreateIndexOperation index => "index:" + index.Name + ":" + index.Schema + ":" + index.Table + ":" + string.Join(",", index.Columns) + ":" + index.IsUnique + ":" + index.Filter,
            _ => throw new InvalidOperationException()
        }).Order());

    private static string ModelSignature(IReadOnlyModel model) => JsonSerializer.Serialize(
        model.GetEntityTypes().Where(IsChat).OrderBy(x => x.Name).Select(entity => new
        {
            entity.Name,
            Table = entity.GetTableName(),
            Schema = entity.GetSchema(),
            Properties = entity.GetProperties().OrderBy(x => x.Name).Select(property => new
            {
                property.Name,
                ColumnType = property.GetColumnType(),
                property.IsNullable,
                MaxLength = property.GetMaxLength(),
                Unicode = property.IsUnicode(),
                Collation = property.GetCollation(),
                DefaultValue = property.GetDefaultValue()?.ToString(),
                DefaultValueSql = property.GetDefaultValueSql(),
                property.IsConcurrencyToken,
                ValueGenerated = property.ValueGenerated.ToString(),
            }).ToArray(),
            Keys = entity.GetKeys().Select(key => new
            {
                Primary = key.IsPrimaryKey(),
                Properties = key.Properties.Select(x => x.Name).ToArray(),
            }).OrderBy(x => string.Join(',', x.Properties)).ToArray(),
            Indexes = entity.GetIndexes().Select(index => new
            {
                Name = index.GetDatabaseName(),
                Properties = index.Properties.Select(x => x.Name).ToArray(),
                index.IsUnique,
            }).OrderBy(x => x.Name).ToArray(),
            ForeignKeys = entity.GetForeignKeys().Select(foreign => new
            {
                Properties = foreign.Properties.Select(x => x.Name).ToArray(),
                PrincipalTable = foreign.PrincipalEntityType.GetTableName(),
                PrincipalProperties = foreign.PrincipalKey.Properties.Select(x => x.Name).ToArray(),
                DeleteBehavior = foreign.DeleteBehavior.ToString(),
                foreign.IsUnique,
                foreign.IsRequired,
            }).OrderBy(x => string.Join(',', x.Properties)).ToArray(),
        }).ToArray());

    private sealed class ChatOnlyAddApplicationScopedChat : AddApplicationScopedChat
    {
        protected override void BuildTargetModel(ModelBuilder modelBuilder)
        {
            base.BuildTargetModel(modelBuilder);
            KeepChatOnly(modelBuilder);
        }
    }

    private sealed class ChatOnlyAddChatMessageReplies : AddChatMessageReplies
    {
        protected override void BuildTargetModel(ModelBuilder modelBuilder)
        {
            base.BuildTargetModel(modelBuilder);
            KeepChatOnly(modelBuilder);
        }
    }

    private sealed class ChatOnlyAddChatMessageEditDelete : AddChatMessageEditDelete
    {
        protected override void BuildTargetModel(ModelBuilder modelBuilder)
        {
            base.BuildTargetModel(modelBuilder);
            KeepChatOnly(modelBuilder);
        }
    }

    private static async Task AssertCatalogMatchesModel(NpgsqlConnection connection, CommunicationDbContext db)
    {
        var model = db.GetService<IDesignTimeModel>().Model;
        foreach (var entity in model.GetEntityTypes().Where(IsChat))
        {
            var table = entity.GetTableName()!;
            await using var command = new NpgsqlCommand("SELECT a.attname, format_type(a.atttypid,a.atttypmod), a.attnotnull, co.collname FROM pg_attribute a JOIN pg_class t ON t.oid=a.attrelid JOIN pg_namespace n ON n.oid=t.relnamespace LEFT JOIN pg_collation co ON co.oid=a.attcollation WHERE n.nspname='communication' AND t.relname=@table AND a.attnum>0 AND NOT a.attisdropped", connection);
            command.Parameters.AddWithValue("table", table);
            await using var reader = await command.ExecuteReaderAsync();
            var found = 0;
            while (await reader.ReadAsync())
            {
                var property = entity.FindProperty(reader.GetString(0));
                Assert.NotNull(property);
                Assert.Equal(property.GetColumnType(), reader.GetString(1));
                Assert.Equal(!property.IsNullable, reader.GetBoolean(2));
                if (property.GetCollation() is { } collation) Assert.Equal(collation, reader.GetString(3));
                found++;
            }
            Assert.Equal(entity.GetProperties().Count(), found);
        }

        // Independently create the actual Npgsql Chat model's DDL in a transaction-only
        // reference schema, compare catalog definitions, then roll it all back.
        var operations = ChatOperations(db, model);
        var generated = string.Join("\n", db.GetService<IMigrationsSqlGenerator>().Generate(operations, model).Select(x => x.CommandText));
        await Execute(connection, "BEGIN; CREATE SCHEMA chat_model_reference");
        try
        {
            await Execute(connection, generated.Replace("communication.", "chat_model_reference.", StringComparison.Ordinal));
            const string catalog = "SELECT 'constraint:' || t.relname || ':' || c.conname || ':' || pg_get_constraintdef(c.oid) FROM pg_constraint c JOIN pg_class t ON t.oid=c.conrelid JOIN pg_namespace n ON n.oid=t.relnamespace WHERE n.nspname=@schema UNION ALL SELECT 'index:' || tablename || ':' || indexname || ':' || indexdef FROM pg_indexes WHERE schemaname=@schema ORDER BY 1";
            var actual = await Catalog(connection, catalog, "communication");
            var expected = await Catalog(connection, catalog, "chat_model_reference");
            Assert.Equal(expected, actual);
        }
        finally { await Execute(connection, "ROLLBACK"); }
    }

    private static async Task<string[]> Catalog(NpgsqlConnection connection, string sql, string schema)
    {
        await using var command = new NpgsqlCommand(sql, connection);
        command.Parameters.AddWithValue("schema", schema);
        await using var reader = await command.ExecuteReaderAsync();
        var result = new List<string>();
        while (await reader.ReadAsync()) result.Add(reader.GetString(0).Replace(schema + ".", "<schema>.", StringComparison.Ordinal));
        return result.Order().ToArray();
    }

    private static string GuardConnection(string value)
    {
        NpgsqlConnectionStringBuilder builder;
        try { builder = new NpgsqlConnectionStringBuilder(value); }
        catch { throw new InvalidOperationException("Invalid dedicated PostgreSQL test configuration."); }
        string[] allowed = ["Host", "Port", "Database", "Username", "Password", "SSL Mode", "Include Error Detail"];
        if (builder.Keys.Cast<string>().Any(x => !allowed.Contains(x, StringComparer.OrdinalIgnoreCase))
            || builder.Host is not ("localhost" or "127.0.0.1")
            || !Regex.IsMatch(builder.Database ?? "", "^chat_rehearsal_[a-z0-9_]+$")
            || string.IsNullOrWhiteSpace(builder.Username) || string.IsNullOrWhiteSpace(builder.Password))
            throw new InvalidOperationException("PostgreSQL tests require explicit generated credentials, localhost/127.0.0.1 and a fresh chat_rehearsal_ database; additional connection options are prohibited.");
        builder.IncludeErrorDetail = false;
        builder.SslMode = SslMode.Disable; // dedicated loopback rehearsal; no certificate discovery.
        builder.Pooling = false;
        builder.Timeout = 5;
        builder.CommandTimeout = 30;
        return builder.ConnectionString;
    }

    private static string FindArtifact(string fileName)
    {
        for (var directory = new DirectoryInfo(AppContext.BaseDirectory); directory is not null; directory = directory.Parent)
        {
            var path = Path.Combine(directory.FullName, "infra", "apps-prod-01", "postgres-chat", fileName);
            if (File.Exists(path)) return path;
        }
        throw new FileNotFoundException($"Run from the repository build output so the approved SQL artifact {fileName} can be located.");
    }

    private static async Task RejectArtifact(NpgsqlConnection connection, string artifact, string expected)
    {
        var error = await Assert.ThrowsAsync<PostgresException>(() => Execute(connection, artifact));
        Assert.Equal(PostgresErrorCodes.RaiseException, error.SqlState);
        Assert.Equal(expected, error.MessageText);
        await Execute(connection, "ROLLBACK");
    }

    private static async Task Execute(NpgsqlConnection connection, string sql, string? database = null)
    {
        await using var command = new NpgsqlCommand(sql, connection);
        if (database is not null) command.Parameters.AddWithValue("database", database);
        await command.ExecuteNonQueryAsync();
    }

    private static async Task<T> Scalar<T>(NpgsqlConnection connection, string sql)
    {
        await using var command = new NpgsqlCommand(sql, connection);
        return (T)(await command.ExecuteScalarAsync())!;
    }

    private static ChatEngine Engine(CommunicationDbContext db, Actor actor) => new(db,
        new HttpContextAccessor { HttpContext = new DefaultHttpContext() }, actor,
        new ChatPolicyRegistry([new DirectoryAdapter()], [new Policy()], new ApplicationReader()),
        new NoVoiceStorage(), new NoRecipients(), Options.Create(new ChatVoiceOptions()), TimeProvider.System);

    private sealed class Actor(ChatActor value) : IChatActorResolver
    {
        public ChatActor Current { get; set; } = value;
        public Task<ChatActor?> ResolveAsync(ClaimsPrincipal principal, CancellationToken token) => Task.FromResult<ChatActor?>(Current);
    }
    private sealed class DirectoryAdapter : IChatParticipantDirectory
    {
        public string ApplicationKey => "rehearsal";
        public Task<ChatParticipant?> FindByReferenceAsync(ChatApplication app, string subject, CancellationToken token) => Task.FromResult<ChatParticipant?>(new(subject, subject, subject));
        public Task<ChatParticipant?> FindBySubjectAsync(ChatApplication app, string subject, CancellationToken token) => FindByReferenceAsync(app, subject, token);
    }
    private sealed class Policy : IChatAccessPolicy
    {
        public string ApplicationKey => "rehearsal";
        public Task<bool> CanStartDirectConversationAsync(ChatActor actor, ChatParticipant self, ChatParticipant other, CancellationToken token) => Task.FromResult(true);
        public Task<bool> IsBidirectionallyBlockedAsync(ChatApplication app, ChatParticipant self, ChatParticipant other, CancellationToken token) => Task.FromResult(false);
    }
    private sealed class ApplicationReader : IPlatformClientDescriptorReader
    {
        public Task<PlatformClientDescriptor?> FindAsync(Guid id, CancellationToken token) => Task.FromResult<PlatformClientDescriptor?>(null);
    }
    private sealed class NoRecipients : IMobileRecipientResolver
    {
        public Task<IReadOnlyList<MobileRecipientDevice>> ResolveActiveDevicesAsync(NotificationApplicationContext app, string subject, CancellationToken token) => Task.FromResult<IReadOnlyList<MobileRecipientDevice>>([]);
    }
    private sealed class NoVoiceStorage : IChatVoiceStorage
    {
        public Task<ChatVoiceUpload> PublishAsync(Stream source, string contentType, CancellationToken token) => throw new NotSupportedException();
        public Stream OpenRead(string key) => throw new NotSupportedException();
        public bool Delete(string key) => throw new NotSupportedException();
        public IReadOnlyCollection<string> EnumerateFileKeys() => throw new NotSupportedException();
        public DateTimeOffset? LastWriteTimeUtc(string key) => throw new NotSupportedException();
    }
}

public sealed class PostgresFactAttribute : FactAttribute
{
    public PostgresFactAttribute()
    {
        if (string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable("BOTGLOBAL_CHAT_TEST_POSTGRES")))
            Skip = "Parent must provision a fresh local chat_rehearsal_ PostgreSQL database and set BOTGLOBAL_CHAT_TEST_POSTGRES; no database/provider is started by tests.";
    }
}
