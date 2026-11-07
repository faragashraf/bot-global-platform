using BotGlobal.Catalog.Application.Admin;
using BotGlobal.Catalog.Contracts.Admin;
using BotGlobal.Catalog.Domain;
using BotGlobal.Catalog.Endpoints;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.DependencyInjection;

namespace BotGlobal.UnitTests.Catalog;

public sealed class AdminCatalogEndpointsTests
{
    [Fact]
    public async Task Admin_catalog_routes_require_administrator_policy()
    {
        await using var host = await CreateHostAsync(
            new StubAdminCatalogQueries(),
            new StubAdminCatalogCommands());
        var endpoints = host.App.Services
            .GetServices<EndpointDataSource>()
            .SelectMany(source => source.Endpoints)
            .OfType<RouteEndpoint>()
            .ToArray();

        AssertProtectedEndpoint(endpoints, "/api/admin/catalog/products", HttpMethods.Get);
        AssertProtectedEndpoint(endpoints, "/api/admin/catalog/products", HttpMethods.Post);
        AssertProtectedEndpoint(endpoints, "/api/admin/catalog/products/{id:guid}", HttpMethods.Get);
        AssertProtectedEndpoint(endpoints, "/api/admin/catalog/products/{id:guid}", HttpMethods.Put);
        AssertProtectedEndpoint(endpoints, "/api/admin/catalog/products/{id:guid}/publish", HttpMethods.Post);
        AssertProtectedEndpoint(endpoints, "/api/admin/catalog/products/{id:guid}/archive", HttpMethods.Post);
    }

    [Fact]
    public void Write_contracts_do_not_accept_lifecycle_fields()
    {
        var lifecycleProperties = new[] { "PublicationStatus", "PublishedAtUtc" };

        Assert.DoesNotContain(
            typeof(CreateCatalogProductRequest).GetProperties(),
            property => lifecycleProperties.Contains(property.Name));
        Assert.DoesNotContain(
            typeof(UpdateCatalogProductRequest).GetProperties(),
            property => lifecycleProperties.Contains(property.Name));
    }

    [Theory]
    [InlineData("publish")]
    [InlineData("archive")]
    public async Task Lifecycle_routes_map_missing_products_to_problem_details(string action)
    {
        var commands = new StubAdminCatalogCommands
        {
            PublishResult = MissingResult(),
            ArchiveResult = MissingResult()
        };
        await using var host = await CreateHostAsync(
            new StubAdminCatalogQueries(),
            commands);

        var response = await host.Client.PostAsync(
            $"/api/admin/catalog/products/{Guid.NewGuid()}/{action}",
            null);

        Assert.Equal(StatusCodes.Status404NotFound, (int)response.StatusCode);
        Assert.Equal("application/problem+json", response.Content.Headers.ContentType?.MediaType);
    }

    [Theory]
    [InlineData("publish")]
    [InlineData("archive")]
    public async Task Lifecycle_routes_map_transition_conflicts(string action)
    {
        var conflict = AdminCatalogCommandResult.Failed(
            AdminCatalogCommandFailureKind.Conflict,
            "Lifecycle transition is not allowed.");
        var commands = new StubAdminCatalogCommands
        {
            PublishResult = conflict,
            ArchiveResult = conflict
        };
        await using var host = await CreateHostAsync(
            new StubAdminCatalogQueries(),
            commands);

        var response = await host.Client.PostAsync(
            $"/api/admin/catalog/products/{Guid.NewGuid()}/{action}",
            null);

        Assert.Equal(StatusCodes.Status409Conflict, (int)response.StatusCode);
        Assert.Equal("application/problem+json", response.Content.Headers.ContentType?.MediaType);
    }

    [Fact]
    public async Task Publish_route_maps_domain_validation_to_unprocessable_entity()
    {
        var commands = new StubAdminCatalogCommands
        {
            PublishResult = AdminCatalogCommandResult.Failed(
                AdminCatalogCommandFailureKind.Validation,
                "Product is not ready for publication.")
        };
        await using var host = await CreateHostAsync(
            new StubAdminCatalogQueries(),
            commands);

        var response = await host.Client.PostAsync(
            $"/api/admin/catalog/products/{Guid.NewGuid()}/publish",
            null);

        Assert.Equal(StatusCodes.Status422UnprocessableEntity, (int)response.StatusCode);
        Assert.Equal("application/problem+json", response.Content.Headers.ContentType?.MediaType);
    }

