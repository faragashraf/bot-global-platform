using BotGlobal.Pairing.Domain;
using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Metadata.Builders;

namespace BotGlobal.Pairing.Infrastructure.Persistence.Configurations;

internal sealed class NqrbVoipRegistrationConfiguration : IEntityTypeConfiguration<NqrbVoipRegistration>
{
    public void Configure(EntityTypeBuilder<NqrbVoipRegistration> b)
    {
        b.ToTable("NqrbVoipRegistrations", "pairing");
        b.HasKey(x => x.Id);
        b.Property(x => x.SubjectId).HasMaxLength(160).IsRequired();
        b.Property(x => x.Environment).HasMaxLength(16).IsRequired();
        b.Property(x => x.Topic).HasMaxLength(100).IsRequired();
        b.Property(x => x.ProofDigest).HasMaxLength(32).IsRequired();
        b.Property(x => x.TokenFingerprint).HasMaxLength(64).IsRequired();
        b.Property(x => x.ProtectedToken).HasMaxLength(2048).IsRequired();
        b.Property(x => x.LastOperationDigest).HasMaxLength(64).IsRequired();
        b.Property(x => x.BindingOperationDigest).HasMaxLength(64).IsRequired();
        b.Property(x => x.Generation).IsConcurrencyToken();
        b.Property(x => x.PreparationVersion).IsConcurrencyToken();
        b.Property(x => x.ProtectedPreparation).HasMaxLength(4096).IsRequired();
        b.HasIndex(x => new { x.Environment, x.Topic, x.InstallationId }).IsUnique()
            .HasDatabaseName("UX_NqrbVoip_Installation");
        b.HasIndex(x => new { x.Environment, x.Topic, x.TokenFingerprint }).IsUnique()
            .HasDatabaseName("UX_NqrbVoip_Token");
        b.HasIndex(x => new { x.ApplicationId, x.SubjectId, x.Active })
            .HasDatabaseName("IX_NqrbVoip_Recipient");
    }
}

internal sealed class NqrbVoipOfferClaimConfiguration : IEntityTypeConfiguration<NqrbVoipOfferClaim>
{
    public void Configure(EntityTypeBuilder<NqrbVoipOfferClaim> b)
    {
        b.ToTable("NqrbVoipOfferClaims", "pairing");
        b.HasKey(x => x.Id);
        b.HasIndex(x => new { x.CallId, x.RegistrationId, x.Generation }).IsUnique()
            .HasDatabaseName("UX_NqrbVoip_Offer");
        b.HasIndex(x => x.PruneAfterUnixMs).HasDatabaseName("IX_NqrbVoip_ClaimPrune");
        b.HasOne<NqrbVoipRegistration>().WithMany().HasForeignKey(x => x.RegistrationId)
            .OnDelete(DeleteBehavior.Cascade);
    }
}
