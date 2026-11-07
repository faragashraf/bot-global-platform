using BotGlobal.Catalog.Domain;
using Microsoft.EntityFrameworkCore;

namespace BotGlobal.Catalog.Infrastructure;

// The catalog uses the same fields and invariants on both providers. Only the
// SQL Server-specific column types, predicates and expressions need alternatives.
internal static class PostgreSqlCatalogModel
{
    internal static void Configure(ModelBuilder model)
    {
        var products = model.Entity<Product>();
        products.Property(x => x.PublishedAtUtc).HasColumnType("timestamp with time zone");
        products.ToTable("Products", CatalogDbContext.Schema, table =>
        {
            table.HasCheckConstraint("CK_Products_Category", """ "Category" IN ('app','game','program') """);
            table.HasCheckConstraint("CK_Products_PublicationStatus", """ "PublicationStatus" IN ('Draft','Published','Archived') """);
            table.HasCheckConstraint("CK_Products_FeaturedPublished", """ NOT "IsFeatured" OR "PublicationStatus" = 'Published' """);
            table.HasCheckConstraint("CK_Products_SortOrder", """ "SortOrder" >= 0 """);
            table.HasCheckConstraint("CK_Products_Slug", """ "Slug" COLLATE "C" ~ '^[a-z0-9]+(-[a-z0-9]+)*$' """);
        });

        var localizations = model.Entity<ProductLocalization>();
        localizations.Property(x => x.Description).HasColumnType("text");
        localizations.Property(x => x.Platforms).HasColumnType("text").HasDefaultValueSql("'[]'");
        localizations.Property(x => x.Technologies).HasColumnType("text").HasDefaultValueSql("'[]'");
        localizations.ToTable("ProductLocalizations", CatalogDbContext.Schema, table =>
        {
            table.HasCheckConstraint("CK_ProductLocalizations_Language", """ "Language" IN ('en','ar') """);
            table.HasCheckConstraint("CK_ProductLocalizations_PlatformsJson", """ jsonb_typeof("PlatformsJson"::jsonb) = 'array' """);
            table.HasCheckConstraint("CK_ProductLocalizations_TechnologiesJson", """ jsonb_typeof("TechnologiesJson"::jsonb) = 'array' """);
        });

        var links = model.Entity<ProductLink>();
        // Escape literal backslashes before converting the URL bytes using PostgreSQL's
        // immutable escape decoder. This preserves exact URL identity in the unique index.
        links.Property<byte[]>("UrlHash").HasColumnType("bytea")
            .HasComputedColumnSql("""sha256(decode(replace("Url", chr(92), chr(92) || chr(92)), 'escape'))""", stored: true);
        links.ToTable("ProductLinks", CatalogDbContext.Schema, table =>
        {
            table.HasCheckConstraint("CK_ProductLinks_Type", """ "Type" IN ('support','privacy','store','download','website') """);
            table.HasCheckConstraint("CK_ProductLinks_SortOrder", """ "SortOrder" >= 0 """);
        });

        var media = model.Entity<ProductMedia>();
        media.HasIndex(x => x.ProductId).HasFilter(""" "Kind" = 'hero' """);
        media.ToTable("ProductMedia", CatalogDbContext.Schema, table =>
        {
            table.HasCheckConstraint("CK_ProductMedia_Kind", """ "Kind" IN ('hero','screenshot') """);
            table.HasCheckConstraint("CK_ProductMedia_SortOrder", """ "SortOrder" >= 0 """);
            table.HasCheckConstraint("CK_ProductMedia_ByteLength", """ "ByteLength" >= 0 """);
            table.HasCheckConstraint("CK_ProductMedia_Width", """ "Width" > 0 """);
            table.HasCheckConstraint("CK_ProductMedia_Height", """ "Height" > 0 """);
        });

        var releases = model.Entity<ProductRelease>();
        releases.Property(x => x.ReleasedAtUtc).HasColumnType("timestamp with time zone");
        releases.Property(x => x.NotesEn).HasColumnType("text");
        releases.Property(x => x.NotesAr).HasColumnType("text");
        releases.ToTable("ProductReleases", CatalogDbContext.Schema, table =>
        {
            table.HasCheckConstraint("CK_ProductReleases_PublicationStatus", """ "PublicationStatus" IN ('Draft','Published','Archived') """);
            table.HasCheckConstraint("CK_ProductReleases_SortOrder", """ "SortOrder" >= 0 """);
        });
    }
}
