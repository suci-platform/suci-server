---
# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
product: Sūci Server
summary: The Java 25 back end of the Sūci platform. Directory, ingestion, query, graph, trust, records and the MCP server.
java: 25
depends-on: [Sūci Lake 0.1.0, Sūci Tools 0.1.0]
status: Sprint 0 skeleton
licence: proprietary (LICENSE)
---

<p align="center"><picture><source media="(prefers-color-scheme: dark)" srcset="brand/suci_server-logo.svg"><img src="brand/suci_server-logo-light.svg" alt="Sūci Server" width="330"></picture></p>

# Sūci Server

**Every answer has a Call Number.** Sūci Server is the Java 25 back end of the [Sūci platform](https://github.com/suci-platform). It holds the
Card Catalog, writes immutable Editions to Sūci Lake, answers hybrid and graph queries under each reader's Library Card, and signs every
answer with an Answer Receipt. Agents reach it through its MCP server, which is written in Java.

The design is in the [product document](https://github.com/suci-platform/suci-docs/blob/main/product/Suci_Product_Document.md) (section 8). The delivery schedule is in the [sprint plan](https://github.com/suci-platform/suci-docs/blob/main/product/Suci_Sprint_Plan.md).

## Modules

| Module | Package | Responsibility |
|---|---|---|
| `suci-core` | `com.ash.suci.core` | Call Numbers (LDAP DN in ltree), the Library Card, bitemporal ACLs, ethical walls. |
| `suci-graph-spi` | `com.ash.suci.graph` | The Graph SPI: the RDF model, the query algebra and the provider contract (PostgreSQL by default; Neptune and SPARQL stores by configuration). |
| `suci-persistence` | `com.ash.suci.persistence` | All PostgreSQL code: the pool on schema `suci`, the schema file, the stores, the PostgreSQL graph provider. |
| `suci-ontology` | `com.ash.suci.ontology` | Ontology inheritance, the SHACL gate, ontology Editions. |
| `suci-dock` | `com.ash.suci.dock` | The ingestion saga (outbox), Tier 1 extraction, Editions written to Sūci Lake. |
| `suci-query` | `com.ash.suci.query` | The hybrid router, reciprocal rank fusion, claim-level grounding. |
| `suci-trust` | `com.ash.suci.trust` | Answer Receipts (ML-DSA + Ed25519), the Merkle log, time-stamps, C2PA, the Time Machine. |
| `suci-records` | `com.ash.suci.records` | Retention, legal hold, disposition, workflow, attestation. |
| `suci-shelves` | `com.ash.suci.shelves` | Shelves, Reading Rooms, Study Tables, the Exam Room. |
| `suci-diff` | `com.ash.suci.diff` | Semantic Diff: two Editions of a document compared, numbers first, then triples, then text; references only, no model. |
| `suci-ripple` | `com.ash.suci.ripple` | Impact Ripple: after a publish, tasks for the owners of dependent documents, never across a read boundary. |
| `suci-mcp` | `com.ash.suci.mcp` | The MCP server (official MCP Java SDK): Sūci's tools for agents, under the reader's Library Card. |
| `suci-eval` | `com.ash.suci.eval` | The Library Exam harness and the leakage suite. |
| `suci-app` | `com.ash.suci.app` | The server: REST (OpenAPI 3.1), events and wiring of every module. |

`suci-persistence` holds all PostgreSQL code: no other module talks to the database. `suci-core` defines interfaces such as `Directory`, and
`suci-persistence` implements them. The knowledge graph is in PostgreSQL by default; `graph.provider` in `suci.yaml` switches it to Neptune
or another SPARQL store through `suci-graph-spi` (ADR-020).

All the logic and every access decision live here. The UI ([suci-ui](https://github.com/suci-platform/suci-ui)) is a back-end-for-frontend only. The ML
workers ([suci-ml](https://github.com/suci-platform/suci-ml)) are stateless and are called over gRPC.

## Build

| Need | Version |
|---|---|
| JDK | 25 |
| Sūci Tools, Sūci Lake | 0.1.0, installed in the local Maven repository from their release tags |

```bash
cd java
./mvnw clean install          # Windows: mvnw.cmd clean install
```

The platform build in [suci-platform](https://github.com/suci-platform/suci-platform) installs **Sūci Tools → Sūci Lake → Sūci Server** in that order.
The enforcer rule requires JDK 25 and fails the build if any Drishti artifact reaches the class path.

## Database

The whole PostgreSQL schema is **one file**, [`db/suci-schema.sql`](db/suci-schema.sql) (ADR-019). It builds the Card Catalog database from
an empty database in one transaction. There are no migrations: a schema change is a change to this file, and a new database is built from it.

```bash
createdb suci && psql -v ON_ERROR_STOP=1 -d suci -f db/suci-schema.sql     # PostgreSQL 17+, ltree and pgvector
```

Everything is in the PostgreSQL schema **`suci`**: the tables, the functions, and the `ltree` and `vector` extensions. **Nothing is ever
created in `public`.** The file refuses to finish if anything lands there. Every connection sets `search_path=suci`: the server sets it on its
data source, and for psql use `PGOPTIONS='-c search_path=suci' psql -d suci`.

## Status

Sprint 0 is a skeleton: modules, wiring and the build. Release 1 continues with the Directory, the Card Catalog
and the ingestion saga.

## Licence

Proprietary. All rights reserved. See [LICENSE](LICENSE).
