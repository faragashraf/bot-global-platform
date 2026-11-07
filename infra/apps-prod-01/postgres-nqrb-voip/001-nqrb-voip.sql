-- REVIEW ARTIFACT ONLY. NOT APPLIED. PostgreSQL / Pairing-owned additive resource.
-- A separately approved deployment must supply BOTH session settings before this script:
--   botglobal.expected_database = the exact approved target database name
--   botglobal.nqrb_voip_ddl_approval = '001-nqrb-voip-reviewed'
-- No default target, connection string, credentials, EF history or startup migration.
-- Keep NqrbVoip:Registration:Enabled false until schema + durable encrypted
-- DataProtection keyring + stable external 32-byte fingerprint HMAC key are approved.
-- DataProtection keys must survive restarts/replicas and be encrypted externally.
-- Never rotate the fingerprint key without a separately reviewed data migration.
-- After approved provisioning set StorageProvisioned=true and retain it on rollback,
-- independently of Enabled. Account deletion must still purge these tables when disabled.
-- Rollback: before COMMIT any failure rolls back this entire artifact. After commit,
-- disable the feature, drain dispatch, back up these two tables and seek explicit
-- destructive rollback approval before dropping claims, then registrations. Do not
-- remove shared pairing schema/history or replay unrelated migrations.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';
SET LOCAL search_path = pg_catalog;

DO $guard$
DECLARE expected text := current_setting('botglobal.expected_database', true);
BEGIN
    IF current_setting('server_version_num')::integer < 140000
       OR expected IS NULL OR expected = '' OR expected <> current_database()
       OR expected IN ('postgres', 'template0', 'template1')
       OR current_setting('botglobal.nqrb_voip_ddl_approval', true) IS DISTINCT FROM '001-nqrb-voip-reviewed'
       OR to_regnamespace('pairing') IS NULL THEN
        RAISE EXCEPTION 'NQRB VoIP DDL target/provider/schema approval guard failed';
    END IF;
    IF (to_regclass('pairing."NqrbVoipRegistrations"') IS NULL)
       <> (to_regclass('pairing."NqrbVoipOfferClaims"') IS NULL) THEN
        RAISE EXCEPTION 'Partial NQRB VoIP schema; stop for explicit recovery review';
    END IF;
    -- Reapply may validate but must never repair a pre-existing partial installation.
    -- Check completeness BEFORE any CREATE INDEX IF NOT EXISTS statement.
    IF to_regclass('pairing."NqrbVoipRegistrations"') IS NOT NULL AND EXISTS (
        SELECT 1 FROM (VALUES
            ('NqrbVoipRegistrations','PK_NqrbVoipRegistrations'),
            ('NqrbVoipOfferClaims','PK_NqrbVoipOfferClaims'),
            ('NqrbVoipRegistrations','UX_NqrbVoip_Installation'),
            ('NqrbVoipRegistrations','UX_NqrbVoip_Token'),
            ('NqrbVoipRegistrations','IX_NqrbVoip_Recipient'),
            ('NqrbVoipOfferClaims','UX_NqrbVoip_Offer'),
            ('NqrbVoipOfferClaims','IX_NqrbVoip_ClaimPrune'),
            ('NqrbVoipOfferClaims','IX_NqrbVoipOfferClaims_RegistrationId')
        ) AS required(table_name,index_name)
        WHERE NOT EXISTS (SELECT 1 FROM pg_indexes i WHERE i.schemaname='pairing'
            AND i.tablename=required.table_name AND i.indexname=required.index_name)
    ) THEN RAISE EXCEPTION 'Partial NQRB VoIP indexes; stop for explicit recovery review'; END IF;
END $guard$;

