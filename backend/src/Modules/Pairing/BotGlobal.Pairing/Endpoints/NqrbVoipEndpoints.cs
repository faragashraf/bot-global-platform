using BotGlobal.Contracts.Communication;
using BotGlobal.Contracts.Mobile;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.AspNetCore.Routing;

namespace BotGlobal.Pairing.Endpoints;

internal static class NqrbVoipEndpoints
{
    internal static IEndpointRouteBuilder MapNqrbVoipEndpoints(this IEndpointRouteBuilder endpoints)
    {
        var group = endpoints.MapGroup("/api/mobile/nqrb/voip/registrations")
            .RequireAuthorization(ApplicationIdentityPolicies.For(BotGlobalApplications.Nqrb))
            .RequireRateLimiting(PairingModule.NqrbVoipRateLimitPolicy);
        group.MapPut("", async ([FromBody] PutNqrbVoipRegistration request, HttpContext context,
            [FromServices] INqrbVoipSessionEligibility eligibility,
            [FromServices] INqrbVoipRegistrations service, CancellationToken ct) =>
        {
            var session = await eligibility.AuthenticateAsync(context.User,
                context.Items[PresenceConnectionCredential.HttpContextItemKey] as PresenceConnectionCredential, ct);
            return session is null ? Results.Unauthorized() : ToResult(await service.PutAsync(session, request, ct));
        });
        group.MapDelete("", async ([FromBody] DeleteNqrbVoipRegistration request, HttpContext context,
            [FromServices] INqrbVoipSessionEligibility eligibility,
            [FromServices] INqrbVoipRegistrations service, CancellationToken ct) =>
        {
            var session = await eligibility.AuthenticateAsync(context.User,
                context.Items[PresenceConnectionCredential.HttpContextItemKey] as PresenceConnectionCredential, ct);
            return session is null ? Results.Unauthorized() : ToResult(await service.DeleteAsync(session, request, ct));
        });
        group.MapPost("/reconcile", async ([FromBody] ReconcileNqrbVoipRegistration request, HttpContext context,
            [FromServices] INqrbVoipSessionEligibility eligibility,
            [FromServices] INqrbVoipRegistrations service, CancellationToken ct) =>
        {
            var session = await eligibility.AuthenticateAsync(context.User,
                context.Items[PresenceConnectionCredential.HttpContextItemKey] as PresenceConnectionCredential, ct);
            if (session is null) return Results.Unauthorized();
            var result = await service.ReconcileAsync(session, request, ct);
            return result.Status == NqrbVoipRegistrationStatus.Success
                ? Results.Ok(result.State) : ToResult(new(result.Status));
        });
        group.MapPost("/transfer/prepare", async ([FromBody] PrepareNqrbVoipTransfer request, HttpContext context,
            [FromServices] INqrbVoipSessionEligibility eligibility,
            [FromServices] INqrbVoipRegistrations service, CancellationToken ct) =>
        {
            var session = await eligibility.AuthenticateAsync(context.User,
                context.Items[PresenceConnectionCredential.HttpContextItemKey] as PresenceConnectionCredential, ct);
            if (session is null) return Results.Unauthorized();
            var result = await service.PrepareTransferAsync(session, request, ct);
            return result.Status == NqrbVoipRegistrationStatus.Success
                ? Results.Ok(result.Preparation) : ToResult(new(result.Status));
        });
        group.MapPost("/transfer", async ([FromBody] TransferNqrbVoipRegistration request, HttpContext context,
            [FromServices] INqrbVoipSessionEligibility eligibility,
            [FromServices] INqrbVoipRegistrations service, CancellationToken ct) =>
        {
            var session = await eligibility.AuthenticateAsync(context.User,
                context.Items[PresenceConnectionCredential.HttpContextItemKey] as PresenceConnectionCredential, ct);
            return session is null ? Results.Unauthorized() : ToResult(await service.TransferAsync(session, request, ct));
        });
        return endpoints;
    }
    private static IResult ToResult(NqrbVoipRegistrationResult result) => result.Status switch
    {
        NqrbVoipRegistrationStatus.Success => Results.Ok(result.Receipt),
        NqrbVoipRegistrationStatus.Invalid => Results.BadRequest(),
        NqrbVoipRegistrationStatus.Ineligible => Results.Unauthorized(),
        NqrbVoipRegistrationStatus.Conflict => Results.Conflict(),
        _ => Results.StatusCode(StatusCodes.Status503ServiceUnavailable)
    };
}
