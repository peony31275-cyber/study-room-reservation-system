-- Creates or updates the application database role: a NON-superuser login role that the backend
-- connects as. In local development the same role also runs the Flyway migrations.
--
-- Idempotent: safe to run any number of times. Every run re-applies the role attributes, the
-- password from STUDYROOM_DB_PASSWORD, and the grants below.
--
-- When it runs:
--   * automatically, when the PostgreSQL container initializes an EMPTY data volume (this
--     directory is mounted at /docker-entrypoint-initdb.d);
--   * manually, for an existing volume or after changing STUDYROOM_DB_PASSWORD:
--       docker compose exec postgres psql -v ON_ERROR_STOP=1 -U studyroom -d studyroom -f /docker-entrypoint-initdb.d/10-create-app-role.sql
--
-- The role name and password come from the container's environment (STUDYROOM_DB_USERNAME and
-- STUDYROOM_DB_PASSWORD), so this file contains no credentials.
--
-- Production: split this into two roles. A migration role owns the schema and runs Flyway. The
-- runtime role gets only CONNECT, USAGE on the schema, SELECT/INSERT/UPDATE/DELETE on tables and
-- USAGE on sequences (typically via ALTER DEFAULT PRIVILEGES), so it can't change the schema.

\set ON_ERROR_STOP on
\getenv app_role STUDYROOM_DB_USERNAME
\getenv app_password STUDYROOM_DB_PASSWORD

\if :{?app_role}
\else
    DO $$ BEGIN RAISE EXCEPTION 'STUDYROOM_DB_USERNAME is not set in the container environment'; END $$;
\endif
\if :{?app_password}
\else
    DO $$ BEGIN RAISE EXCEPTION 'STUDYROOM_DB_PASSWORD is not set in the container environment'; END $$;
\endif

-- 1. Create the role if it doesn't exist yet.
SELECT format('CREATE ROLE %I LOGIN', :'app_role')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'app_role')
\gexec

-- 2. It can log in but holds no administrative attributes; (re)set its password.
ALTER ROLE :"app_role" WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
    PASSWORD :'app_password';

-- 3. Database: only this role (and superusers) may connect. CREATE lets it create schemas and
--    trusted extensions, such as btree_gist, which the reservation constraints need in Phase 2.
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', current_database())
\gexec
SELECT format('GRANT CONNECT, CREATE ON DATABASE %I TO %I', current_database(), :'app_role')
\gexec

-- 4. Schema: Flyway creates the application tables in "public", so the role owns them and can
--    alter them in later migrations.
GRANT USAGE, CREATE ON SCHEMA public TO :"app_role";
