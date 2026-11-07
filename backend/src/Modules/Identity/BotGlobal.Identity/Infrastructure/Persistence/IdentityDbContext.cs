using System.Security.Cryptography;
using BotGlobal.Identity.Domain;
using Microsoft.AspNetCore.Identity;
using Microsoft.AspNetCore.Identity.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore;

namespace BotGlobal.Identity.Infrastructure.Persistence;

public sealed class IdentityDbContext(
    DbContextOptions<IdentityDbContext> options)
    : IdentityDbContext<
        ApplicationUser,
        IdentityRole<Guid>,
        Guid>(options)
{
    public DbSet<ApplicationMembership> ApplicationMemberships => Set<ApplicationMembership>();

    public DbSet<MobileApplicationSession> MobileApplicationSessions => Set<MobileApplicationSession>();

    public DbSet<ApplicationAccountDeletionRequest> AccountDeletionRequests => Set<ApplicationAccountDeletionRequest>();

    public DbSet<MobileVersionPolicy> MobileVersionPolicies => Set<MobileVersionPolicy>();

    public override int SaveChanges() => SaveChanges(true);

    public override int SaveChanges(bool acceptAllChangesOnSuccess)
    {
        StampPostgreSqlRequestVersions();
        return base.SaveChanges(acceptAllChangesOnSuccess);
    }

    public override Task<int> SaveChangesAsync(CancellationToken cancellationToken = default) =>
        SaveChangesAsync(true, cancellationToken);

    public override Task<int> SaveChangesAsync(bool acceptAllChangesOnSuccess, CancellationToken cancellationToken = default)
    {
        cancellationToken.ThrowIfCancellationRequested();
        StampPostgreSqlRequestVersions();
        return base.SaveChangesAsync(acceptAllChangesOnSuccess, cancellationToken);
    }

    private void StampPostgreSqlRequestVersions()
    {
        if (!Database.IsNpgsql()) return;
        ChangeTracker.DetectChanges();
        foreach (var entry in ChangeTracker.Entries<ApplicationAccountDeletionRequest>()
            .Where(x => x.State is EntityState.Added or EntityState.Modified))
        {
            // Never change OriginalValue: stale UPDATE/DELETE must continue to fail.
            entry.Property(x => x.RowVersion).CurrentValue = RandomNumberGenerator.GetBytes(32);
        }
    }

    protected override void OnModelCreating(
        ModelBuilder builder)
    {
        base.OnModelCreating(builder);

        var isPostgreSql = Database.ProviderName?.Contains(
            "Npgsql",
            StringComparison.OrdinalIgnoreCase) == true;

        builder.HasDefaultSchema("identity");

        builder.Entity<ApplicationUser>(
            entity =>
            {
                entity.ToTable(
                    "Users",
                    "identity");

                entity.Property(x => x.DisplayName)
                    .HasMaxLength(200)
                    .IsRequired();

                entity.Property(x => x.IsActive)
                    .IsRequired();

                var createdAtUtc = entity.Property(x => x.CreatedAtUtc)
                    .IsRequired();

                if (!isPostgreSql)
                {
                    createdAtUtc.HasColumnType("datetimeoffset");
                }
            });

        builder.Entity<IdentityRole<Guid>>()
            .ToTable("Roles", "identity");

        builder.Entity<IdentityUserRole<Guid>>()
            .ToTable("UserRoles", "identity");

        builder.Entity<IdentityUserClaim<Guid>>()
            .ToTable("UserClaims", "identity");

        builder.Entity<IdentityUserLogin<Guid>>()
            .ToTable("UserLogins", "identity");

        builder.Entity<IdentityRoleClaim<Guid>>()
            .ToTable("RoleClaims", "identity");

        builder.Entity<IdentityUserToken<Guid>>()
            .ToTable("UserTokens", "identity");

        builder.ApplyConfiguration(new ApplicationMembershipConfiguration(isPostgreSql));
        builder.ApplyConfiguration(new MobileApplicationSessionConfiguration());
        builder.ApplyConfiguration(new ApplicationAccountDeletionRequestConfiguration());
        builder.ApplyConfiguration(new MobileVersionPolicyConfiguration());
        if (isPostgreSql)
        {
            // PostgreSQL has no SQL Server-style bytea generator. Keep the existing physical
            // column and original-value CAS; supply a new token at the unit-of-work boundary.
            builder.Entity<ApplicationAccountDeletionRequest>().Property(x => x.RowVersion)
                .ValueGeneratedNever().IsConcurrencyToken();
        }
    }
}
