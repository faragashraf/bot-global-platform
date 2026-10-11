using BotGlobal.Identity.Application;
using BotGlobal.Identity.Domain;
using BotGlobal.Identity.Infrastructure.Persistence;
using Microsoft.AspNetCore.Identity;
using Microsoft.EntityFrameworkCore;

namespace BotGlobal.UnitTests.Identity;

public sealed class CallingParticipantDirectoryTests
{
    [Fact]
    public async Task List_returns_active_same_application_memberships_without_current_member()
    {
        await using var db = CreateDbContext();
        var current = Membership("nqrb", "Current");
        var first = Membership("nqrb", "Alpha");
        var second = Membership("nqrb", "Beta");
        var inactive = Membership("nqrb", "Inactive");
        inactive.Deactivate();
        var otherApplication = Membership("family-games", "Other application");
        db.ApplicationMemberships.AddRange(
            current,
            second,
            inactive,
            otherApplication,
            first);
        await db.SaveChangesAsync();
        var directory = new CallingParticipantDirectory(db);

        var result = await directory.ListCallableAsync(
            "NQRB",
            current.Id,
            CancellationToken.None);

        Assert.Collection(
            result,
            participant =>
            {
                Assert.Equal(first.Id, participant.MembershipId);
                Assert.Equal(first.DisplayName, participant.DisplayName);
                Assert.Equal("nqrb", participant.ApplicationKey);
                Assert.True(participant.IsActive);
            },
            participant =>
            {
                Assert.Equal(second.Id, participant.MembershipId);
                Assert.Equal(second.DisplayName, participant.DisplayName);
                Assert.Equal("nqrb", participant.ApplicationKey);
                Assert.True(participant.IsActive);
            });
    }

    [Fact]
    public async Task List_returns_an_empty_result_when_no_remote_member_is_callable()
    {
        await using var db = CreateDbContext();
        var current = Membership("nqrb", "Current");
        db.ApplicationMemberships.Add(current);
        await db.SaveChangesAsync();
        var directory = new CallingParticipantDirectory(db);

        var result = await directory.ListCallableAsync(
            "nqrb",
            current.Id,
            CancellationToken.None);

        Assert.Empty(result);
    }

    [Fact]
    public async Task Find_returns_active_membership_with_matching_identity_and_display()
    {
        await using var db = CreateDbContext();
        var membership = Membership("nqrb", "Callable person");
        db.ApplicationMemberships.Add(membership);
        await db.SaveChangesAsync();
        var directory = new CallingParticipantDirectory(db);

        var result = await directory.FindAsync(
            "nqrb",
            membership.Id,
            CancellationToken.None);

        Assert.NotNull(result);
        Assert.Equal(membership.Id, result.MembershipId);
        Assert.Equal(membership.DisplayName, result.DisplayName);
        Assert.Equal(membership.SubjectId, result.SubjectId);
    }

    [Fact]
    public async Task Find_returns_null_for_an_inactive_membership()
    {
        await using var db = CreateDbContext();
        var membership = Membership("test-app");
        membership.Deactivate();
        db.ApplicationMemberships.Add(membership);
        await db.SaveChangesAsync();
        var directory = new CallingParticipantDirectory(db);

        var result = await directory.FindAsync("test-app", membership.Id, CancellationToken.None);

        Assert.Null(result);
    }

    [Fact]
    public async Task Find_returns_null_for_a_membership_in_another_application()
    {
        await using var db = CreateDbContext();
        var membership = Membership("product-blue");
        db.ApplicationMemberships.Add(membership);
        await db.SaveChangesAsync();
        var directory = new CallingParticipantDirectory(db);

        var result = await directory.FindAsync("product-green", membership.Id, CancellationToken.None);

        Assert.Null(result);
    }

