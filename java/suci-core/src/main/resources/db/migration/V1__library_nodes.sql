-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
-- F-DIR-01: the Directory. Every node of the library at its Call Number (CallNumber.toString) and ltree path (CallNumber.ltree).
CREATE EXTENSION IF NOT EXISTS ltree;

CREATE TABLE library_nodes (
  node_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  call_number   TEXT UNIQUE NOT NULL,                 -- canonical RFC 4514 text, most specific first
  ltree_path    ltree UNIQUE NOT NULL,                -- root first, reversible labels
  rdn_types     TEXT[] NOT NULL,                      -- attribute types root first, to rebuild the name from the path
  node_type     TEXT NOT NULL CHECK (node_type IN ('LIBRARY','WING','STACK','VOLUME')),
  display_name  TEXT NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK (nlevel(ltree_path) = cardinality(rdn_types))
);

CREATE INDEX library_nodes_path_gist ON library_nodes USING GIST (ltree_path);
