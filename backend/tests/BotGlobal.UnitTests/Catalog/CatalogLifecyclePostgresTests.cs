using System.Data.Common;
using BotGlobal.Catalog.Application;
using BotGlobal.Catalog.Application.Admin;
using BotGlobal.Catalog.Contracts.Admin;
using BotGlobal.Catalog.Domain;
using BotGlobal.Catalog.Infrastructure;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;
using Npgsql;

namespace BotGlobal.UnitTests.Catalog;

public sealed class CatalogLifecyclePostgresTests
{
    private static readonly DateTimeOffset PublishedAt = new(2026, 1, 2, 3, 4, 5, TimeSpan.Zero);

    [CatalogPostgresFact]
    public async Task Lifecycle_locks_the_product_before_validating_fresh_children_and_commits_one_transition()
    {
        var cs = new NpgsqlConnectionStringBuilder(Environment.GetEnvironmentVariable("CATALOG_TEST_POSTGRES"));
        string[] allowed = ["Host", "Port", "Database", "Username", "Password", "SSL Mode"];
        Assert.All(cs.Keys.Cast<string>(), key => Assert.Contains(key, allowed, StringComparer.OrdinalIgnoreCase));
        Assert.Contains(cs.Host, new[] { "127.0.0.1", "localhost" });
        Assert.Matches("^catalog_rehearsal_[a-f0-9]{12}$", cs.Database!);
        Assert.False(string.IsNullOrEmpty(cs.Password));
        cs.Pooling = false;
        cs.SslMode = SslMode.Disable;
        cs.Timeout = 5;
        cs.CommandTimeout = 20;
        var connectionString = cs.ConnectionString;
        await using (var connection = new NpgsqlConnection(connectionString))
        {
            await connection.OpenAsync();
            await using var empty = new NpgsqlCommand("""
                SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')
                """, connection);
            Assert.Equal(0L, (long)(await empty.ExecuteScalarAsync())!);
        }

        CatalogDbContext Context(DbCommandInterceptor? interceptor = null)
        {
            var options = new DbContextOptionsBuilder<CatalogDbContext>().UseNpgsql(connectionString);
            if (interceptor is not null) options.AddInterceptors(interceptor);
            return new(options.Options);
        }

        Guid mediaId, editFirstId, publishFirstId, duplicateId;
        await using (var seed = Context())
        {
            await seed.Database.EnsureCreatedAsync();
            var media = Draft("media-alt");
            media.AddMedia(new(Guid.NewGuid(), media.Id, ProductMediaKind.Screenshot,
                "synthetic", "one", "image/png", 0, altTextEn: "Picture"));
            var edit = Draft("edit-first");
            var publish = Draft("publish-first");
            var duplicateDraft = Draft("duplicate-transition");
            seed.AddRange(media, edit, publish, duplicateDraft);
            await seed.SaveChangesAsync();
            (mediaId, editFirstId, publishFirstId, duplicateId) = (media.Id, edit.Id, publish.Id, duplicateDraft.Id);
        }

        await using (var fresh = Context())
        {
            var service = Service(fresh);
            Assert.Equal(AdminCatalogCommandFailureKind.Validation, (await service.PublishAsync(mediaId)).Failure?.Kind);
            Assert.Equal(AdminCatalogCommandFailureKind.NotFound, (await service.ArchiveAsync(Guid.NewGuid())).Failure?.Kind);
            Assert.Null(await Public(fresh).GetProductAsync(ProductCategory.App, "media-alt"));
            Assert.Null((await fresh.Products.AsNoTracking().SingleAsync(row => row.Id == mediaId)).PublishedAtUtc);
        }

        async Task<(AdminCatalogCommandResult First, AdminCatalogCommandResult Second)> Race(
            Func<AdminCatalogCommandService, Task<AdminCatalogCommandResult>> first,
            Func<AdminCatalogCommandService, Task<AdminCatalogCommandResult>> second,
            Guid id)
        {
            var holder = new WriteProbe(holdLock: true);
            var waiter = new WriteProbe(holdLock: false);
            await using var firstContext = Context(holder);
            await using var secondContext = Context(waiter);
            // An old tracked snapshot in the caller cannot authorize a stale publish or edit.
            await secondContext.Products.Include(row => row.Localizations).SingleAsync(row => row.Id == id);
            var firstTask = first(Service(firstContext));
            try
            {
                await holder.HasLock.Task.WaitAsync(TimeSpan.FromSeconds(20));
                var secondTask = second(Service(secondContext));
                await waiter.Attempted.Task.WaitAsync(TimeSpan.FromSeconds(20));
                holder.Release.TrySetResult();
                return (await firstTask, await secondTask);
            }
            finally { holder.Release.TrySetResult(); }
        }

        var editFirst = await Race(s => s.UpdateAsync(editFirstId, Edit("edit-first", incomplete: true)),
            s => s.PublishAsync(editFirstId), editFirstId);
        Assert.Null(editFirst.First.Failure);
        Assert.Equal(AdminCatalogCommandFailureKind.Validation, editFirst.Second.Failure?.Kind);
        var publishFirst = await Race(s => s.PublishAsync(publishFirstId),
            s => s.UpdateAsync(publishFirstId, Edit("publish-first", incomplete: true)), publishFirstId);
        Assert.Null(publishFirst.First.Failure);
        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, publishFirst.Second.Failure?.Kind);
        var duplicate = await Race(s => s.PublishAsync(duplicateId), s => s.PublishAsync(duplicateId), duplicateId);
        Assert.Null(duplicate.First.Failure);
        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, duplicate.Second.Failure?.Kind);

        await using (var check = Context())
        {
            var visible = await Public(check).GetProductAsync(ProductCategory.App, "publish-first");
            Assert.NotNull(visible);
            var row = await check.Products.AsNoTracking().Include(p => p.Localizations).SingleAsync(p => p.Id == publishFirstId);
            Assert.All(row.Localizations, localization => Assert.Null(localization.DisplayStatus));
            Assert.Equal(PublishedAt, row.PublishedAtUtc);
            Assert.Null(await Public(check).GetProductAsync(ProductCategory.App, "edit-first"));
            var before = await check.ProductLocalizations.AsNoTracking().Where(x => x.ProductId == editFirstId)
                .OrderBy(x => x.Language).Select(x => x.Name).ToArrayAsync();
            var invalid = Edit("edit-first", incomplete: false) with { Links = [new("support", "invalid", null, null, 0)] };
            Assert.Equal(AdminCatalogCommandFailureKind.Validation, (await Service(check).UpdateAsync(editFirstId, invalid)).Failure?.Kind);
            Assert.Equal(before, await check.ProductLocalizations.AsNoTracking().Where(x => x.ProductId == editFirstId)
                .OrderBy(x => x.Language).Select(x => x.Name).ToArrayAsync());
        }

        var archived = await Race(s => s.ArchiveAsync(duplicateId), s => s.ArchiveAsync(duplicateId), duplicateId);
        Assert.Null(archived.First.Failure);
        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, archived.Second.Failure?.Kind);
        await using var after = Context();
        Assert.Equal(PublishedAt, (await after.Products.AsNoTracking().SingleAsync(p => p.Id == duplicateId)).PublishedAtUtc);
        Assert.Null(await Public(after).GetProductAsync(ProductCategory.App, "duplicate-transition"));
        Assert.DoesNotContain(await Public(after).GetProductsAsync(null, null), p => p.Id == duplicateId);
    }

    private static AdminCatalogCommandService Service(CatalogDbContext db) => new(db, new Clock());
    private static PublicCatalogQueries Public(CatalogDbContext db) => new(db, new FixtureMediaResolver());
    private sealed class FixtureMediaResolver : IMediaUrlResolver
    {
        public string? ResolvePublicUrl(string storageProvider, string storageKey) => null;
    }
    private sealed class Clock : TimeProvider { public override DateTimeOffset GetUtcNow() => PublishedAt; }

    private static Product Draft(string slug)
    {
        var product = Product.Create(Guid.NewGuid(), slug, ProductCategory.App);
        product.SetLocalization("en", "English", "Short", "Description");
        product.SetLocalization("ar", "عربي", "مختصر", "تفاصيل");
        return product;
    }

    private static UpdateCatalogProductRequest Edit(string slug, bool incomplete) => new(slug, "app", false, 0,
        new(new("Changed", "Short", "Description", incomplete ? "Ready" : null, [], []),
            new("تعديل", "مختصر", "تفاصيل", null, [], [])), []);

    private sealed class WriteProbe(bool holdLock) : DbCommandInterceptor
    {
        public TaskCompletionSource Attempted { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource HasLock { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public TaskCompletionSource Release { get; } = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public override ValueTask<InterceptionResult<int>> NonQueryExecutingAsync(DbCommand command, CommandEventData data,
            InterceptionResult<int> result, CancellationToken token = default)
        {
            if (command.CommandText.StartsWith("UPDATE ", StringComparison.Ordinal)) Attempted.TrySetResult();
            return ValueTask.FromResult(result);
        }
        public override async ValueTask<int> NonQueryExecutedAsync(DbCommand command, CommandExecutedEventData data,
            int result, CancellationToken token = default)
        {
            if (holdLock && command.CommandText.StartsWith("UPDATE ", StringComparison.Ordinal))
            {
                HasLock.TrySetResult();
                await Release.Task.WaitAsync(TimeSpan.FromSeconds(25), token);
            }
            return result;
        }
    }

    private sealed class CatalogPostgresFactAttribute : FactAttribute
    {
        public CatalogPostgresFactAttribute()
        {
            if (string.IsNullOrWhiteSpace(Environment.GetEnvironmentVariable("CATALOG_TEST_POSTGRES")))
                Skip = "Requires a fresh local catalog_rehearsal_ PostgreSQL database.";
        }
    }
}