    [Fact]
    public async Task Search_returns_only_active_non_guest_same_application_accounts_without_private_identifiers()
    {
        await using var db = CreateDbContext();
        var current = Membership("nqrb", "Alpha Current");
        var match = Membership("nqrb", "Alpha Contact");
        var inactive = Membership("nqrb", "Alpha Inactive");
        inactive.Deactivate();
        var guest = new ApplicationMembership(
            Guid.NewGuid(),
            "nqrb",
            $"subject-{Guid.NewGuid():N}",
            "Alpha Guest",
            null,
            true,
            DateTimeOffset.Parse("2026-08-31T12:00:00Z"));
        var foreign = Membership("family-games", "Alpha Foreign");
        db.ApplicationMemberships.AddRange(current, match, inactive, guest, foreign);
        await db.SaveChangesAsync();
        var directory = new CallingAccountDirectory(db);

        var result = await directory.SearchActiveNonGuestsAsync(
            "NQRB",
            current.Id,
            "Alpha",
            1,
            10,
            CancellationToken.None);

        var item = Assert.Single(result.Items);
        Assert.Equal(match.Id, item.MembershipId);
        Assert.Equal("Alpha Contact", item.DisplayName);
    }

    [Fact]
    public async Task Lookup_rejects_guest_inactive_and_foreign_memberships()
    {
        await using var db = CreateDbContext();
        var active = Membership("nqrb", "Active");
        var inactive = Membership("nqrb", "Inactive");
        inactive.Deactivate();
        var guest = new ApplicationMembership(
            Guid.NewGuid(),
            "nqrb",
            $"subject-{Guid.NewGuid():N}",
            "Guest",
            null,
            true,
            DateTimeOffset.Parse("2026-08-31T12:00:00Z"));
        var foreign = Membership("family-games", "Foreign");
        db.ApplicationMemberships.AddRange(active, inactive, guest, foreign);
        await db.SaveChangesAsync();
        var directory = new CallingAccountDirectory(db);

        Assert.NotNull(await directory.FindActiveNonGuestAsync("nqrb", active.Id, CancellationToken.None));
        Assert.Null(await directory.FindActiveNonGuestAsync("nqrb", inactive.Id, CancellationToken.None));
        Assert.Null(await directory.FindActiveNonGuestAsync("nqrb", guest.Id, CancellationToken.None));
        Assert.Null(await directory.FindActiveNonGuestAsync("nqrb", foreign.Id, CancellationToken.None));
    }

    [Theory]
    [InlineData("person@example.test")]
    [InlineData("PeRsOn@ExAmPlE.TeSt")]
    [InlineData(" \tperson@example.test\r\n")]
    public async Task Email_search_matches_the_trimmed_full_normalized_address(string query)
    {
        await using var db = await CreateSqliteDbContextAsync();
        var user = User("Person@example.test");
        var match = UserMembership(user);
        db.Users.Add(user);
        db.ApplicationMemberships.Add(match);
        await db.SaveChangesAsync();

        var result = await new CallingAccountDirectory(db).SearchActiveNonGuestsAsync(
            " NQRB ", Guid.NewGuid(), query, 1, 10, CancellationToken.None);

        var item = Assert.Single(result.Items);
        Assert.Equal(match.Id, item.MembershipId);
        Assert.Equal(match.DisplayName, item.DisplayName);
        Assert.Equal(match.SubjectId, item.SubjectId);
        Assert.False(result.HasMore);
        using var payload = System.Text.Json.JsonDocument.Parse(System.Text.Json.JsonSerializer.Serialize(result));
        Assert.Equal(new[] { "DisplayName", "MembershipId" },
            payload.RootElement.GetProperty("Items")[0].EnumerateObject()
                .Select(property => property.Name).OrderBy(name => name));
    }

    [Theory]
    [InlineData("person")]
    [InlineData("person@")]
    [InlineData("@example.test")]
    [InlineData("person@example")]
    [InlineData("example.test")]
    [InlineData("*@example.test")]
    [InlineData("per%@example.test")]
    [InlineData("per?on@example.test")]
    [InlineData("per_on@example.test")]
    [InlineData("[person]@example.test")]
    [InlineData("Person <person@example.test>")]
    [InlineData("person @example.test")]
    [InlineData("person@example.test.invalid")]
    public async Task Email_search_does_not_expand_partial_nonemail_or_wildcard_queries(string query)
    {
        await using var db = await CreateSqliteDbContextAsync();
        var user = User("person@example.test");
        db.Users.Add(user);
        db.ApplicationMemberships.Add(UserMembership(user));
        await db.SaveChangesAsync();

        var result = await new CallingAccountDirectory(db).SearchActiveNonGuestsAsync(
            "nqrb", Guid.NewGuid(), query, 1, 10, CancellationToken.None);

        Assert.Empty(result.Items);
    }

