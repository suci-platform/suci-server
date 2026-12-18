<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE. -->
# Changelog

## Unreleased: sign-in on the server (Drishti's thin-console design)

- Schema 0.4.0: `principal_passwords` (development and break-glass accounts; production uses the bank's OIDC provider) and
  `auth_sessions` (shared by every console instance; sign-out or deactivation ends a session everywhere at once).
- `core.identity`: `Identities`, `UserProfile` (roles, powers and `admin` are the server's decision), `AuthSession`, `Passwords`
  (PBKDF2-HMAC-SHA256, 600,000 iterations, JDK only), `Tokens` (the console's short-lived HS256 tokens; HS256 only).
- `PgIdentities`; `suci.yaml` gains `auth: { enabled, token-secret, session-hours }` (sign-in on by default; secret ≥ 32 characters).
- Schema 0.5.0, **edition keys managed in the database** (ADR-013): `key_rings` (master key references only: KMS, HSM, or LOCAL for
  development; the master key never enters the database), `edition_keys` (one AES-256 data key per Edition, or per data subject, stored
  only wrapped), `encryption_policies` (REQUIRED / OPTIONAL / NONE per node, inherited; secure default REQUIRED; loosening needs an
  approved change). `catalog_cards.protection` (ENVELOPE or NONE, fixed at publish). Personal data is always encrypted.
  `core.keys` (`Envelope`: AES-256-GCM bound to its place; `MasterKey`; `EditionKeys`) and `PgEditionKeys`: crypto-shredding wipes
  the wrapped key, refused under legal hold or without approval, and records SHREDDED on every Edition it protected.
- **Visibility windows**: an Edition (signed, fixed) and a document (`volume_windows`, bitemporal) may have an optional effective time
  and expiry. Readers see the newest Edition already effective; an expired one is hidden, never deleted, and never brings back the one
  it replaced. `reader_edition(volume, at, known_at)` answers for the Time Machine too.
- Next: the Spring Boot 3.5 server application (as Drishti's server): `/api/v1/auth/*`, `/api/v1/me`, `/api/v1/shell`, health.

## Unreleased (Sprint 1)

- F-DIR-01: `CallNumber` in `suci-core`. It parses LDAP distinguished names (RFC 4514 escapes, one attribute per RDN), writes a canonical
  text, and maps to a reversible PostgreSQL `ltree` path (root first). It also gives parent, child and contains. 17 tests.
- `db/suci-schema.sql`: the **one full schema file** (ADR-019, no migrations). It covers the Directory, bitemporal ACLs, Editions and their
  events, chunks and vectors, facts, Shelves, ontology bindings, Answer Receipts with Merkle tree heads (append-only triggers), and the cluster
  tables (members, leases with fencing tokens, the SKIP LOCKED work queue, idempotency keys, cache epochs with NOTIFY, progress events).
  All in the schema `suci` (the extensions too), never `public`, with a check that fails the build otherwise. Tested by building a fresh
  PostgreSQL 17 + pgvector database from it.

- `suci.yaml` (F-OPS-01): `SuciConfig` reads node, database, lake and cluster sections. The path is explicit (`-Dsuci.config`). Placeholders
  for secrets come from Sūci Tools' resolver. An unknown key is an error, and the password is never shown.
- The database: `Database` opens the pool with `search_path=suci` and checks `schema_info` against the schema version the server expects.
  `SchemaFile` packages `db/suci-schema.sql` and builds a database from it.
- The Directory: `DirectoryStore` adds a node under an existing parent of a type that may hold it, finds a node, and lists a subtree or children
  (ltree). When several cluster nodes add the same node at once, exactly one succeeds.
- Supply chain: a CycloneDX SBOM of the server (`suci-app/target/bom.json`, `bom.xml`) and a licence scan that fails on GPL, LGPL, AGPL or SSPL.
  Third-party licences today: Apache-2.0, BSD-2-Clause, MIT.
- Tests: 30 in `suci-core`. The database tests build a fresh PostgreSQL database from the schema file and are skipped without
  `SUCI_TEST_DB_URL`.

- `suci-persistence`: a new module for all PostgreSQL code. `Database`, `SchemaFile` and the Directory store (`PgDirectory`, implementing
  core's new `Directory` interface) moved there.
- The Graph SPI (ADR-020): the RDF model (`Term`, `Quad`), Sūci's SPARQL algebra (`QueryPlan`, `Expr`), and the provider contract
  (`GraphProvider`, `GraphStore`, `GraphReader`, `GraphWriter`, `GraphScope`, `GraphChange`, `GraphCapabilities`, `GraphPosition`).
  Providers are found with `ServiceLoader`, on the class path or as **plugins**: one folder per plugin in `graph.plugins-dir`, each in
  its own class loader. A test builds a plugin jar at test time and loads it.
- `suci.yaml`: an optional `graph` section (`provider`, default `postgres`; `plugins-dir`, absolute; and `options`). Option values are never shown.
- Schema 0.2.0: the graph tables `rdf_terms`, `rdf_graphs`, `rdf_quads` (16 hash partitions, SPO, POS and OSP indexes), `graph_outbox` and
  `graph_positions`.

- Schema 0.3.0: RBAC (F-RBAC). It adds principals, bitemporal group membership, a permission vocabulary, built-in roles,
  separation-of-duties conflicts, scoped bitemporal role assignments, maker-checker `admin_changes` (approver ≠ proposer, enforced by the
  database) and an append-only `audit_log`.

## 0.1.0-SNAPSHOT (Sprint 0, 2026-12-18)

- The skeleton: a Java 25 Maven reactor of eleven modules, on Sūci Lake 0.1.0 and Sūci Tools 0.1.0. A wiring test proves every module and
  the Lake API resolve; the enforcer requires JDK 25 and bans every Drishti artifact.
