<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE. -->
# Changelog

## Unreleased (Sprint 1)

- F-DIR-01: `CallNumber` in `suci-core`. It parses LDAP distinguished names (RFC 4514 escapes, one attribute per RDN), writes a canonical
  text, and maps to a reversible PostgreSQL `ltree` path (root first). It also gives parent, child and contains. 17 tests.
- `db/migration/V1__library_nodes.sql`: the Directory table with a GiST index on the path.

## 0.1.0-SNAPSHOT (Sprint 0, 2026-12-18)

- The skeleton: a Java 25 Maven reactor of eleven modules, on Sūci Lake 0.1.0 and Sūci Tools 0.1.0. A wiring test proves every module and
  the Lake API resolve; the enforcer requires JDK 25 and bans every Drishti artifact.
