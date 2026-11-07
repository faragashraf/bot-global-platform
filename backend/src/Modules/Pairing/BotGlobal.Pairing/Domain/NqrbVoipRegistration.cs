namespace BotGlobal.Pairing.Domain;

// Pairing-owned storage only. No navigation to Identity entities or generic device enrollment.
public sealed class NqrbVoipRegistration
{
    public Guid Id { get; set; }
    public Guid InstallationId { get; set; }
    public Guid ApplicationId { get; set; }
    public Guid MembershipId { get; set; }
    public Guid SessionId { get; set; }
    public string SubjectId { get; set; } = "";
    public string Environment { get; set; } = "";
    public string Topic { get; set; } = "";
    public byte[] ProofDigest { get; set; } = [];
    public string TokenFingerprint { get; set; } = "";
    public string ProtectedToken { get; set; } = "";
    public long Generation { get; set; }
    // Client binding lineage survives logout/provider generation changes; never expose it.
    public string BindingOperationDigest { get; set; } = "";
    public bool HolderReleased { get; set; }
    // One bounded reservation, never an operation history. Preparation does not bind an owner.
    public long PreparationVersion { get; set; }
    public bool BindingSealed { get; set; }
    public long PreparationDeadlineUnixMs { get; set; }
    public string ProtectedPreparation { get; set; } = "";
    public long TokenGeneration { get; set; }
    public bool Active { get; set; }
    public bool TokenRejected { get; set; }
    public long RegisteredAtUnixMs { get; set; }
    public long ExpiresAtUnixMs { get; set; }
    public Guid LastOperationId { get; set; }
    public string LastOperationDigest { get; set; } = "";
}