    [Theory]
    [InlineData("*@example.test")]
    [InlineData("per%son@example.test")]
    [InlineData("per?son@example.test")]
    public async Task Email_search_rejects_wildcard_patterns_even_if_stored_as_an_address(string query)
    {
        await using var db = await CreateSqliteDbContextAsync();
        var user = User(query);
        db.Users.Add(user);
        db.ApplicationMemberships.Add(UserMembership(user));
        await db.SaveChangesAsync();

        var result = await new CallingAccountDirectory(db).SearchActiveNonGuestsAsync(
            "nqrb", Guid.NewGuid(), query, 1, 10, CancellationToken.None);

        Assert.Empty(result.Items);
    }

    [Fact]
    public async Task Email_search_treats_underscore_as_a_literal_valid_address_character()
    {
        await using var db = await CreateSqliteDbContextAsync();
        var exact = User("first_last@example.test");
        var other = User("firstXlast@example.test");
        var match = UserMembership(exact);
        db.Users.AddRange(exact, other);
        db.ApplicationMemberships.AddRange(match, UserMembership(other));
        await db.SaveChangesAsync();

        var result = await new CallingAccountDirectory(db).SearchActiveNonGuestsAsync(
            "nqrb", Guid.NewGuid(), "FIRST_LAST@example.test", 1, 10, CancellationToken.None);

        Assert.Equal(match.Id, Assert.Single(result.Items).MembershipId);
    }

    [Theory]
    [InlineData("caller")]
    [InlineData("guest")]
    [InlineData("inactive-user")]
    [InlineData("inactive-membership")]
    [InlineData("foreign-app")]
    [InlineData("missing-link")]
    public async Task Email_search_excludes_ineligible_accounts(string exclusion)
    {
        await using var db = await CreateSqliteDbContextAsync();
        // Matching normalized values deliberately exercise every filter independently.
        var eligibleUser = User("person@example.test");
        var excludedUser = User("person@example.test");
        var eligible = UserMembership(eligibleUser);
        var excluded = new ApplicationMembership(
            Guid.NewGuid(), exclusion == "foreign-app" ? "family-games" : "nqrb",
            $"subject-{Guid.NewGuid():N}", "Excluded Contact",
            exclusion == "missing-link" ? null : excludedUser.Id,
            exclusion == "guest", DateTimeOffset.UtcNow);
        if (exclusion == "inactive-user") excludedUser.Deactivate();
        if (exclusion == "inactive-membership") excluded.Deactivate();
        db.Users.Add(eligibleUser);
        db.Users.Add(excludedUser);
        db.ApplicationMemberships.AddRange(eligible, excluded);
        await db.SaveChangesAsync();

        var result = await new CallingAccountDirectory(db).SearchActiveNonGuestsAsync(
            "nqrb", exclusion == "caller" ? excluded.Id : Guid.NewGuid(),
            "PERSON@example.test", 1, 10, CancellationToken.None);

        Assert.Equal(eligible.Id, Assert.Single(result.Items).MembershipId);
    }

    [Fact]
    public async Task Name_search_preserves_partial_matching_order_paging_and_bounds_without_user_links()
    {
        await using var db = await CreateSqliteDbContextAsync();
        var members = new[]
        {
            "Contact Alpha", "Contact Alpha", "Contact Beta", "Contact Gamma", "Contact Omega"
        }.Select(name => new ApplicationMembership(
            Guid.NewGuid(), "nqrb", $"subject-{Guid.NewGuid():N}", name,
            null, false, DateTimeOffset.UtcNow)).ToArray();
        db.ApplicationMemberships.AddRange(members.Reverse());
        await db.SaveChangesAsync();
        var directory = new CallingAccountDirectory(db);
        var expected = members.OrderBy(item => item.DisplayName).ThenBy(item => item.Id)
            .Select(item => item.Id).ToArray();

        for (var page = 1; page <= 4; page++)
        {
            var result = await directory.SearchActiveNonGuestsAsync(
                " NQRB ", Guid.NewGuid(), " ontact ", page, 2, CancellationToken.None);
            Assert.Equal(expected.Skip((page - 1) * 2).Take(2), result.Items.Select(item => item.MembershipId));
            Assert.Equal(page, result.Page);
            Assert.Equal(2, result.PageSize);
            Assert.Equal(page < 3, result.HasMore);
        }

        var lowerBound = await directory.SearchActiveNonGuestsAsync(
            "nqrb", Guid.NewGuid(), "ontact", 0, 0, CancellationToken.None);
        Assert.Equal(1, lowerBound.Page);
        Assert.Equal(1, lowerBound.PageSize);
        Assert.Equal(expected[0], Assert.Single(lowerBound.Items).MembershipId);
        Assert.True(lowerBound.HasMore);
        var upperBound = await directory.SearchActiveNonGuestsAsync(
            "nqrb", Guid.NewGuid(), "ontact", 1, 100, CancellationToken.None);
        Assert.Equal(50, upperBound.PageSize);
        Assert.Equal(expected, upperBound.Items.Select(item => item.MembershipId));
        Assert.False(upperBound.HasMore);
    }