CREATE TABLE IF NOT EXISTS pairing."NqrbVoipRegistrations" (
    "Id" uuid NOT NULL,
    "InstallationId" uuid NOT NULL,
    "ApplicationId" uuid NOT NULL,
    "MembershipId" uuid NOT NULL,
    "SessionId" uuid NOT NULL,
    "SubjectId" character varying(160) NOT NULL,
    "Environment" character varying(16) NOT NULL,
    "Topic" character varying(100) NOT NULL,
    "ProofDigest" bytea NOT NULL,
    "TokenFingerprint" character varying(64) NOT NULL,
    "ProtectedToken" character varying(2048) NOT NULL,
    "Generation" bigint NOT NULL,
    "BindingOperationDigest" character varying(64) NOT NULL,
    "HolderReleased" boolean NOT NULL,
    "PreparationVersion" bigint NOT NULL,
    "BindingSealed" boolean NOT NULL,
    "PreparationDeadlineUnixMs" bigint NOT NULL,
    "ProtectedPreparation" character varying(4096) NOT NULL,
    "TokenGeneration" bigint NOT NULL,
    "Active" boolean NOT NULL,
    "TokenRejected" boolean NOT NULL,
    "RegisteredAtUnixMs" bigint NOT NULL,
    "ExpiresAtUnixMs" bigint NOT NULL,
    "LastOperationId" uuid NOT NULL,
    "LastOperationDigest" character varying(64) NOT NULL,
    CONSTRAINT "PK_NqrbVoipRegistrations" PRIMARY KEY ("Id")
);
CREATE TABLE IF NOT EXISTS pairing."NqrbVoipOfferClaims" (
    "Id" uuid NOT NULL,
    "CallId" uuid NOT NULL,
    "RegistrationId" uuid NOT NULL,
    "Generation" bigint NOT NULL,
    "DeadlineUnixMs" bigint NOT NULL,
    "PruneAfterUnixMs" bigint NOT NULL,
    "SendStarted" boolean NOT NULL,
    CONSTRAINT "PK_NqrbVoipOfferClaims" PRIMARY KEY ("Id"),
    CONSTRAINT "FK_NqrbVoipOfferClaims_NqrbVoipRegistrations_RegistrationId"
        FOREIGN KEY ("RegistrationId") REFERENCES pairing."NqrbVoipRegistrations" ("Id") ON DELETE CASCADE
);
CREATE UNIQUE INDEX IF NOT EXISTS "UX_NqrbVoip_Installation" ON pairing."NqrbVoipRegistrations" ("Environment", "Topic", "InstallationId");
CREATE UNIQUE INDEX IF NOT EXISTS "UX_NqrbVoip_Token" ON pairing."NqrbVoipRegistrations" ("Environment", "Topic", "TokenFingerprint");
CREATE INDEX IF NOT EXISTS "IX_NqrbVoip_Recipient" ON pairing."NqrbVoipRegistrations" ("ApplicationId", "SubjectId", "Active");
CREATE UNIQUE INDEX IF NOT EXISTS "UX_NqrbVoip_Offer" ON pairing."NqrbVoipOfferClaims" ("CallId", "RegistrationId", "Generation");
CREATE INDEX IF NOT EXISTS "IX_NqrbVoip_ClaimPrune" ON pairing."NqrbVoipOfferClaims" ("PruneAfterUnixMs");
-- EF's FK index convention adds this independently of the offer uniqueness index.
CREATE INDEX IF NOT EXISTS "IX_NqrbVoipOfferClaims_RegistrationId" ON pairing."NqrbVoipOfferClaims" ("RegistrationId");

