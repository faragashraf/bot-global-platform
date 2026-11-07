using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.Extensions.Options;

namespace BotGlobal.Communication.Application.MobileNotifications.Voip;

public sealed class NqrbApnsVoipOptions
{
    public const string SectionName = "NqrbVoip:Delivery";
    public bool Enabled { get; set; }
    public string DeploymentProfile { get; set; } = "";
    [JsonIgnore] public string TeamId { get; set; } = "";
    [JsonIgnore] public string KeyId { get; set; } = "";
    public int OfferBudgetMilliseconds { get; set; } = 1500;
    public int MaximumTargets { get; set; } = 8;
    public int JwtReuseMinutes { get; set; } = 40;
    internal bool Valid => Enabled && DeploymentProfile is "Development" or "Production" &&
        SafeId(TeamId) && SafeId(KeyId) && OfferBudgetMilliseconds is >= 100 and <= 2000 &&
        MaximumTargets is >= 1 and <= 8 && JwtReuseMinutes is >= 20 and <= 50;
    internal string Environment => DeploymentProfile == "Development" ? "sandbox" : "production";
    internal string Topic => DeploymentProfile == "Development" ? "com.botglobal.nqrb.local.voip" : "com.botglobal.nqrb.voip";
    internal string Host => DeploymentProfile == "Development" ? "api.sandbox.push.apple.com" : "api.push.apple.com";
    private static bool SafeId(string value) => value is { Length: 10 } && value.All(c => c is >= 'A' and <= 'Z' or >= '0' and <= '9');
    public override string ToString() => nameof(NqrbApnsVoipOptions);
}

// Explicit in-memory provisioning seam for a later approved secret integration. No file,
// URI, environment lookup, Apple download, or lazy key acquisition. Default is empty.
// The container owns this singleton; signing and disposal share the same lock.
public sealed class NqrbApnsSigningKey : IDisposable
{
    private readonly object sync = new();
    private ECDsa? key;
    public NqrbApnsSigningKey() { }
    public static NqrbApnsSigningKey FromPkcs8(ReadOnlySpan<byte> bytes)
    {
        var result = new NqrbApnsSigningKey();
        var imported = ECDsa.Create();
        try
        {
            imported.ImportPkcs8PrivateKey(bytes, out var consumed);
            if (consumed != bytes.Length || imported.KeySize != 256 ||
                imported.ExportParameters(false).Curve.Oid.Value != "1.2.840.10045.3.1.7")
                throw new CryptographicException();
            result.key = imported;
            return result;
        }
        catch { imported.Dispose(); return result; } // Invalid supplied material disables only this route.
    }
    [JsonIgnore] public bool IsUsable { get { lock (sync) return key is not null; } }
    internal byte[]? Sign(byte[] data)
    {
        lock (sync) return key?.SignData(data, HashAlgorithmName.SHA256, DSASignatureFormat.IeeeP1363FixedFieldConcatenation);
    }
    public void Dispose() { lock (sync) { key?.Dispose(); key = null; } }
    public override string ToString() => nameof(NqrbApnsSigningKey);
}

internal interface INqrbApnsTokenSigner
{
    bool IsReady { get; }
    string? GetToken(CancellationToken cancellationToken);
}

internal sealed class NqrbApnsTokenSigner(IOptions<NqrbApnsVoipOptions> options,
    NqrbApnsSigningKey key, TimeProvider clock) : INqrbApnsTokenSigner
{
    private readonly object sync = new();
    private string? cached;
    private long issued;
    private long highestClock;
    private bool clockFault;
    public bool IsReady
    {
        get
        {
            if (!options.Value.Valid || !key.IsUsable || Volatile.Read(ref clockFault)) return false;
            if (clock.GetUtcNow().ToUnixTimeSeconds() >= Volatile.Read(ref highestClock)) return true;
            Volatile.Write(ref clockFault, true);
            return false;
        }
    }
    public string? GetToken(CancellationToken cancellationToken)
    {
        lock (sync)
        {
            cancellationToken.ThrowIfCancellationRequested();
            if (!IsReady) return null;
            var now = clock.GetUtcNow().ToUnixTimeSeconds();
            // Fail closed on rollback rather than minting multiple provider tokens or reusing
            // a future-issued JWT. Recovery requires rebuilding this explicitly provisioned signer.
            if (now < highestClock) { clockFault = true; cached = null; return null; }
            highestClock = now;
            if (cached is not null && now - issued < options.Value.JwtReuseMinutes * 60) return cached;
            var header = Encode(JsonSerializer.SerializeToUtf8Bytes(new { alg = "ES256", kid = options.Value.KeyId }));
            var claims = Encode(JsonSerializer.SerializeToUtf8Bytes(new { iss = options.Value.TeamId, iat = now }));
            var input = header + "." + claims;
            var signature = key.Sign(Encoding.ASCII.GetBytes(input));
            if (signature is not { Length: 64 }) return null;
            cancellationToken.ThrowIfCancellationRequested();
            issued = now;
            return cached = input + "." + Encode(signature);
        }
    }
    private static string Encode(byte[] bytes) => Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
    public override string ToString() => nameof(NqrbApnsTokenSigner);
}