    [Fact]
    public async Task Name_search_preserves_matches_with_an_inactive_linked_user()
    {
        await using var db = await CreateSqliteDbContextAsync();
        var user = User("person@example.test");
        user.Deactivate();
        var membership = UserMembership(user);
        db.Users.Add(user);
        db.ApplicationMemberships.Add(membership);
        await db.SaveChangesAsync();

        var result = await new CallingAccountDirectory(db).SearchActiveNonGuestsAsync(
            "nqrb", Guid.NewGuid(), "Contact", 1, 10, CancellationToken.None);

        Assert.Equal(membership.Id, Assert.Single(result.Items).MembershipId);
    }

    [Fact]
    public void Email_search_translates_to_postgresql_without_opening_a_connection()
    {
        // No connection string, host, credentials, application config or query execution.
        using var db = new IdentityDbContext(new DbContextOptionsBuilder<IdentityDbContext>()
            .UseNpgsql().Options);
        var sql = new CallingAccountDirectory(db)
            .SearchActiveNonGuestsQuery("nqrb", Guid.NewGuid(), "PeRsOn@example.test", 2, 10)
            .ToQueryString();

        Assert.Contains("EXISTS", sql);
        Assert.Contains("\"NormalizedEmail\" =", sql);
        Assert.Contains("\"GlobalUserId\"", sql);
        Assert.Contains("\"IsGuest\"", sql);
        Assert.Contains("\"IsActive\"", sql);
        Assert.Contains("ORDER BY", sql);
        Assert.Contains("LIMIT", sql);
        Assert.Contains("OFFSET", sql);
        var projectionStart = sql.IndexOf("SELECT", StringComparison.Ordinal);
        var projectionEnd = sql.IndexOf("FROM", projectionStart, StringComparison.Ordinal);
        var projection = sql[projectionStart..projectionEnd];
        Assert.DoesNotContain("Email", projection);
        Assert.DoesNotContain("UserName", projection);
        Assert.DoesNotContain("GlobalUserId", projection);
        Assert.Equal(System.Data.ConnectionState.Closed, db.Database.GetDbConnection().State);
    }

    private static async Task<IdentityDbContext> CreateSqliteDbContextAsync()
    {
        var db = new IdentityDbContext(new DbContextOptionsBuilder<IdentityDbContext>()
            .UseSqlite("Data Source=:memory:").Options);
        await db.Database.OpenConnectionAsync();
        await db.Database.EnsureCreatedAsync();
        return db;
    }

    private static ApplicationUser User(string email) =>
        new(Guid.NewGuid(), $"user-{Guid.NewGuid():N}", email, "Registered Contact")
        {
            NormalizedEmail = new UpperInvariantLookupNormalizer().NormalizeEmail(email)
        };

    private static ApplicationMembership UserMembership(ApplicationUser user) =>
        new(Guid.NewGuid(), "nqrb", $"subject-{Guid.NewGuid():N}", "Registered Contact",
            user.Id, false, DateTimeOffset.UtcNow);

    private static IdentityDbContext CreateDbContext()
    {
        var options = new DbContextOptionsBuilder<IdentityDbContext>()
            .UseInMemoryDatabase($"calling-participants-{Guid.NewGuid():N}")
            .Options;
        return new IdentityDbContext(options);
    }

    private static ApplicationMembership Membership(
        string applicationKey,
        string displayName = "Participant") =>
        new(
            Guid.NewGuid(),
            applicationKey,
            $"subject-{Guid.NewGuid():N}",
            displayName,
            Guid.NewGuid(),
            false,
            DateTimeOffset.Parse("2026-08-31T12:00:00Z"));
}