-- IF NOT EXISTS alone is unsafe: exact shape/constraint/index verification is mandatory
-- on both first apply and reapply. A conflicting definition aborts, never repairs itself.
DO $verify$
DECLARE mismatch boolean;
BEGIN
    WITH expected(table_name, column_name, data_type) AS (VALUES
        ('NqrbVoipRegistrations','Id','uuid'), ('NqrbVoipRegistrations','InstallationId','uuid'),
        ('NqrbVoipRegistrations','ApplicationId','uuid'), ('NqrbVoipRegistrations','MembershipId','uuid'),
        ('NqrbVoipRegistrations','SessionId','uuid'), ('NqrbVoipRegistrations','SubjectId','character varying(160)'),
        ('NqrbVoipRegistrations','Environment','character varying(16)'), ('NqrbVoipRegistrations','Topic','character varying(100)'),
        ('NqrbVoipRegistrations','ProofDigest','bytea'), ('NqrbVoipRegistrations','TokenFingerprint','character varying(64)'),
        ('NqrbVoipRegistrations','ProtectedToken','character varying(2048)'), ('NqrbVoipRegistrations','Generation','bigint'),
        ('NqrbVoipRegistrations','BindingOperationDigest','character varying(64)'),
        ('NqrbVoipRegistrations','HolderReleased','boolean'), ('NqrbVoipRegistrations','TokenGeneration','bigint'),
        ('NqrbVoipRegistrations','PreparationVersion','bigint'), ('NqrbVoipRegistrations','BindingSealed','boolean'),
        ('NqrbVoipRegistrations','PreparationDeadlineUnixMs','bigint'), ('NqrbVoipRegistrations','ProtectedPreparation','character varying(4096)'),
        ('NqrbVoipRegistrations','Active','boolean'), ('NqrbVoipRegistrations','TokenRejected','boolean'), ('NqrbVoipRegistrations','RegisteredAtUnixMs','bigint'),
        ('NqrbVoipRegistrations','ExpiresAtUnixMs','bigint'), ('NqrbVoipRegistrations','LastOperationId','uuid'),
        ('NqrbVoipRegistrations','LastOperationDigest','character varying(64)'),
        ('NqrbVoipOfferClaims','Id','uuid'), ('NqrbVoipOfferClaims','CallId','uuid'),
        ('NqrbVoipOfferClaims','RegistrationId','uuid'), ('NqrbVoipOfferClaims','Generation','bigint'),
        ('NqrbVoipOfferClaims','DeadlineUnixMs','bigint'), ('NqrbVoipOfferClaims','PruneAfterUnixMs','bigint'),
        ('NqrbVoipOfferClaims','SendStarted','boolean')
    ), actual AS (
        SELECT c.relname::text table_name, a.attname::text column_name, format_type(a.atttypid,a.atttypmod) data_type,
               a.attnotnull, a.atthasdef, a.attidentity, a.attgenerated
        FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace JOIN pg_attribute a ON a.attrelid=c.oid
        WHERE n.nspname='pairing' AND c.relname IN ('NqrbVoipRegistrations','NqrbVoipOfferClaims')
          AND a.attnum>0 AND NOT a.attisdropped
    ) SELECT EXISTS(SELECT 1 FROM expected e FULL JOIN actual a USING(table_name,column_name)
        WHERE e.data_type IS DISTINCT FROM a.data_type OR NOT a.attnotnull OR a.atthasdef
          OR a.attidentity<>'' OR a.attgenerated<>'') INTO mismatch;
    IF mismatch THEN RAISE EXCEPTION 'NQRB VoIP column shape conflict'; END IF;

    IF EXISTS (SELECT 1 FROM pg_class WHERE oid IN ('pairing."NqrbVoipRegistrations"'::regclass,
        'pairing."NqrbVoipOfferClaims"'::regclass) AND (relkind<>'r' OR relrowsecurity OR relispartition))
       OR EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid IN ('pairing."NqrbVoipRegistrations"'::regclass,
        'pairing."NqrbVoipOfferClaims"'::regclass) AND NOT tgisinternal) THEN
        RAISE EXCEPTION 'NQRB VoIP relation/trigger conflict';
    END IF;

    WITH expected(table_name, definition) AS (VALUES
        ('NqrbVoipRegistrations','PRIMARY KEY ("Id")'),
        ('NqrbVoipOfferClaims','PRIMARY KEY ("Id")'),
        ('NqrbVoipOfferClaims','FOREIGN KEY ("RegistrationId") REFERENCES pairing."NqrbVoipRegistrations"("Id") ON DELETE CASCADE')
    ), actual AS (
        SELECT r.relname::text table_name, pg_get_constraintdef(c.oid) definition
        FROM pg_constraint c JOIN pg_class r ON r.oid=c.conrelid
        WHERE c.conrelid IN ('pairing."NqrbVoipRegistrations"'::regclass,'pairing."NqrbVoipOfferClaims"'::regclass)
          AND c.contype <> 'n'
    ) SELECT EXISTS((SELECT * FROM expected EXCEPT ALL SELECT * FROM actual) UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)) INTO mismatch;
    IF mismatch THEN RAISE EXCEPTION 'NQRB VoIP constraint conflict'; END IF;

    -- PostgreSQL 18 records NOT NULL as contype=n and introduces conenforced.
    -- to_jsonb avoids referencing a nonexistent catalog column on PostgreSQL 14..17.
    -- https://www.postgresql.org/docs/18/catalog-pg-constraint.html
    IF EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conrelid IN
        ('pairing."NqrbVoipRegistrations"'::regclass,'pairing."NqrbVoipOfferClaims"'::regclass)
        AND (NOT c.convalidated OR c.condeferrable OR c.condeferred
            OR (current_setting('server_version_num')::integer >= 180000
                AND (to_jsonb(c)->>'conenforced') IS DISTINCT FROM 'true'))) THEN
        RAISE EXCEPTION 'NQRB VoIP constraint validation/enforcement conflict';
    END IF;
    IF current_setting('server_version_num')::integer >= 180000 THEN
        WITH expected AS (
            SELECT a.attrelid, a.attnum FROM pg_attribute a WHERE a.attrelid IN
                ('pairing."NqrbVoipRegistrations"'::regclass,'pairing."NqrbVoipOfferClaims"'::regclass)
                AND a.attnum>0 AND NOT a.attisdropped AND a.attnotnull
        ), actual AS (
            SELECT c.conrelid attrelid, c.conkey[1] attnum FROM pg_constraint c
            WHERE c.conrelid IN ('pairing."NqrbVoipRegistrations"'::regclass,'pairing."NqrbVoipOfferClaims"'::regclass)
                AND c.contype='n' AND cardinality(c.conkey)=1
        ) SELECT EXISTS((SELECT * FROM expected EXCEPT ALL SELECT * FROM actual) UNION ALL
            (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)) INTO mismatch;
        IF mismatch OR EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conrelid IN
            ('pairing."NqrbVoipRegistrations"'::regclass,'pairing."NqrbVoipOfferClaims"'::regclass)
            AND c.contype='n' AND (cardinality(c.conkey) IS DISTINCT FROM 1 OR c.conbin IS NOT NULL)) THEN
            RAISE EXCEPTION 'NQRB VoIP NOT NULL catalog conflict';
        END IF;
    END IF;

    WITH expected(indexname, indexdef) AS (VALUES
        ('PK_NqrbVoipRegistrations','CREATE UNIQUE INDEX "PK_NqrbVoipRegistrations" ON pairing."NqrbVoipRegistrations" USING btree ("Id")'),
        ('PK_NqrbVoipOfferClaims','CREATE UNIQUE INDEX "PK_NqrbVoipOfferClaims" ON pairing."NqrbVoipOfferClaims" USING btree ("Id")'),
        ('UX_NqrbVoip_Installation','CREATE UNIQUE INDEX "UX_NqrbVoip_Installation" ON pairing."NqrbVoipRegistrations" USING btree ("Environment", "Topic", "InstallationId")'),
        ('UX_NqrbVoip_Token','CREATE UNIQUE INDEX "UX_NqrbVoip_Token" ON pairing."NqrbVoipRegistrations" USING btree ("Environment", "Topic", "TokenFingerprint")'),
        ('IX_NqrbVoip_Recipient','CREATE INDEX "IX_NqrbVoip_Recipient" ON pairing."NqrbVoipRegistrations" USING btree ("ApplicationId", "SubjectId", "Active")'),
        ('UX_NqrbVoip_Offer','CREATE UNIQUE INDEX "UX_NqrbVoip_Offer" ON pairing."NqrbVoipOfferClaims" USING btree ("CallId", "RegistrationId", "Generation")'),
        ('IX_NqrbVoip_ClaimPrune','CREATE INDEX "IX_NqrbVoip_ClaimPrune" ON pairing."NqrbVoipOfferClaims" USING btree ("PruneAfterUnixMs")'),
        ('IX_NqrbVoipOfferClaims_RegistrationId','CREATE INDEX "IX_NqrbVoipOfferClaims_RegistrationId" ON pairing."NqrbVoipOfferClaims" USING btree ("RegistrationId")')
    ), actual AS (SELECT indexname::text, indexdef FROM pg_indexes WHERE schemaname='pairing'
        AND tablename IN ('NqrbVoipRegistrations','NqrbVoipOfferClaims'))
    SELECT EXISTS((SELECT * FROM expected EXCEPT SELECT * FROM actual) UNION ALL
        (SELECT * FROM actual EXCEPT SELECT * FROM expected)) INTO mismatch;
    IF mismatch OR EXISTS (SELECT 1 FROM pg_index WHERE indrelid IN
        ('pairing."NqrbVoipRegistrations"'::regclass,'pairing."NqrbVoipOfferClaims"'::regclass)
        AND (NOT indisvalid OR NOT indisready)) THEN RAISE EXCEPTION 'NQRB VoIP index conflict'; END IF;
END $verify$;
COMMIT;
