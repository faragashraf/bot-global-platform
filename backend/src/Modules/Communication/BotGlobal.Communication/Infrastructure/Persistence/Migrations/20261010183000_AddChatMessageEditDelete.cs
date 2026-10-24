using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace BotGlobal.Communication.Infrastructure.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class AddChatMessageEditDelete : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            if (ActiveProvider != "Npgsql.EntityFrameworkCore.PostgreSQL")
                throw new NotSupportedException("Chat activation targets PostgreSQL only. Use the reviewed chat-only SQL artifact; do not apply the legacy migration chain.");

            migrationBuilder.AddColumn<DateTimeOffset>(
                name: "EditedAtUtc",
                schema: "communication",
                table: "ChatMessages",
                type: "timestamp with time zone",
                nullable: true);

            migrationBuilder.AddColumn<DateTimeOffset>(
                name: "DeletedAtUtc",
                schema: "communication",
                table: "ChatMessages",
                type: "timestamp with time zone",
                nullable: true);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            if (ActiveProvider != "Npgsql.EntityFrameworkCore.PostgreSQL")
                throw new NotSupportedException("Chat activation targets PostgreSQL only. Use the reviewed chat-only SQL artifact; do not apply the legacy migration chain.");

            migrationBuilder.DropColumn(
                name: "EditedAtUtc",
                schema: "communication",
                table: "ChatMessages");

            migrationBuilder.DropColumn(
                name: "DeletedAtUtc",
                schema: "communication",
                table: "ChatMessages");
        }
    }
}
