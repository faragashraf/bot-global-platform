using BotGlobal.Catalog.Application;
using BotGlobal.Catalog.Application.Admin;
using BotGlobal.Catalog.Contracts.Admin;
using BotGlobal.Catalog.Domain;
using BotGlobal.Catalog.Infrastructure;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Diagnostics;

namespace BotGlobal.UnitTests.Catalog;

public sealed class AdminCatalogCommandServiceTests
{
    [Fact]
    public async Task Create_stores_a_draft_with_bilingual_content_and_links()
    {
        await using var context = CreateContext();
        var request = CreateRequest("new-product", links: [ValidLink()]);

        var result = await CreateService(context).CreateAsync(request);

        Assert.Null(result.Failure);
        Assert.NotNull(result.Product);
        Assert.Equal("Draft", result.Product.PublicationStatus);
        Assert.Null(result.Product.PublishedAtUtc);
        Assert.False(result.Product.Featured);

        var product = await context.Products
            .Include(candidate => candidate.Localizations)
            .Include(candidate => candidate.Links)
            .SingleAsync();
        Assert.Equal(PublicationStatus.Draft, product.PublicationStatus);
        Assert.Null(product.PublishedAtUtc);
        Assert.Equal("English name", product.Localizations.Single(item => item.Language == "en").Name);
        Assert.Equal("الاسم العربي", product.Localizations.Single(item => item.Language == "ar").Name);
        Assert.Equal("https://example.com/support", Assert.Single(product.Links).Url.TrimEnd('/'));
    }

