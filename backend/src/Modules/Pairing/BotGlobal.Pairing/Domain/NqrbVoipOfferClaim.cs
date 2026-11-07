namespace BotGlobal.Pairing.Domain;

public sealed class NqrbVoipOfferClaim
{
    public Guid Id { get; set; }
    public Guid CallId { get; set; }
    public Guid RegistrationId { get; set; }
    public long Generation { get; set; }
    public long DeadlineUnixMs { get; set; }
    public long PruneAfterUnixMs { get; set; }
    public bool SendStarted { get; set; }
}
