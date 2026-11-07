using BotGlobal.Catalog.Contracts.Admin;
using BotGlobal.Catalog.Domain;
using BotGlobal.Catalog.Infrastructure;
using Microsoft.Data.SqlClient;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Storage;

namespace BotGlobal.Catalog.Application.Admin;

public sealed class AdminCatalogCommandService(
    CatalogDbContext dbContext,
    TimeProvider timeProvider)
    : IAdminCatalogCommandService
{
    public async Task<AdminCatalogCommandResult> CreateAsync(
        CreateCatalogProductRequest? request,
        CancellationToken cancellationToken = default)
    {
        if (InvalidShape(request, out var shapeError))
        {
            return AdminCatalogCommandResult.Failed(
                AdminCatalogCommandFailureKind.InvalidRequest,
                shapeError);
        }

        try
        {
            var product = CreateProduct(Guid.NewGuid(), request!);
            if (await HasDuplicateIdentityAsync(dbContext, product, null, cancellationToken))
            {
                return DuplicateIdentity();
            }

            dbContext.Products.Add(product);
            await dbContext.SaveChangesAsync(cancellationToken);
            return AdminCatalogCommandResult.Success(
                AdminCatalogProductMapper.ToDetail(product));
        }
        catch (CatalogDomainException exception)
        {
            return DomainValidation(exception);
        }
        catch (DbUpdateException exception) when (IsUniqueConstraintViolation(exception))
        {
            return DuplicateIdentity();
        }
    }

    public async Task<AdminCatalogCommandResult> UpdateAsync(
        Guid id,
        UpdateCatalogProductRequest? request,
        CancellationToken cancellationToken = default)
    {
        if (InvalidShape(request, out var shapeError))
        {
            return AdminCatalogCommandResult.Failed(
                AdminCatalogCommandFailureKind.InvalidRequest,
                shapeError);
        }

        return await MutateAsync(id, PublicationStatus.Draft, async (context, product) =>
        {
            var existingLinks = product.Links.ToArray();
            ApplyRequest(product, request!, updateIdentity: true);
            if (await HasDuplicateIdentityAsync(context, product, product.Id, cancellationToken))
                return DuplicateIdentity();

            context.ProductLinks.RemoveRange(existingLinks);
            context.ProductLinks.AddRange(product.Links);
            return null;
        }, cancellationToken);
    }

    public Task<AdminCatalogCommandResult> PublishAsync(Guid id, CancellationToken cancellationToken = default) =>
        MutateAsync(id, PublicationStatus.Draft, (_, product) =>
        {
            product.Publish(timeProvider.GetUtcNow());
            return Task.FromResult<AdminCatalogCommandResult?>(null);
        }, cancellationToken, "The product does not satisfy the catalog rules required for publication.");

    public Task<AdminCatalogCommandResult> ArchiveAsync(Guid id, CancellationToken cancellationToken = default) =>
        MutateAsync(id, PublicationStatus.Published, (_, product) =>
        {
            product.Archive();
            return Task.FromResult<AdminCatalogCommandResult?>(null);
        }, cancellationToken);

    private async Task<AdminCatalogCommandResult> MutateAsync(
        Guid id,
        PublicationStatus requiredStatus,
        Func<CatalogDbContext, Product, Task<AdminCatalogCommandResult?>> mutate,
        CancellationToken cancellationToken,
        string? validationDetail = null)
    {
        // A caller can retain a tracked draft across requests. Re-read the entire
        // aggregate after the write lock in a fresh identity map on relational stores.
        await using var writer = dbContext.Database.IsRelational() ? dbContext.CreateCommandContext() : null;
        var context = writer ?? dbContext;
        var outer = dbContext.Database.CurrentTransaction;
        if (writer is not null && outer is not null)
        {
            writer.Database.SetDbConnection(dbContext.Database.GetDbConnection());
            await writer.Database.UseTransactionAsync(outer.GetDbTransaction(), cancellationToken);
        }
        await using var transaction = writer is not null && outer is null
            ? await writer.Database.BeginTransactionAsync(cancellationToken)
            : null;

        if (writer is not null)
        {
            // All three writers lock this row before reading its children. This also
            // serializes edits that change only a translation or a link with publication.
            var locked = await context.Products
                .Where(product => product.Id == id && product.PublicationStatus == requiredStatus)
                .ExecuteUpdateAsync(set => set.SetProperty(
                    product => product.PublicationStatus, product => product.PublicationStatus), cancellationToken);
            if (locked == 0)
                return await context.Products.AnyAsync(product => product.Id == id, cancellationToken)
                    ? LifecycleConflict("The product is no longer in the required publication state.")
                    : NotFound();
        }

        var product = await FindProductAsync(context, id, cancellationToken);
        if (product is null) return NotFound();
        if (product.PublicationStatus != requiredStatus)
            return LifecycleConflict("The product is no longer in the required publication state.");

        try
        {
            var failure = await mutate(context, product);
            if (failure is not null) return failure;

            await context.SaveChangesAsync(cancellationToken);
            if (transaction is not null) await transaction.CommitAsync(cancellationToken);
            return AdminCatalogCommandResult.Success(AdminCatalogProductMapper.ToDetail(product));
        }
        catch (CatalogDomainException exception)
        {
            return validationDetail is not null
                ? AdminCatalogCommandResult.Failed(AdminCatalogCommandFailureKind.Validation, validationDetail)
                : DomainValidation(exception);
        }
        catch (DbUpdateException exception) when (IsUniqueConstraintViolation(exception))
        {
            return DuplicateIdentity();
        }
    }

    private static Product CreateProduct(
        Guid id,
        IAdminCatalogProductWriteRequest request)
    {
        var product = Product.Create(
            id,
            request.Slug,
            ParseCategory(request.Category),
            request.SortOrder);
        ApplyRequest(product, request, updateIdentity: false);
        return product;
    }

    private static void ApplyRequest(
        Product product,
        IAdminCatalogProductWriteRequest request,
        bool updateIdentity)
    {
        if (updateIdentity)
        {
            product.ChangeSlug(request.Slug);
            product.ChangeCategory(ParseCategory(request.Category));
            product.SetSortOrder(request.SortOrder);
        }

        product.SetFeatured(request.Featured);
        SetLocalization(product, "en", request.Localizations.En);
        SetLocalization(product, "ar", request.Localizations.Ar);
        product.ReplaceLinks(request.Links.Select(link => new ProductLink(
            Guid.NewGuid(),
            product.Id,
            ParseLinkType(link.Type),
            link.Url,
            link.SortOrder,
            link.LabelEn,
            link.LabelAr)));
    }

    private static void SetLocalization(
        Product product,
        string language,
        CatalogProductLocalizationRequest localization) =>
        product.SetLocalization(
            language,
            localization.Name,
            localization.ShortDescription,
            localization.Description,
            localization.DisplayStatus,
            localization.Platforms,
            localization.Technologies);

    private static async Task<bool> HasDuplicateIdentityAsync(
        CatalogDbContext dbContext,
        Product product,
        Guid? excludedId,
        CancellationToken cancellationToken) =>
        await dbContext.Products
            .AsNoTracking()
            .AnyAsync(candidate =>
                    candidate.Category == product.Category &&
                    candidate.Slug == product.Slug &&
                    (!excludedId.HasValue || candidate.Id != excludedId.Value),
                cancellationToken);

    private static async Task<Product?> FindProductAsync(
        CatalogDbContext dbContext,
        Guid id,
        CancellationToken cancellationToken) =>
        await dbContext.Products
            .Include(candidate => candidate.Localizations)
            .Include(candidate => candidate.Links)
            .Include(candidate => candidate.Media)
            .AsSplitQuery()
            .SingleOrDefaultAsync(candidate => candidate.Id == id, cancellationToken);

    private static bool InvalidShape(
        IAdminCatalogProductWriteRequest? request,
        out string detail)
    {
        if (request is null)
        {
            detail = "A catalog product request body is required.";
            return true;
        }

        if (request.Localizations is null ||
            request.Localizations.En is null ||
            request.Localizations.Ar is null)
        {
            detail = "English and Arabic localizations are required.";
            return true;
        }

        if (request.Localizations.En.Platforms is null ||
            request.Localizations.En.Technologies is null ||
            request.Localizations.Ar.Platforms is null ||
            request.Localizations.Ar.Technologies is null)
        {
            detail = "Localization platforms and technologies must be arrays.";
            return true;
        }

        if (request.Links is null || request.Links.Any(link => link is null))
        {
            detail = "Links must be an array of complete link objects.";
            return true;
        }

        detail = string.Empty;
        return false;
    }

    private static ProductCategory ParseCategory(string category) =>
        category?.Trim().ToLowerInvariant() switch
        {
            "app" => ProductCategory.App,
            "game" => ProductCategory.Game,
            "program" => ProductCategory.Program,
            _ => throw new CatalogDomainException("Product category must be app, game, or program.")
        };

    private static ProductLinkType ParseLinkType(string type) =>
        type?.Trim().ToLowerInvariant() switch
        {
            "support" => ProductLinkType.Support,
            "privacy" => ProductLinkType.Privacy,
            "store" => ProductLinkType.Store,
            "download" => ProductLinkType.Download,
            "website" => ProductLinkType.Website,
            _ => throw new CatalogDomainException("Product link type is not supported.")
        };

    private static AdminCatalogCommandResult DuplicateIdentity() =>
        AdminCatalogCommandResult.Failed(
            AdminCatalogCommandFailureKind.Conflict,
            "A catalog product already uses this category and slug.");

    private static AdminCatalogCommandResult NotFound() =>
        AdminCatalogCommandResult.Failed(
            AdminCatalogCommandFailureKind.NotFound,
            "No catalog product matches the requested identifier.");

    private static AdminCatalogCommandResult LifecycleConflict(string detail) =>
        AdminCatalogCommandResult.Failed(
            AdminCatalogCommandFailureKind.Conflict,
            detail);

    private static AdminCatalogCommandResult DomainValidation(CatalogDomainException exception) =>
        AdminCatalogCommandResult.Failed(
            AdminCatalogCommandFailureKind.Validation,
            exception.Message);

    private static bool IsUniqueConstraintViolation(DbUpdateException exception) =>
        exception.InnerException is SqlException { Number: 2601 or 2627 }
            or Npgsql.PostgresException { SqlState: Npgsql.PostgresErrorCodes.UniqueViolation, ConstraintName: "UX_Products_Category_Slug" };
}