    private static void AssertProtectedEndpoint(
        IReadOnlyCollection<RouteEndpoint> endpoints,
        string pattern,
        string method)
    {
        var endpoint = Assert.Single(endpoints, candidate =>
            candidate.RoutePattern.RawText == pattern &&
            candidate.Metadata.GetRequiredMetadata<HttpMethodMetadata>().HttpMethods.Contains(method));
        var authorization = endpoint.Metadata.GetOrderedMetadata<IAuthorizeData>();

        Assert.Contains(authorization, data => data.Policy == "Administrator");
        Assert.DoesNotContain(endpoint.Metadata, metadata => metadata is IAllowAnonymous);
    }

    private static async Task<TestHost> CreateHostAsync(
        IAdminCatalogQueryService queries,
        IAdminCatalogCommandService commands)
    {
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        builder.Services.AddSingleton(queries);
        builder.Services.AddSingleton(commands);
        builder.Services.AddAuthorization(options =>
            options.AddPolicy("Administrator", policy =>
                policy.RequireAssertion(_ => true)));

        var app = builder.Build();
        app.UseAuthorization();
        app.MapAdminCatalogEndpoints();
        await app.StartAsync();
        return new TestHost(app, app.GetTestClient());
    }

    private sealed class StubAdminCatalogQueries : IAdminCatalogQueryService
    {
        public Task<AdminCatalogProductDetailDto?> GetProductAsync(
            Guid id,
            CancellationToken cancellationToken = default) =>
            Task.FromResult<AdminCatalogProductDetailDto?>(null);

        public Task<AdminCatalogProductsResponse> GetProductsAsync(
            string? search,
            ProductCategory? category,
            PublicationStatus? status,
            bool? featured,
            CancellationToken cancellationToken = default) =>
            Task.FromResult(new AdminCatalogProductsResponse([], 0));
    }

    private sealed class StubAdminCatalogCommands : IAdminCatalogCommandService
    {
        public AdminCatalogCommandResult PublishResult { get; init; } = MissingResult();
        public AdminCatalogCommandResult ArchiveResult { get; init; } = MissingResult();

        public Task<AdminCatalogCommandResult> CreateAsync(
            CreateCatalogProductRequest? request,
            CancellationToken cancellationToken = default) =>
            Task.FromResult(AdminCatalogCommandResult.Failed(
                AdminCatalogCommandFailureKind.InvalidRequest,
                "Not used by route metadata tests."));

        public Task<AdminCatalogCommandResult> UpdateAsync(
            Guid id,
            UpdateCatalogProductRequest? request,
            CancellationToken cancellationToken = default) =>
            Task.FromResult(AdminCatalogCommandResult.Failed(
                AdminCatalogCommandFailureKind.InvalidRequest,
                "Not used by route metadata tests."));

        public Task<AdminCatalogCommandResult> PublishAsync(
            Guid id,
            CancellationToken cancellationToken = default) =>
            Task.FromResult(PublishResult);

        public Task<AdminCatalogCommandResult> ArchiveAsync(
            Guid id,
            CancellationToken cancellationToken = default) =>
            Task.FromResult(ArchiveResult);
    }

    private sealed class TestHost : IAsyncDisposable
    {
        public TestHost(WebApplication app, HttpClient client)
        {
            App = app;
            Client = client;
        }

        public WebApplication App { get; }
        public HttpClient Client { get; }

        public async ValueTask DisposeAsync()
        {
            Client.Dispose();
            await App.DisposeAsync();
        }
    }

    private static AdminCatalogCommandResult MissingResult() =>
        AdminCatalogCommandResult.Failed(
            AdminCatalogCommandFailureKind.NotFound,
            "No catalog product matches the requested identifier.");
}