    [Fact]
    public async Task Create_returns_conflict_for_duplicate_category_and_slug()
    {
        await using var context = CreateContext();
        context.Add(CreateDomainProduct("duplicate", ProductCategory.App));
        await context.SaveChangesAsync();

        var result = await CreateService(context)
            .CreateAsync(CreateRequest("duplicate"));

        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, result.Failure?.Kind);
        Assert.Single(context.Products);
    }

    [Theory]
    [InlineData("Invalid Slug", false)]
    [InlineData("valid-slug", true)]
    public async Task Create_rejects_domain_invalid_draft_data(string slug, bool featured)
    {
        await using var context = CreateContext();

        var result = await CreateService(context)
            .CreateAsync(CreateRequest(slug, featured));

        Assert.Equal(AdminCatalogCommandFailureKind.Validation, result.Failure?.Kind);
        Assert.Empty(context.Products);
    }

    [Fact]
    public async Task Create_rejects_malformed_and_duplicate_links()
    {
        await using var malformedContext = CreateContext();
        var malformed = await CreateService(malformedContext).CreateAsync(
            CreateRequest("malformed-link", links: [ValidLink() with { Url = "not-a-url" }]));

        await using var duplicateContext = CreateContext();
        var duplicateLink = ValidLink();
        var duplicate = await CreateService(duplicateContext).CreateAsync(
            CreateRequest("duplicate-links", links: [duplicateLink, duplicateLink]));

        Assert.Equal(AdminCatalogCommandFailureKind.Validation, malformed.Failure?.Kind);
        Assert.Equal(AdminCatalogCommandFailureKind.Validation, duplicate.Failure?.Kind);
        Assert.Empty(malformedContext.Products);
        Assert.Empty(duplicateContext.Products);
    }

    [Fact]
    public async Task Update_replaces_draft_content_and_links_without_changing_lifecycle()
    {
        await using var context = CreateContext();
        var product = CreateDomainProduct("old-product", ProductCategory.App);
        product.ReplaceLinks([
            new ProductLink(
                Guid.NewGuid(),
                product.Id,
                ProductLinkType.Support,
                "https://example.com/old",
                0)
        ]);
        context.Add(product);
        await context.SaveChangesAsync();
        var originalStatus = product.PublicationStatus;
        var originalPublishedAt = product.PublishedAtUtc;
        context.ChangeTracker.Clear();

        var result = await CreateService(context).UpdateAsync(
            product.Id,
            UpdateRequest("updated-product", ProductCategory.Game, [ValidLink()]));

        Assert.Null(result.Failure);
        var updated = await context.Products
            .Include(candidate => candidate.Localizations)
            .Include(candidate => candidate.Links)
            .SingleAsync();
        Assert.Equal("updated-product", updated.Slug);
        Assert.Equal(ProductCategory.Game, updated.Category);
        Assert.Equal(7, updated.SortOrder);
        Assert.Equal("Updated English", updated.Localizations.Single(item => item.Language == "en").Name);
        Assert.Equal("العربية المحدثة", updated.Localizations.Single(item => item.Language == "ar").Name);
        Assert.Equal("https://example.com/support", Assert.Single(updated.Links).Url.TrimEnd('/'));
        Assert.Equal(originalStatus, updated.PublicationStatus);
        Assert.Equal(originalPublishedAt, updated.PublishedAtUtc);
    }

    [Fact]
    public async Task Update_returns_not_found_for_missing_product()
    {
        await using var context = CreateContext();

        var result = await CreateService(context)
            .UpdateAsync(Guid.NewGuid(), UpdateRequest("missing", ProductCategory.App));

        Assert.Equal(AdminCatalogCommandFailureKind.NotFound, result.Failure?.Kind);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Update_rejects_published_and_archived_products(bool archive)
    {
        await using var context = CreateContext();
        var product = CreateDomainProduct("lifecycle-product", ProductCategory.App);
        product.Publish(DateTimeOffset.UtcNow);
        if (archive)
        {
            product.Archive();
        }

        context.Add(product);
        await context.SaveChangesAsync();
        var status = product.PublicationStatus;

        var result = await CreateService(context).UpdateAsync(
            product.Id,
            UpdateRequest("changed", ProductCategory.Game));

        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, result.Failure?.Kind);
        Assert.Equal("lifecycle-product", product.Slug);
        Assert.Equal(status, product.PublicationStatus);
    }

    [Fact]
    public async Task Publish_transitions_draft_with_fixed_timestamp_and_one_save()
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);
        var product = CreateDomainProduct("publish-draft", ProductCategory.App);
        context.Add(product);
        await context.SaveChangesAsync();
        counter.Reset();
        var publishedAt = new DateTimeOffset(2026, 8, 12, 9, 30, 0, TimeSpan.Zero);

        var result = await CreateService(context, publishedAt).PublishAsync(product.Id);

        Assert.Null(result.Failure);
        Assert.Equal(PublicationStatus.Published, product.PublicationStatus);
        Assert.Equal(publishedAt, product.PublishedAtUtc);
        Assert.Equal("Published", result.Product?.PublicationStatus);
        Assert.Equal(publishedAt, result.Product?.PublishedAtUtc);
        Assert.Equal(1, counter.SaveCount);
    }

    [Fact]
    public async Task Publish_returns_not_found_without_persisting()
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);

        var result = await CreateService(context).PublishAsync(Guid.NewGuid());

        Assert.Equal(AdminCatalogCommandFailureKind.NotFound, result.Failure?.Kind);
        Assert.Equal(0, counter.SaveCount);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Publish_rejects_published_and_archived_products(bool archive)
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);
        var product = CreateDomainProduct("publish-conflict", ProductCategory.App);
        product.Publish(DateTimeOffset.UtcNow);
        if (archive)
        {
            product.Archive();
        }

        context.Add(product);
        await context.SaveChangesAsync();
        counter.Reset();

        var result = await CreateService(context).PublishAsync(product.Id);

        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, result.Failure?.Kind);
        Assert.Equal(0, counter.SaveCount);
    }

    [Fact]
    public async Task Publish_maps_domain_validation_without_exposing_domain_detail()
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);
        var product = Product.Create(Guid.NewGuid(), "invalid-publish", ProductCategory.App);
        product.SetLocalization("en", "English", "English short", "English description");
        context.Add(product);
        await context.SaveChangesAsync();
        counter.Reset();

        var result = await CreateService(context).PublishAsync(product.Id);

        Assert.Equal(AdminCatalogCommandFailureKind.Validation, result.Failure?.Kind);
        Assert.DoesNotContain("English and Arabic", result.Failure!.Detail);
        Assert.Equal(PublicationStatus.Draft, product.PublicationStatus);
        Assert.Equal(0, counter.SaveCount);
    }

    [Fact]
    public async Task Publish_maps_incomplete_display_status_to_validation_and_keeps_draft()
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);
        var request = CreateRequest("incomplete-display-status");
        request = request with
        {
            Localizations = request.Localizations with
            {
                En = request.Localizations.En with { DisplayStatus = "Available" },
                Ar = request.Localizations.Ar with { DisplayStatus = null }
            }
        };
        var commands = CreateService(context);
        var created = await commands.CreateAsync(request);
        counter.Reset();

        var result = await commands.PublishAsync(created.Product!.Id);

        Assert.Equal(AdminCatalogCommandFailureKind.Validation, result.Failure?.Kind);
        Assert.Equal(0, counter.SaveCount);
        var product = await context.Products.SingleAsync();
        Assert.Equal(PublicationStatus.Draft, product.PublicationStatus);
        Assert.Null(product.PublishedAtUtc);
    }

    [Fact]
    public async Task Archive_transitions_published_and_persists_once()
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);
        var product = CreateDomainProduct("archive-published", ProductCategory.Game);
        product.Publish(DateTimeOffset.UtcNow, isFeatured: true);
        context.Add(product);
        await context.SaveChangesAsync();
        counter.Reset();

        var result = await CreateService(context).ArchiveAsync(product.Id);

        Assert.Null(result.Failure);
        Assert.Equal(PublicationStatus.Archived, product.PublicationStatus);
        Assert.False(product.IsFeatured);
        Assert.Equal("Archived", result.Product?.PublicationStatus);
        Assert.Equal(1, counter.SaveCount);
    }

    [Fact]
    public async Task Archive_returns_not_found_without_persisting()
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);

        var result = await CreateService(context).ArchiveAsync(Guid.NewGuid());

        Assert.Equal(AdminCatalogCommandFailureKind.NotFound, result.Failure?.Kind);
        Assert.Equal(0, counter.SaveCount);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task Archive_rejects_draft_and_archived_products(bool archived)
    {
        var counter = new SaveChangesCounter();
        await using var context = CreateContext(counter);
        var product = CreateDomainProduct("archive-conflict", ProductCategory.Program);
        if (archived)
        {
            product.Publish(DateTimeOffset.UtcNow);
            product.Archive();
        }

        context.Add(product);
        await context.SaveChangesAsync();
        counter.Reset();

        var result = await CreateService(context).ArchiveAsync(product.Id);

        Assert.Equal(AdminCatalogCommandFailureKind.Conflict, result.Failure?.Kind);
        Assert.Equal(0, counter.SaveCount);
    }

    [Fact]
    public async Task Lifecycle_commands_update_public_visibility_and_keep_archived_in_admin()
    {
        await using var context = CreateContext();
        var product = CreateDomainProduct("visibility-product", ProductCategory.App);
        context.Add(product);
        await context.SaveChangesAsync();
        var commands = CreateService(context);
        var publicQueries = new PublicCatalogQueries(context, new EmptyMediaUrlResolver());

        await commands.PublishAsync(product.Id);
        Assert.Contains(
            await publicQueries.GetProductsAsync(ProductCategory.App, null),
            item => item.Id == product.Id);

        await commands.ArchiveAsync(product.Id);
        Assert.DoesNotContain(
            await publicQueries.GetProductsAsync(ProductCategory.App, null),
            item => item.Id == product.Id);
        var admin = await new AdminCatalogQueryService(context)
            .GetProductsAsync(null, null, null, null);
        Assert.Contains(
            admin.Items,
            item => item.Id == product.Id && item.PublicationStatus == "Archived");
    }

    private static CatalogDbContext CreateContext(SaveChangesCounter? counter = null)
    {
        var options = new DbContextOptionsBuilder<CatalogDbContext>()
            .UseInMemoryDatabase($"catalog-admin-commands-{Guid.NewGuid()}");
        if (counter is not null)
        {
            options.AddInterceptors(counter);
        }

        return new CatalogDbContext(options.Options);
    }

    private static AdminCatalogCommandService CreateService(
        CatalogDbContext context,
        DateTimeOffset? now = null) =>
        new(context, new FixedTimeProvider(now ?? DateTimeOffset.UtcNow));

    private static CreateCatalogProductRequest CreateRequest(
        string slug,
        bool featured = false,
        IReadOnlyList<CatalogProductLinkRequest>? links = null) =>
        new(
            slug,
            "app",
            featured,
            3,
            Localizations("English name", "الاسم العربي"),
            links ?? []);

    private static UpdateCatalogProductRequest UpdateRequest(
        string slug,
        ProductCategory category,
        IReadOnlyList<CatalogProductLinkRequest>? links = null) =>
        new(
            slug,
            category.ToString().ToLowerInvariant(),
            false,
            7,
            Localizations("Updated English", "العربية المحدثة"),
            links ?? []);

    private static CatalogProductLocalizationsRequest Localizations(
        string englishName,
        string arabicName) =>
        new(
            new CatalogProductLocalizationRequest(
                englishName,
                "English short description",
                "English description",
                "Draft",
                ["Web", "Windows"],
                [".NET", "Angular"]),
            new CatalogProductLocalizationRequest(
                arabicName,
                "وصف عربي مختصر",
                "الوصف العربي",
                "مسودة",
                ["الويب", "ويندوز"],
                ["دوت نت", "أنجولار"]));

    private static CatalogProductLinkRequest ValidLink() =>
        new("support", "https://example.com/support", "Support", "الدعم", 1);

    private static Product CreateDomainProduct(string slug, ProductCategory category)
    {
        var product = Product.Create(Guid.NewGuid(), slug, category);
        product.SetLocalization("en", "English", "English short", "English description");
        product.SetLocalization("ar", "العربية", "وصف مختصر", "الوصف العربي");
        return product;
    }

    private sealed class FixedTimeProvider(DateTimeOffset now) : TimeProvider
    {
        public override DateTimeOffset GetUtcNow() => now;
    }

    private sealed class EmptyMediaUrlResolver : IMediaUrlResolver
    {
        public string? ResolvePublicUrl(string storageProvider, string storageKey) => null;
    }

    private sealed class SaveChangesCounter : SaveChangesInterceptor
    {
        public int SaveCount { get; private set; }

        public void Reset() => SaveCount = 0;

        public override InterceptionResult<int> SavingChanges(
            DbContextEventData eventData,
            InterceptionResult<int> result)
        {
            SaveCount++;
            return result;
        }

        public override ValueTask<InterceptionResult<int>> SavingChangesAsync(
            DbContextEventData eventData,
            InterceptionResult<int> result,
            CancellationToken cancellationToken = default)
        {
            SaveCount++;
            return ValueTask.FromResult(result);
        }
    }
}
