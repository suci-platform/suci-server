-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
--
-- THE Sūci database schema (ADR-019). This one file builds the whole Card Catalog database, from an empty database, in one transaction.
-- There are no migrations: a change to the schema is a change to this file. An existing database is never altered in place; a new database
-- is built from this file and filled (rebuilt from Sūci Lake, FR-29, or copied), then the cluster switches to it (product document §8.16).
--
--   psql -v ON_ERROR_STOP=1 -d <empty database> -f db/suci-schema.sql
--
-- Needs PostgreSQL 17+ with the extensions ltree (contrib) and vector (pgvector). All objects are created in the schema suci, never public. A BM25 extension (e.g. pg_search) is added by
-- db/suci-schema-bm25.sql when installed (ADR-016).

\set ON_ERROR_STOP on
BEGIN;

-- Everything lives in the schema suci, the extensions too: nothing is created in public, which Sūci never uses.
-- Every Sūci connection sets search_path = suci (the server's data source does it; for psql see the README).
CREATE SCHEMA suci;
SET LOCAL search_path = suci;
CREATE EXTENSION ltree SCHEMA suci;
CREATE EXTENSION vector SCHEMA suci;
-- btree_gin (contrib, like ltree): the keyword index leads with the passage's language group, so a search reads one language's matches only.
CREATE EXTENSION btree_gin SCHEMA suci;
-- pg_textsearch (Sprint 11) is created where the server loaded it at start (suci-platform/postgres does), but search does not use it: its scores
-- and its top-k pruning count rows a reader cannot see (S11 search speed §5). Keyword search uses the GIN index and frozen statistics.
DO $$ BEGIN
  IF current_setting('shared_preload_libraries') ~ '(^|[ ,])pg_textsearch($|[ ,])' THEN
    CREATE EXTENSION pg_textsearch SCHEMA suci;
  END IF;
END $$;

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Schema identity: every node checks it on start (ready only when its build expects this version).
CREATE TABLE schema_info (
  singleton    BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
  version      TEXT NOT NULL,
  built_at     TIMESTAMPTZ NOT NULL DEFAULT now());
INSERT INTO schema_info (version) VALUES ('0.30.0');

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Directory (F-DIR-01): every node at its Call Number (CallNumber.toString) and ltree path (CallNumber.ltree)
CREATE TABLE library_nodes (
  node_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  call_number   TEXT UNIQUE NOT NULL,                 -- canonical RFC 4514 text, most specific first
  ltree_path    ltree UNIQUE NOT NULL,                -- root first, reversible labels
  rdn_types     TEXT[] NOT NULL,                      -- attribute types root first, to rebuild the name from the path
  node_type     TEXT NOT NULL CHECK (node_type IN ('LIBRARY','WING','STACK','VOLUME')),
  display_name  TEXT NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK (nlevel(ltree_path) = cardinality(rdn_types)));
CREATE INDEX library_nodes_path_gist ON library_nodes USING GIST (ltree_path);
-- A node's children by their parent's path, read exactly (S11 search speed §5): the scope cover opens a node a level at a time, and the GiST
-- index, lossy on lquery, would also visit the pages of a denied sibling's subtree, so the cover's time would follow what is hidden there.
CREATE INDEX library_nodes_parent ON library_nodes ((subpath(ltree_path, 0, nlevel(ltree_path) - 1))) WHERE nlevel(ltree_path) > 1;
-- The same for the nodes that hold others only: a subtree taken whole is walked for its shelves without reading its documents.
-- The Libraries alone: whether a reader's Libraries are all of them (only then may a search use the shared indexes, S11 search speed).
CREATE INDEX library_nodes_libraries ON library_nodes (node_id) WHERE node_type = 'LIBRARY';
CREATE INDEX library_nodes_parent_shelf ON library_nodes ((subpath(ltree_path, 0, nlevel(ltree_path) - 1)))
  WHERE nlevel(ltree_path) > 1 AND node_type <> 'VOLUME';

-- Moves and renames (F-API-01): a node keeps its id; its Call Number and its subtree's change. Each move is kept, so what a name meant at
-- any time can be traced. Editions keep the names they were published under, and a name once used by an Edition is never given again.
CREATE TABLE node_moves (
  move_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  node_id         UUID NOT NULL REFERENCES library_nodes(node_id),
  from_call_number TEXT NOT NULL,
  to_call_number  TEXT NOT NULL,
  from_path       ltree NOT NULL,
  to_path         ltree NOT NULL,
  nodes_moved     INT NOT NULL,
  moved_by        TEXT NOT NULL,
  moved_at        TIMESTAMPTZ NOT NULL DEFAULT now());
CREATE INDEX node_moves_node ON node_moves (node_id, moved_at);

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Principals and RBAC (F-RBAC-01..07, §6.5). Effective access = (direct ALLOW + role grants) - DENY, evaluated as of any date.

CREATE TABLE principals (
  principal_id  TEXT PRIMARY KEY,                     -- stable id: the IdP subject, a group id, an agent id
  kind          TEXT NOT NULL CHECK (kind IN ('USER','GROUP','AGENT','SERVICE')),
  display_name  TEXT NOT NULL,
  external_id   TEXT,                                 -- SCIM / IdP id
  library       TEXT,                                 -- the Library it belongs to (several Libraries per installation); null: platform
  active        BOOLEAN NOT NULL DEFAULT TRUE,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  deactivated_at TIMESTAMPTZ,
  -- SCIM 2.0 (Sprint 8): what the bank's IdP provisioned. Null for principals SCIM did not make (development users, agents, services).
  user_name     TEXT,                                 -- SCIM userName; unique ignoring case, as RFC 7643 makes it (index below)
  email         TEXT,                                 -- the primary of SCIM emails
  scim_version  BIGINT NOT NULL DEFAULT 0,            -- bumped on every SCIM change (the resource's meta.version)
  provisioned_by TEXT,                                -- the SERVICE principal whose key made or last changed it through SCIM
  -- The person answerable for an agent (Sprint 8 gate fixes): set when the agent is made, to its maker. Four-eyes checks treat an agent
  -- and its sponsor as one person, and a sponsor who leaves takes their agents with them. Null for everyone but agents (and for agents made
  -- before 0.17.2, whose key issuers stand in for it).
  sponsor       TEXT REFERENCES principals(principal_id),
  CHECK (sponsor IS NULL OR (kind = 'AGENT' AND sponsor <> principal_id)));
CREATE INDEX principals_sponsor ON principals (sponsor) WHERE sponsor IS NOT NULL;
CREATE UNIQUE INDEX principals_user_name ON principals (lower(user_name)) WHERE user_name IS NOT NULL;

-- Sign-in (as Drishti's server keeps it): local passwords for development and break-glass accounts (production signs in through the
-- bank's OpenID Connect provider and has no row here), and the sessions every console instance shares. The console never reads a hash.
-- A person signing in with an OpenID Connect provider is found by the provider's id for them (Entra ID: the oid claim)
CREATE UNIQUE INDEX principals_external_id ON principals (external_id) WHERE external_id IS NOT NULL;

CREATE TABLE principal_passwords (
  principal_id  TEXT PRIMARY KEY REFERENCES principals(principal_id),
  hash          TEXT NOT NULL,                        -- pbkdf2-sha256$<iterations>$<salt>$<hash> (Passwords.java)
  must_change   BOOLEAN NOT NULL DEFAULT FALSE,
  changed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  -- S18 (0.30.0): a password the pilot kit made for a demo person. It signs in only while the server runs with suci.demo on, which the
  -- production profile refuses; any other password change clears it.
  demo          BOOLEAN NOT NULL DEFAULT FALSE);

-- A person signing in with an OpenID Connect provider (Entra ID, Okta, Ping), between the redirect and the callback: kept here so any node
-- may finish what another began. Single use (taken and deleted at the callback) and short-lived. The PKCE verifier and nonce never leave
-- the server; the console only carries the state.
CREATE TABLE oidc_logins (
  state         TEXT PRIMARY KEY,                     -- 256 random bits, base64url
  nonce         TEXT NOT NULL,
  verifier      TEXT NOT NULL,                        -- PKCE code verifier (S256)
  return_to     TEXT NOT NULL,                        -- where the console sends the person afterwards (a path on the console)
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at    TIMESTAMPTZ NOT NULL,
  CHECK (expires_at > created_at));

CREATE TABLE auth_sessions (
  session_id    TEXT PRIMARY KEY,                     -- 256 random bits, base64url
  principal_id  TEXT NOT NULL REFERENCES principals(principal_id),
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at    TIMESTAMPTZ NOT NULL,
  ended_at      TIMESTAMPTZ,                          -- sign-out: ends it on every console at once
  CHECK (expires_at > created_at));
CREATE INDEX auth_sessions_principal ON auth_sessions (principal_id) WHERE ended_at IS NULL;

-- Access keys: an agent's Library Card for the API and MCP (issued to it by an administrator), or a person's key for the suci-admin CLI
-- (issued by themselves). Only a SHA-256 of the secret is kept; the secret is shown once. A key always expires, is revoked at once,
-- and stops working when its principal is deactivated. It carries no rights of its own: the principal's roles decide.
CREATE TABLE access_keys (
  key_id         TEXT PRIMARY KEY CHECK (key_id ~ '^ak_[0-9a-f]{16}$'),
  principal_id   TEXT NOT NULL REFERENCES principals(principal_id),
  secret_sha256  TEXT NOT NULL CHECK (secret_sha256 ~ '^[0-9a-f]{64}$'),
  label          TEXT NOT NULL,
  created_by     TEXT NOT NULL,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at     TIMESTAMPTZ NOT NULL,
  revoked_at     TIMESTAMPTZ,
  revoked_by     TEXT,
  last_used_at   TIMESTAMPTZ,
  CHECK (expires_at > created_at),
  CHECK ((revoked_at IS NULL) = (revoked_by IS NULL)));
CREATE INDEX access_keys_principal ON access_keys (principal_id);

-- The people behind a principal (Sprint 8 gate fixes): the principal itself and, for an agent, its sponsor and whoever issued it a key.
-- Two principals are the same person for four eyes when they share anyone behind them: an agent may not release what its sponsor uploaded,
-- nor approve its sponsor's membership, and the other way round.
CREATE FUNCTION people_behind(p TEXT) RETURNS SETOF TEXT LANGUAGE sql STABLE PARALLEL SAFE AS $$
  SELECT p
  UNION SELECT a.sponsor FROM principals a WHERE a.principal_id = p AND a.kind = 'AGENT' AND a.sponsor IS NOT NULL
  UNION SELECT k.created_by FROM principals a JOIN access_keys k ON k.principal_id = a.principal_id WHERE a.principal_id = p AND a.kind = 'AGENT'
$$;
CREATE FUNCTION same_person(a TEXT, b TEXT) RETURNS BOOLEAN LANGUAGE sql STABLE PARALLEL SAFE AS $$
  SELECT a = b OR EXISTS (SELECT 1 FROM people_behind(a) x JOIN people_behind(b) y ON x = y)
$$;

-- Group membership, bitemporal (a leaver's memberships end at once, and the past stays answerable)
CREATE TABLE group_members (
  group_id      TEXT NOT NULL REFERENCES principals(principal_id),
  member_id     TEXT NOT NULL REFERENCES principals(principal_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  source        TEXT NOT NULL DEFAULT 'SCIM',         -- SCIM, IDP_CLAIM, MANUAL
  PRIMARY KEY (group_id, member_id, tx_from),
  CHECK (group_id <> member_id));

-- Permissions: the fixed vocabulary the server enforces (content and administration)
CREATE TABLE permissions (
  permission    TEXT PRIMARY KEY,
  area          TEXT NOT NULL CHECK (area IN ('CONTENT','ADMIN','OPERATIONS','AUDIT')),
  description   TEXT NOT NULL);
INSERT INTO permissions VALUES
  ('content.read','CONTENT','Read Editions, chunks, facts and graphs'),
  ('content.write','CONTENT','Acquire new Editions'),
  ('content.curate','CONTENT','Approve, quarantine, release; manage Shelves'),
  ('directory.manage','ADMIN','Create and move Directory nodes'),
  ('acl.manage','ADMIN','Change Library Card ACLs'),
  ('role.manage','ADMIN','Define roles'),
  ('role.assign','ADMIN','Assign roles to principals'),
  ('wall.manage','ADMIN','Manage information barriers'),
  ('ontology.publish','ADMIN','Publish ontology Editions and packs'),
  ('retention.manage','ADMIN','Retention schedules and disposition'),
  ('hold.manage','ADMIN','Legal holds'),
  ('keys.manage','ADMIN','Key custody and crypto-shredding'),
  ('change.approve','ADMIN','Approve administrative changes (checker)'),
  ('cluster.operate','OPERATIONS','Drain, resume and inspect nodes, queues and stores'),
  ('audit.read','AUDIT','Search and export the audit log'),
  ('exam.host','AUDIT','Open and run an Exam Room'),
  -- The Hold Shelf (Sprint 8): Editions the SHACL gate held. Not hold.* (legal holds), which is another thing entirely.
  ('holdshelf.review','CONTENT','See held Editions and their reports; validate them again'),
  ('holdshelf.release','CONTENT','Release a held Edition to readers, or withdraw it'),
  -- SCIM provisioning (Sprint 8): changes people and group membership only, never rights. Held only by the provisioner role.
  ('scim.provision','ADMIN','Provision people and groups through SCIM 2.0');

-- Roles come in two levels (the owner's model):
--   NODE roles are held at any node of the hierarchy (Library, Wing, Stack or Volume) and cover its subtree. Each includes the one before:
--     reader < writer < curator. admin manages the subtree (nodes, Library Cards, who holds which node role) but reads no content
--     unless also given a content role (need-to-know). Whoever holds role.assign over a node may grant NODE roles there.
--   PLATFORM roles run, audit or protect the installation; only a holder of role.manage (system-admin) may grant them.
-- No one grants a role to themselves: that goes through admin_changes (kind role.assign) and a second person approves (four eyes).
CREATE TABLE roles (
  role_id       TEXT PRIMARY KEY,                     -- e.g. reader, writer, curator, admin, system-admin
  display_name  TEXT NOT NULL,
  level         TEXT NOT NULL CHECK (level IN ('NODE','PLATFORM')),
  built_in      BOOLEAN NOT NULL DEFAULT FALSE,
  description   TEXT,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now());

CREATE TABLE role_permissions (
  role_id       TEXT NOT NULL REFERENCES roles(role_id),
  permission    TEXT NOT NULL REFERENCES permissions(permission),
  PRIMARY KEY (role_id, permission));

INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES
  ('reader','Reader','NODE',TRUE,'Reads content in its subtree'),
  ('writer','Writer','NODE',TRUE,'Reads and adds content in its subtree'),
  ('curator','Curator','NODE',TRUE,'Reads, adds and curates content in its subtree'),
  ('admin','Administrator','NODE',TRUE,'Manages its subtree: nodes, Library Cards, node roles, walls, ontologies; no content unless also granted'),
  ('system-admin','System Administrator','PLATFORM',TRUE,'Every right at every node: content and administration (owner''s rule); its content reads are flagged in the audit log'),
  ('auditor','Auditor','PLATFORM',TRUE,'Reads the audit log'),
  ('compliance-officer','Compliance Officer','PLATFORM',TRUE,'Holds, retention, approvals'),
  ('key-custodian','Key Custodian','PLATFORM',TRUE,'Key custody and crypto-shredding'),
  ('examiner','Examiner','PLATFORM',TRUE,'External examiner in an Exam Room, time-boxed'),
  ('agent','Agent','PLATFORM',TRUE,'An AI agent; acts within the intersection with its principal'),
  ('provisioner','SCIM Provisioner','PLATFORM',TRUE,'The IdP''s SCIM client (a SERVICE principal): people and membership, nothing else');
INSERT INTO role_permissions VALUES
  ('reader','content.read'),
  ('writer','content.read'),('writer','content.write'),
  ('curator','content.read'),('curator','content.write'),('curator','content.curate'),('curator','holdshelf.review'),('curator','holdshelf.release'),
  ('admin','directory.manage'),('admin','acl.manage'),('admin','role.assign'),('admin','wall.manage'),('admin','ontology.publish'),
  ('auditor','audit.read'),
  ('compliance-officer','hold.manage'),('compliance-officer','retention.manage'),('compliance-officer','change.approve'),('compliance-officer','audit.read'),
  ('examiner','content.read'),('examiner','audit.read'),
  ('key-custodian','keys.manage'),
  ('agent','content.read'),
  ('provisioner','scim.provision');
-- Domain KGs (Sprint 9): defining a KG at a node and changing what it routes are maker-checker kinds (graph.domain.create,
-- graph.domain.route) that need graph.manage there. Kept before the system-admin grant below, which takes every permission listed by then.
INSERT INTO permissions VALUES ('graph.manage','ADMIN','Define Domain KGs and the ontologies routed into them');
INSERT INTO role_permissions VALUES ('admin','graph.manage');
-- Tier 3 (Sprint 10): llm.use runs the language-model gateway on Editions in a subtree (on demand, or by turning the after-publish queue on);
-- llm.manage proposes its policies and budgets, which are maker-checker kinds (llm.policy.set, llm.budget.set): widening needs a second person.
INSERT INTO permissions VALUES
  ('llm.use','CONTENT','Run Tier 3 language-model extraction on Editions'),
  ('llm.manage','ADMIN','Propose language-model policies and budgets');
INSERT INTO role_permissions VALUES ('curator','llm.use'),('admin','llm.manage');
-- Search (Sprint 11): search.manage turns search off for a subtree (at once) and proposes turning it on again (search.index.on).
INSERT INTO permissions VALUES ('search.manage','ADMIN','Decide which parts of the Library are searchable');
INSERT INTO role_permissions VALUES ('admin','search.manage');
-- Access Explorer (Sprint 11): who can reach a node and why. Content roles do not carry it: it names people, their groups and who granted what.
INSERT INTO permissions VALUES ('access.explain','AUDIT','Ask who has access to a part of the Library, and why');
INSERT INTO role_permissions VALUES ('admin','access.explain'),('auditor','access.explain'),('compliance-officer','access.explain');
-- Model cards, the Library Exam and the change feed (Sprint 12). model.approve approves a model card (a maker-checker kind, model.card.approve,
-- and model.card.retire); exam.run starts a Library Exam run; feed.manage registers webhooks (feed.webhook.create, maker-checker for people and
-- agents alike). model-validator approves cards and runs exams and reads no content: an exam reads its own exam Library as a SERVICE principal.
INSERT INTO permissions VALUES
  ('model.approve','AUDIT','Approve and retire model cards'),
  ('exam.run','AUDIT','Run a Library Exam'),
  ('feed.manage','ADMIN','Register and manage change feed webhooks');
INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES
  ('model-validator','Model Validator','PLATFORM',TRUE,'Approves model cards and runs Library Exams; reads no content');
INSERT INTO role_permissions VALUES ('model-validator','model.approve'),('model-validator','exam.run'),('compliance-officer','exam.run'),
  ('admin','feed.manage');
-- Shelves (Sprint 13). shelf.create makes a Shelf or a Study Table; shelf.share widens one, and a share to a group, any EDIT grant, or a share
-- to someone without content.read at the home node is the maker-checker kind shelf.share. Re-homing and publishing a Study Table are the
-- kinds shelf.rehome and shelf.publish. An agent may own and fill private Study Tables for its sponsor (owner decision 5), so its role
-- carries shelf.create; the server refuses an agent rules, shares, re-homing and publishing whatever its roles say.
INSERT INTO permissions VALUES
  ('shelf.create','CONTENT','Make Shelves and Study Tables'),
  ('shelf.share','CONTENT','Share Shelves and Study Tables with others');
INSERT INTO role_permissions VALUES ('reader','shelf.create'),('writer','shelf.create'),('curator','shelf.create'),('curator','shelf.share'),
  ('agent','shelf.create');
-- The Librarian (Sprint 14): librarian.ask asks a question of a Reading Room (a view of a Shelf the asker sees). Content roles carry it; the
-- agent role does not (owner decision 3): a model asking a model doubles the injection surface and spends budgets at machine speed. The
-- Librarian reads only what LibrarySearch gives the asker, so the permission adds no reach, only the right to spend a model on it.
INSERT INTO permissions VALUES ('librarian.ask','CONTENT','Ask the Librarian about what you may read on a Shelf');
INSERT INTO role_permissions VALUES ('reader','librarian.ask'),('writer','librarian.ask'),('curator','librarian.ask');
-- Semantic Diff and Impact Ripple (Sprint 16). edition.compare reads a diff of two Editions of one Volume: every role that reads carries it,
-- the agent role too (an agent's diff is cut by its intersection, as every agent read is); it adds no reach, since a diff shows only what a
-- read of both Editions would. task.work works ripple tasks about documents where the holder also has content.curate. ripple.oversee reads
-- ripple runs whole, the withheld count included (the count of edges a read boundary kept from becoming tasks): no content role carries it.
-- Naming a Volume's owner (volume.owner.set) is no permission of its own: a curator at the Volume does it at once, audited.
INSERT INTO permissions VALUES
  ('edition.compare','CONTENT','Compare two Editions of a document you may read'),
  ('task.work','CONTENT','Work and close tasks about documents you curate'),
  ('ripple.oversee','AUDIT','See ripple runs whole, with what a read boundary withheld');
INSERT INTO role_permissions VALUES ('reader','edition.compare'),('writer','edition.compare'),('curator','edition.compare'),
  ('examiner','edition.compare'),('agent','edition.compare'),('writer','task.work'),('curator','task.work'),
  ('compliance-officer','ripple.oversee');
-- Records, privacy and barriers (Sprint 17). wall.cross.approve approves a crossing of an information wall (never the person crossing);
-- breakglass.request asks for a timed READ of one node, which breakglass.approve opens and breakglass.review judges afterwards (never the
-- requester or the approver); dsar.manage proposes and works data subject access requests and erasure.propose names Editions to erase, both
-- held by the new platform role privacy-officer, which reads no content; disposition.decide proposes DESTROY or KEEP for a due Edition and goes
-- with retention.manage; workflow.manage binds a review workflow at a node. wall.manage, hold.manage, retention.manage and keys.manage are R1's.
-- The agent role carries none of them: an agent gets no crossing, no break-glass and no DSAR.
INSERT INTO permissions VALUES
  ('wall.cross.approve','ADMIN','Approve a crossing of an information wall'),
  ('breakglass.request','ADMIN','Ask for a timed read of one node, opened by a second person'),
  ('breakglass.approve','ADMIN','Open a break-glass read someone else asked for'),
  ('breakglass.review','AUDIT','Judge a break-glass read or a wall crossing after it ends'),
  ('dsar.manage','ADMIN','Propose and work data subject access requests'),
  ('erasure.propose','ADMIN','Propose the erasure of Editions'),
  ('disposition.decide','ADMIN','Propose destroying or keeping an Edition whose retention ended'),
  ('workflow.manage','ADMIN','Bind review workflows to nodes');
INSERT INTO roles (role_id, display_name, level, built_in, description) VALUES
  ('privacy-officer','Privacy Officer','PLATFORM',TRUE,'Data subject access requests and erasure proposals; reads no content');
INSERT INTO role_permissions VALUES
  ('compliance-officer','wall.cross.approve'),('compliance-officer','breakglass.approve'),('compliance-officer','breakglass.review'),
  ('compliance-officer','disposition.decide'),
  ('admin','breakglass.request'),('auditor','breakglass.request'),
  ('privacy-officer','dsar.manage'),('privacy-officer','erasure.propose'),
  ('admin','workflow.manage');
-- system-admin holds every permission, content included, at every node in its scope (the owner's rule), except scim.provision: a SCIM key
-- is a machine's and is refused everywhere else, so no person's role carries it
INSERT INTO role_permissions SELECT 'system-admin', permission FROM permissions WHERE permission <> 'scim.provision';

-- Separation of duties: one principal may not hold both roles over overlapping scopes
CREATE TABLE role_conflicts (
  role_a        TEXT NOT NULL REFERENCES roles(role_id),
  role_b        TEXT NOT NULL REFERENCES roles(role_id),
  reason        TEXT NOT NULL,
  PRIMARY KEY (role_a, role_b),
  CHECK (role_a < role_b));
INSERT INTO role_conflicts VALUES
  ('key-custodian','system-admin','Who runs the platform must not hold the keys'),
  ('admin','auditor','Who administers must not audit themselves'),
  ('auditor','system-admin','Who runs the platform must not audit themselves');

-- Role assignments: at a Call Number (its subtree), dated, bitemporal
CREATE TABLE role_assignments (
  assignment_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  principal_id  TEXT NOT NULL REFERENCES principals(principal_id),
  role_id       TEXT NOT NULL REFERENCES roles(role_id),
  scope_path    ltree NOT NULL,                       -- the Directory subtree it applies to
  valid_from    TIMESTAMPTZ NOT NULL, valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  granted_by    TEXT NOT NULL,
  change_id     UUID,                                 -- the approved admin_changes row
  CHECK (granted_by <> principal_id),                 -- no one grants a role to themselves (four eyes)
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX role_assignments_principal ON role_assignments (principal_id) WHERE tx_to IS NULL;
CREATE INDEX role_assignments_scope ON role_assignments USING GIST (scope_path);

-- scim.provision is a machine's right and stands alone: a role carrying it goes only to a SERVICE principal, and that principal holds no other
-- role (so its key can never read or change content). Checked here, whoever writes the row.
CREATE FUNCTION role_assignments_scim_alone() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF NEW.tx_to IS NOT NULL OR (NEW.valid_to IS NOT NULL AND NEW.valid_to <= now()) THEN
    RETURN NEW;                                       -- closing a row never breaks the rule
  END IF;
  IF EXISTS (SELECT 1 FROM role_permissions WHERE role_id = NEW.role_id AND permission = 'scim.provision') THEN
    IF (SELECT kind FROM principals WHERE principal_id = NEW.principal_id) IS DISTINCT FROM 'SERVICE' THEN
      RAISE EXCEPTION 'suci: role % carries scim.provision and goes only to a SERVICE principal', NEW.role_id USING ERRCODE = 'check_violation';
    END IF;
    IF EXISTS (SELECT 1 FROM role_assignments a WHERE a.principal_id = NEW.principal_id AND a.role_id <> NEW.role_id AND a.tx_to IS NULL
                  AND (a.valid_to IS NULL OR a.valid_to > now())) THEN
      RAISE EXCEPTION 'suci: % holds other roles; scim.provision stands alone', NEW.principal_id USING ERRCODE = 'check_violation';
    END IF;
  ELSIF EXISTS (SELECT 1 FROM role_assignments a JOIN role_permissions rp ON rp.role_id = a.role_id AND rp.permission = 'scim.provision'
                 WHERE a.principal_id = NEW.principal_id AND a.tx_to IS NULL AND (a.valid_to IS NULL OR a.valid_to > now())) THEN
    RAISE EXCEPTION 'suci: % provisions through SCIM and may hold no other role', NEW.principal_id USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER role_assignments_scim_alone BEFORE INSERT OR UPDATE ON role_assignments FOR EACH ROW EXECUTE FUNCTION role_assignments_scim_alone();

-- Maker-checker: every administrative change is proposed, approved by another person, then applied
-- Maker-checker, generalised (Sprint 9): whatever grants or widens access needs a second person. A change says where it applies (scope_path:
-- its approver holds change.approve covering it), whom it concerns (subject_principal: never its approver), what it does (summary, diff)
-- and the before-state it was proposed against (basis_sha256: a changed before-state is refused at apply). It expires unapproved after 7
-- days. WITHDRAWN (0.17.2): nobody decided it; it was taken back, or the person who proposed it or would have received it left first
-- (decision_note says which). FAILED: approved, but applying it failed (failure says why, in one sentence).
CREATE TABLE admin_changes (
  change_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  kind              TEXT NOT NULL,                    -- role.assign, acl.change, key.shred, ...; S12: model.card.approve, model.card.retire, feed.webhook.create;
                                                      -- S13: shelf.share, shelf.rehome, shelf.publish; S15: search.model.add,
                                                      -- search.model.set, embed.policy.set (proposed with llm.manage, as llm.policy.set);
                                                      -- S17: wall.open, wall.insider.add, wall.node.remove, wall.close, wall.cross,
                                                      -- breakglass.open, matter.release, retention.schedule.set, retention.bind,
                                                      -- disposition.approve, erasure.approve, dsar.open, workflow.bind
  payload           JSONB NOT NULL,
  proposed_by       TEXT NOT NULL REFERENCES principals(principal_id),
  proposed_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  reason            TEXT NOT NULL,
  state             TEXT NOT NULL DEFAULT 'PROPOSED'
                    CONSTRAINT admin_changes_state_check CHECK (state IN ('PROPOSED','APPROVED','REJECTED','APPLIED','EXPIRED','WITHDRAWN','FAILED')),
  decided_by        TEXT REFERENCES principals(principal_id),
  decided_at        TIMESTAMPTZ,
  applied_at        TIMESTAMPTZ,
  decision_note     TEXT,
  scope_path        ltree,
  subject_principal TEXT REFERENCES principals(principal_id),
  summary           TEXT,
  diff              JSONB,
  basis_sha256      TEXT CHECK (basis_sha256 ~ '^[0-9a-f]{64}$'),
  expires_at        TIMESTAMPTZ NOT NULL DEFAULT now() + interval '7 days',
  failure           TEXT,
  CHECK (state <> 'WITHDRAWN' OR (decided_by IS NULL AND decided_at IS NOT NULL AND decision_note IS NOT NULL)),
  CHECK (decided_by IS NULL OR decided_by <> proposed_by),    -- four eyes
  CONSTRAINT admin_changes_not_subject CHECK (decided_by IS NULL OR subject_principal IS NULL OR decided_by <> subject_principal),
  CONSTRAINT admin_changes_failure CHECK (failure IS NULL OR state = 'FAILED'),
  CONSTRAINT admin_changes_expiry CHECK (expires_at > proposed_at));
CREATE INDEX admin_changes_waiting ON admin_changes (state, proposed_at);

-- A change is evidence: what was proposed never changes, and it is decided once. PROPOSED goes to APPROVED, REJECTED, APPLIED (approved and
-- applied at once), EXPIRED, WITHDRAWN or FAILED; APPROVED goes to APPLIED or FAILED; every other state is final. The decision (decided_by,
-- decided_at, decision_note) is written only when the change leaves PROPOSED; applied_at and failure only once. An expired change is never
-- approved, whoever asks. Never deleted.
CREATE FUNCTION admin_changes_decide_once() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE o JSONB; n JSONB;
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: administrative changes are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  o := to_jsonb(OLD); n := to_jsonb(NEW);
  IF (n - 'state' - 'decided_by' - 'decided_at' - 'decision_note' - 'applied_at' - 'failure')
       <> (o - 'state' - 'decided_by' - 'decided_at' - 'decision_note' - 'applied_at' - 'failure') THEN
    RAISE EXCEPTION 'suci: a proposed change is never altered' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.state <> OLD.state AND NOT ((OLD.state = 'PROPOSED' AND NEW.state IN ('APPROVED','REJECTED','APPLIED','EXPIRED','WITHDRAWN','FAILED'))
                                     OR (OLD.state = 'APPROVED' AND NEW.state IN ('APPLIED','FAILED'))) THEN
    RAISE EXCEPTION 'suci: a change that is % cannot become %', OLD.state, NEW.state USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (OLD.state <> 'PROPOSED' OR NEW.state = 'PROPOSED')
     AND (n -> 'decided_by', n -> 'decided_at', n -> 'decision_note') IS DISTINCT FROM (o -> 'decided_by', o -> 'decided_at', o -> 'decision_note') THEN
    RAISE EXCEPTION 'suci: a change is decided once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (OLD.applied_at IS NOT NULL AND NEW.applied_at IS DISTINCT FROM OLD.applied_at)
     OR (OLD.failure IS NOT NULL AND NEW.failure IS DISTINCT FROM OLD.failure) THEN
    RAISE EXCEPTION 'suci: a change is applied or fails once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF OLD.state = 'PROPOSED' AND NEW.state IN ('APPROVED','APPLIED') AND now() >= OLD.expires_at THEN
    RAISE EXCEPTION 'suci: the change expired on %', OLD.expires_at USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER admin_changes_decide_once BEFORE UPDATE OR DELETE ON admin_changes FOR EACH ROW EXECUTE FUNCTION admin_changes_decide_once();

-- The audit log: every admin action and access decision; append-only, sealed into the Merkle log like receipts
-- Admin override rows (as Drishti's drishti_override, scope setting): a setting an administrator changed in Admin > Configuration, approved
-- by a second administrator (admin_changes, kind setting.change). Never a file. A row replaces the files' value below every launch setting:
-- a settings file, a system property, an environment variable or an argument still wins, so a row never overrides what the operator
-- launched with. Server keys (suci.*) are read at the next start; console keys (console.*) reach the console at its next start. A reset
-- ends the row (tx_to) and the file's value is in force again; every earlier value stays and can be restored. Never a secret.
CREATE TABLE config_overrides (
  key           TEXT NOT NULL CHECK (key ~ '^(suci|console)\.[a-z0-9_.-]+$'),
  value         TEXT NOT NULL,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  proposed_by   TEXT NOT NULL,
  approved_by   TEXT NOT NULL,
  change_id     UUID NOT NULL REFERENCES admin_changes(change_id),
  PRIMARY KEY (key, tx_from),
  CHECK (approved_by <> proposed_by),                 -- four eyes
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX config_overrides_current ON config_overrides (key) WHERE tx_to IS NULL;

CREATE TABLE audit_log (
  audit_id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  at            TIMESTAMPTZ NOT NULL DEFAULT now(),
  principal_id  TEXT NOT NULL,
  on_behalf_of  TEXT,                                 -- an agent's human
  action        TEXT NOT NULL,                        -- e.g. acl.change, llm.extract3; S13: shelf.*, llm.model.load
  target        TEXT,                                 -- a Call Number, a role, a change id
  outcome       TEXT NOT NULL CHECK (outcome IN ('ALLOWED','DENIED','FAILED')),
  detail        JSONB,
  privileged    BOOLEAN NOT NULL DEFAULT FALSE,       -- content reached through system-admin: shown to compliance and auditors
  node_id       TEXT NOT NULL);
CREATE INDEX audit_log_principal ON audit_log (principal_id, at);
CREATE INDEX audit_log_privileged ON audit_log (at) WHERE privileged;

-- ACLs: an append-only bitemporal history (F-DIR-02, Time Machine)
CREATE TABLE library_acl_history (
  acl_event_id  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  principal_id  TEXT NOT NULL,                        -- user, group or agent
  permission    TEXT NOT NULL CHECK (permission IN ('READ','WRITE','CURATE','ADMIN')),
  effect        TEXT NOT NULL CHECK (effect IN ('ALLOW','DENY')),
  purpose       TEXT,                                 -- optional purpose binding
  valid_from    TIMESTAMPTZ NOT NULL, valid_to TIMESTAMPTZ,              -- when the grant applies
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,  -- when Sūci recorded it
  granted_by    TEXT NOT NULL,
  reason        TEXT,
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX library_acl_principal ON library_acl_history (principal_id, node_id);

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Editions: immutable rows; "current" is derived, never updated in place
-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Edition keys (F-PRIV-01, ADR-013): envelope encryption, managed in this database.
-- * key_rings: the master keys (KEKs). Only a reference is kept here: the key itself stays in the bank's KMS or HSM (LOCAL: a key file,
--   development only), so a copy of this database alone opens nothing.
-- * edition_keys: one random AES-256 data key per Edition (or per data subject), stored only wrapped by its ring's master key.
--   Crypto-shredding wipes wrapped_key: the Edition's ciphertext in the WORM lake can never be read again; the row stays as the proof.
-- * encryption_policies: REQUIRED / OPTIONAL / NONE per node, inherited down the tree; a node may tighten, loosening needs approval.
CREATE TABLE key_rings (
  ring_id       TEXT PRIMARY KEY,                     -- e.g. bank-risk-2026
  provider      TEXT NOT NULL CHECK (provider IN ('KMS','HSM','LOCAL')),
  master_ref    TEXT NOT NULL,                        -- the KMS key ARN / HSM label / local key file name; never the key
  scope_path    ltree NOT NULL,                       -- the subtree whose new Editions it wraps (the deepest ring wins)
  active        BOOLEAN NOT NULL DEFAULT TRUE,        -- rotation: a new ring for new keys; old keys stay readable
  check_value   TEXT CHECK (check_value ~ '^[0-9a-f]{16}$'),  -- LOCAL: a fingerprint of the master key (HMAC, reveals nothing of it),
                                                      --   recorded on first use; a node with another key, or none, is refused
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  created_by    TEXT NOT NULL);
CREATE INDEX key_rings_scope ON key_rings USING GIST (scope_path);

CREATE TABLE edition_keys (
  key_id        TEXT PRIMARY KEY,                     -- 128 random bits, base64url
  ring_id       TEXT NOT NULL REFERENCES key_rings(ring_id),
  key_scope     TEXT NOT NULL CHECK (key_scope IN ('EDITION','SUBJECT')),
  subject_ref   TEXT,                                 -- the data subject, for SUBJECT keys (erasure of one person everywhere)
  algorithm     TEXT NOT NULL DEFAULT 'AES-256-GCM',
  wrapped_key   BYTEA,                                -- the data key wrapped by the ring's master key (IV and tag included)
  state         TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE','DESTROYED')),
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  destroyed_at  TIMESTAMPTZ,
  destroyed_by  TEXT,
  change_id     UUID,                                 -- the approved admin_changes row that authorised the destruction
  CHECK ((key_scope = 'SUBJECT') = (subject_ref IS NOT NULL)),
  CHECK ((state = 'ACTIVE') = (wrapped_key IS NOT NULL)),
  CHECK ((state = 'DESTROYED') = (destroyed_at IS NOT NULL AND destroyed_by IS NOT NULL)));
CREATE UNIQUE INDEX edition_keys_subject ON edition_keys (subject_ref) WHERE key_scope = 'SUBJECT' AND state = 'ACTIVE';

CREATE TABLE encryption_policies (
  node_id       UUID PRIMARY KEY REFERENCES library_nodes(node_id),
  mode          TEXT NOT NULL CHECK (mode IN ('REQUIRED','OPTIONAL','NONE')),
  set_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  set_by        TEXT NOT NULL,
  change_id     UUID);                                -- loosening (e.g. REQUIRED -> NONE below) carries an approved change

-- Signing keys (F-TRU-01): each node signs Editions with its own composite key, ML-DSA-65 and Ed25519 (a signature holds only when both
-- halves do). The public halves are kept here, so any node verifies what any other signed; private keys never leave their node (a key
-- file in development, a KMS or HSM in production). A key is retired, never deleted or changed: old Editions stay verifiable.
CREATE TABLE signing_keys (
  key_id          TEXT PRIMARY KEY,                   -- sk- and 16 bytes of SHA-256 over both public keys
  node_id         TEXT NOT NULL,
  algorithms      TEXT NOT NULL DEFAULT 'ML-DSA-65+Ed25519',
  ml_dsa_public   BYTEA NOT NULL,                     -- X.509 SubjectPublicKeyInfo
  ed25519_public  BYTEA NOT NULL,
  provider        TEXT NOT NULL CHECK (provider IN ('LOCAL','KMS','HSM')),
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  retired_at      TIMESTAMPTZ);

CREATE TABLE catalog_cards (
  card_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  -- A dense number for bitmaps of Editions (Sprint 10: VisibleNow, S11 search). Never shown and never meaningful outside this database: a
  -- rebuilt database numbers its cards again. Not in the chain hash.
  card_no            BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
  volume_node_id     UUID NOT NULL REFERENCES library_nodes(node_id),   -- a document is exactly one Volume: it belongs to one node only
  version_num        INT  NOT NULL CHECK (version_num > 0),
  edition_dn         TEXT UNIQUE NOT NULL,
  effective_at       TIMESTAMPTZ,                        -- optional: readers see it only from then (null: from publication)
  expires_at         TIMESTAMPTZ,                        -- optional: readers stop seeing it then; it is hidden, never deleted
  committed_at       TIMESTAMPTZ NOT NULL DEFAULT now(), -- transaction time
  sha256             TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
  signature          BYTEA NOT NULL,                     -- ML-DSA-65 + Ed25519 over signed_manifest
  signing_key_id     TEXT NOT NULL REFERENCES signing_keys(key_id),
  signed_manifest    TEXT NOT NULL,                      -- canonical JSON of what was signed: Call Number, version, SHA-256, size, protection, key, window
  protection         TEXT NOT NULL CHECK (protection IN ('ENVELOPE','NONE')),   -- decided at publish, signed, never changed
  key_id             TEXT REFERENCES edition_keys(key_id),                     -- the Edition's data key (crypto-shredding)
  CHECK ((protection = 'ENVELOPE') = (key_id IS NOT NULL)),
  lake_format        TEXT NOT NULL CHECK (lake_format IN ('delta','iceberg')),
  lake_snapshot_ref  TEXT NOT NULL,
  classification     TEXT NOT NULL DEFAULT 'INTERNAL',
  collected_meta     JSONB NOT NULL DEFAULT '{}',
  extracted_meta     JSONB NOT NULL DEFAULT '{}',
  edition_graph_uri  TEXT NOT NULL,
  domain_kg_uris     TEXT[] NOT NULL DEFAULT '{}',
  CHECK (expires_at IS NULL OR effective_at IS NULL OR expires_at > effective_at),
  -- Write protection of the lake (F-LAKE-03): OBJECT_LOCK (the Edition's lake files are locked in the object store in compliance mode until
  -- retain_until: nobody, not even the store's administrator, can change or delete them) or AUDIT_TRAIL (SEC 17a-4's alternative: every
  -- change shows). Both keep the files' sizes and SHA-256 (lake_files), re-checked by the lake audit.
  lake_protection    TEXT NOT NULL DEFAULT 'AUDIT_TRAIL' CHECK (lake_protection IN ('OBJECT_LOCK','AUDIT_TRAIL')),
  retain_until       TIMESTAMPTZ,
  CHECK ((lake_protection = 'OBJECT_LOCK') = (retain_until IS NOT NULL)),
  lake_files         JSONB NOT NULL DEFAULT '[]',        -- [{path, bytes, sha256}], relative to the lake root
  -- The audit trail: each Library's cards form one hash chain (set by catalog_cards_chain, never by callers). A changed card no longer
  -- matches its hash, a removed one leaves a gap in chain_seq, and a removed tail is caught against a signed head kept elsewhere.
  chain_library      UUID NOT NULL REFERENCES library_nodes(node_id),
  chain_seq          BIGINT NOT NULL CHECK (chain_seq > 0),
  chain_hash         TEXT NOT NULL CHECK (chain_hash ~ '^[0-9a-f]{64}$'),
  UNIQUE (chain_library, chain_seq),
  UNIQUE (volume_node_id, version_num));
-- S12 feed sweeper: window boundaries by time.
CREATE INDEX catalog_cards_effective ON catalog_cards (effective_at) WHERE effective_at IS NOT NULL;
CREATE INDEX catalog_cards_expires ON catalog_cards (expires_at) WHERE expires_at IS NOT NULL;

-- What a card's chain hash covers, joined by '|': the previous hash (64 zeros for the first), card id, Edition name, content SHA-256, signature
-- (hex), signing key, lake reference, lake protection, retain-until and committed-at (microseconds since 1970; empty when null), and the lake
-- files (JSONB text). The lake audit recomputes it outside the database.
CREATE FUNCTION catalog_card_link(prev TEXT, c catalog_cards) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
  SELECT encode(sha256(convert_to(concat_ws('|', prev, c.card_id::text, c.edition_dn, c.sha256, encode(c.signature, 'hex'), c.signing_key_id,
    c.lake_snapshot_ref, c.lake_protection, COALESCE((extract(epoch FROM c.retain_until) * 1000000)::bigint::text, ''),
    (extract(epoch FROM c.committed_at) * 1000000)::bigint::text, c.lake_files::text), 'UTF8')), 'hex')
$$;

CREATE FUNCTION catalog_cards_chain() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE prev TEXT; seq BIGINT; lock_required BOOLEAN; days INT;
BEGIN
  SELECT l.node_id INTO NEW.chain_library FROM library_nodes v JOIN library_nodes l ON l.ltree_path = subpath(v.ltree_path, 0, 1)
    WHERE v.node_id = NEW.volume_node_id;
  -- one writer per Library at a time (the same lock the lake commit holds), so the chain never forks
  PERFORM pg_advisory_xact_lock(hashtextextended('suci-lake-editions:' || NEW.chain_library::text, 0));
  SELECT chain_seq, chain_hash INTO seq, prev FROM catalog_cards WHERE chain_library = NEW.chain_library ORDER BY chain_seq DESC LIMIT 1;
  NEW.chain_seq := COALESCE(seq, 0) + 1;
  NEW.committed_at := date_trunc('microseconds', COALESCE(NEW.committed_at, now()));
  -- never less protection than the Volume's nodes require (policies change under the same lock)
  SELECT bool_or(p.mode = 'OBJECT_LOCK'), max(p.retain_days) INTO lock_required, days FROM lake_protection_policies p
    JOIN library_nodes n USING (node_id) WHERE n.ltree_path @> (SELECT ltree_path FROM library_nodes WHERE node_id = NEW.volume_node_id);
  IF lock_required AND (NEW.lake_protection <> 'OBJECT_LOCK' OR NEW.retain_until < NEW.committed_at + make_interval(days => days)) THEN
    RAISE EXCEPTION 'suci: % needs Object Lock for % days', NEW.edition_dn, days USING ERRCODE = 'check_violation';
  END IF;
  NEW.chain_hash := catalog_card_link(COALESCE(prev, repeat('0', 64)), NEW);
  RETURN NEW;
END $$;

-- The protection each node requires, inherited down the tree: the strictest on the path decides (OBJECT_LOCK if any node above or at the
-- Volume requires it, for the longest retain_days among them; otherwise AUDIT_TRAIL), so a requirement set on a Wing cannot be undone
-- lower down. OBJECT_LOCK needs an object store whose bucket has Object Lock on. A requirement is never loosened where Editions already are.
CREATE TABLE lake_protection_policies (
  node_id       UUID PRIMARY KEY REFERENCES library_nodes(node_id),
  mode          TEXT NOT NULL CHECK (mode IN ('OBJECT_LOCK','AUDIT_TRAIL')),
  retain_days   INT CHECK (retain_days BETWEEN 1 AND 36500),
  CHECK ((mode = 'OBJECT_LOCK') = (retain_days IS NOT NULL)),
  set_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  set_by        TEXT NOT NULL);

-- The Receiving Dock (F-DOCK-01, §8.7): every Edition arrives as an acquisition and runs the saga's steps. Committing the Edition to the lake
-- is the point of truth and happens on arrival; the later steps are rows in work_queue that any node takes. A step done is recorded once in
-- saga_steps, in the same transaction as its results and the next step's work: a step retried after a crash finds its row and does
-- nothing twice. Progress is written to progress_events (stream dock:<acquisition id>), so a watcher resumes on any node.
CREATE TABLE acquisitions (
  acquisition_id  UUID PRIMARY KEY,
  card_id         UUID UNIQUE NOT NULL REFERENCES catalog_cards(card_id),
  volume_node_id  UUID NOT NULL REFERENCES library_nodes(node_id),
  acquired_by     TEXT NOT NULL,
  state           TEXT NOT NULL DEFAULT 'RUNNING' CHECK (state IN ('RUNNING','DONE','FAILED','HELD')),   -- HELD: on the Hold Shelf
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at     TIMESTAMPTZ,
  error           TEXT,
  idem_key        TEXT,                               -- the Idempotency-Key it came with: committed with the Edition, so a retry after
  UNIQUE (acquired_by, idem_key));                    --   a node died mid-request finds it instead of making a second Edition
CREATE INDEX acquisitions_by ON acquisitions (acquired_by, created_at DESC);
CREATE INDEX acquisitions_volume ON acquisitions (volume_node_id, created_at DESC);

CREATE TABLE saga_steps (
  card_id     UUID NOT NULL REFERENCES catalog_cards(card_id),
  step        TEXT NOT NULL CHECK (step IN ('authorize','resolve','commit','extract','validate','graph','index','publish')),
  done_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  node_id     TEXT NOT NULL,                          -- the node that did it
  detail      JSONB NOT NULL DEFAULT '{}',
  PRIMARY KEY (card_id, step));
-- Sprint 9: extract2 (Tier 2 entity mentions, off unless a subtree turns it on) after extract; route (the Edition's Domain KG slices)
-- after graph, in that step's transaction.
ALTER TABLE saga_steps DROP CONSTRAINT saga_steps_step_check, ADD CONSTRAINT saga_steps_step_check
  CHECK (step IN ('authorize','resolve','commit','extract','extract2','validate','graph','route','index','publish'));
-- Sprint 10: facts (quantities as data, after extract2 and before validate); tables and extract3 are recorded here when they run, but they are
-- work_queue kinds after publish (lake-tables, extract3), never saga steps that publish waits for.
ALTER TABLE saga_steps DROP CONSTRAINT saga_steps_step_check, ADD CONSTRAINT saga_steps_step_check
  CHECK (step IN ('authorize','resolve','commit','extract','extract2','facts','validate','graph','route','index','publish','tables','extract3'));

-- The Hold Shelf (Sprint 8): an Edition the Dock's validate step refused (SHACL violations, a class no bound ontology declares, front matter
-- that cannot be read) waits here, unseen by readers (reader_edition needs PUBLISHED or RELEASED), until a curator validates it again,
-- releases it or withdraws it. At most one open hold per card. A row is evidence: once written, only the resolution (resolved_at,
-- resolution, resolved_by, together, with the note in the same change) may be filled in, once; and shredding the Edition (a SHREDDED event
-- first) empties report_ttl (the report quotes its content), keeping report_sha256 as the proof. Never deleted.
CREATE TABLE hold_shelf (
  hold_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id        UUID NOT NULL REFERENCES catalog_cards(card_id),
  held_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  -- REVIEW (Sprint 17): acquired under a node with a review workflow (workflow_bindings) and waiting for its run; report_ttl is then null
  -- and report_sha256 is the workflow definition's sha256. The last approval releases it (RELEASED), as a curator's release does.
  reason         TEXT NOT NULL CHECK (reason IN ('SHACL','UNKNOWN_CLASS','UNPARSEABLE','REVIEW')),
  bindings       JSONB NOT NULL DEFAULT '[]',          -- [{ontologyIri, versionIri, from}]: what it was validated against
  report_ttl     TEXT,                                 -- the canonical SHACL validation report (Turtle); null once shredded
  report_sha256  TEXT NOT NULL CHECK (report_sha256 ~ '^[0-9a-f]{64}$'),
  violations     INT NOT NULL DEFAULT 0 CHECK (violations >= 0),
  resolved_at    TIMESTAMPTZ,
  resolution     TEXT CHECK (resolution IN ('REVALIDATED','RELEASED','WITHDRAWN')),
  resolved_by    TEXT,
  note           TEXT,                                 -- the releaser's or withdrawer's reason
  CHECK ((resolved_at IS NULL) = (resolution IS NULL) AND (resolved_at IS NULL) = (resolved_by IS NULL)),
  CHECK (resolved_at IS NULL OR resolved_at >= held_at),
  CHECK (note IS NULL OR resolved_at IS NOT NULL));
CREATE UNIQUE INDEX hold_shelf_open ON hold_shelf (card_id) WHERE resolved_at IS NULL;
CREATE INDEX hold_shelf_card ON hold_shelf (card_id, held_at);

CREATE FUNCTION hold_shelf_only_resolve() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE o JSONB; n JSONB;
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: Hold Shelf rows are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  o := to_jsonb(OLD); n := to_jsonb(NEW);
  IF (OLD.resolved_at IS NOT NULL AND (n -> 'resolved_at', n -> 'resolution', n -> 'resolved_by') IS DISTINCT FROM (o -> 'resolved_at', o -> 'resolution', o -> 'resolved_by'))
     -- the note is the resolver's reason: written by the update that resolves, never before or after it
     OR (NEW.note IS DISTINCT FROM OLD.note AND NOT (OLD.resolved_at IS NULL AND NEW.resolved_at IS NOT NULL))
     OR (OLD.report_ttl IS NULL AND NEW.report_ttl IS NOT NULL)
     -- the report quotes the Edition: it is emptied only because the Edition was shredded, never to hide it
     OR (OLD.report_ttl IS NOT NULL AND NEW.report_ttl IS NULL
         AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = OLD.card_id AND e.kind = 'SHREDDED'))
     OR (NEW.report_ttl IS NOT NULL AND NEW.report_ttl <> OLD.report_ttl)
     OR (n - 'resolved_at' - 'resolution' - 'resolved_by' - 'note' - 'report_ttl') <> (o - 'resolved_at' - 'resolution' - 'resolved_by' - 'note' - 'report_ttl') THEN
    RAISE EXCEPTION 'suci: a hold is only resolved, noted or emptied by shredding, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER hold_shelf_resolve_only BEFORE UPDATE OR DELETE ON hold_shelf FOR EACH ROW EXECUTE FUNCTION hold_shelf_only_resolve();

-- What extraction found (F-EXT-01): a projection of the Edition, rebuilt by running its tier again (never edited by hand)
CREATE TABLE extractions (
  card_id     UUID NOT NULL REFERENCES catalog_cards(card_id),
  tier        SMALLINT NOT NULL CHECK (tier IN (1, 2, 3)),
  ordinal     INT NOT NULL,                           -- the order the tier reported them: the same on every run
  kind        TEXT NOT NULL CHECK (kind IN ('FRONTMATTER','TABLE','IDENTIFIER','TERM','AMOUNT')),
  label       TEXT NOT NULL,                          -- the key, identifier scheme, concept or currency
  value       JSONB NOT NULL,
  span_ref    TEXT NOT NULL,                          -- char=start,end into the Edition's text (RFC 5147)
  recorded_at TIMESTAMPTZ NOT NULL DEFAULT now(),     -- Sprint 10: when the row was recorded (see the Tier 3 note below)
  PRIMARY KEY (card_id, tier, ordinal));
CREATE INDEX extractions_find ON extractions (kind, label);
-- Sprint 9: Tier 2 finds ENTITY mentions (label: the entity label asked for; value: {text, score}).
ALTER TABLE extractions DROP CONSTRAINT extractions_kind_check, ADD CONSTRAINT extractions_kind_check
  CHECK (kind IN ('FRONTMATTER','TABLE','IDENTIFIER','TERM','AMOUNT','ENTITY'));
-- Sprint 10: Tier 3 finds FACT and RELATION items. Tier 3 runs after publish, so its rows carry when they were recorded and an as-of read
-- filters recorded_at <= knownAt (otherwise a read as of before the run would show them). A re-run appends; it never replaces rows.
ALTER TABLE extractions DROP CONSTRAINT extractions_kind_check, ADD CONSTRAINT extractions_kind_check
  CHECK (kind IN ('FRONTMATTER','TABLE','IDENTIFIER','TERM','AMOUNT','ENTITY','FACT','RELATION'));

-- Visibility windows (owner's rule): a document (Volume) and each Edition may have an optional effective time, before which readers do not
-- see it, and an optional expiry, after which they do not see it. Nothing is deleted: Curators, auditors, the Time Machine and Exam Rooms
-- still see every Edition. An Edition's window is signed with it (fixed); a document's window can change, so it is kept bitemporally.
CREATE TABLE volume_windows (
  volume_node_id UUID NOT NULL REFERENCES library_nodes(node_id),
  effective_at  TIMESTAMPTZ,
  expires_at    TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL,
  PRIMARY KEY (volume_node_id, tx_from),
  CHECK (expires_at IS NULL OR effective_at IS NULL OR expires_at > effective_at),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX volume_windows_current ON volume_windows (volume_node_id) WHERE tx_to IS NULL;
-- S12 feed sweeper: boundaries are found by time without reading the whole table.
CREATE INDEX volume_windows_effective ON volume_windows (effective_at) WHERE tx_to IS NULL AND effective_at IS NOT NULL;
CREATE INDEX volume_windows_expires ON volume_windows (expires_at) WHERE tx_to IS NULL AND expires_at IS NOT NULL;

-- Inside a window at a time: null bounds are open.
CREATE FUNCTION visible_at(effective TIMESTAMPTZ, expires TIMESTAMPTZ, at TIMESTAMPTZ) RETURNS BOOLEAN
  LANGUAGE sql IMMUTABLE PARALLEL SAFE AS
  $$ SELECT (effective IS NULL OR effective <= at) AND (expires IS NULL OR expires > at) $$;

-- Lifecycle as events: supersession, quarantine, release, holds, shredding
CREATE TABLE edition_events (
  event_id   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id    UUID NOT NULL REFERENCES catalog_cards(card_id),
  kind       TEXT NOT NULL CHECK (kind IN ('PUBLISHED','SUPERSEDED','QUARANTINED','RELEASED','HELD','UNHELD','SHREDDED')),
  at         TIMESTAMPTZ NOT NULL DEFAULT now(),
  actor      TEXT NOT NULL,
  detail     JSONB);
CREATE INDEX edition_events_card ON edition_events (card_id, at);

-- Whether readers may see an Edition, as the system knew it at known_at (Sprint 8): the Dock published it (PUBLISHED) or a curator released
-- it from the Hold Shelf (RELEASED) by then, and it was not quarantined (unless released after) nor shredded by then. Committing alone is not
-- enough: an Edition the SHACL gate held, or one the Dock has not finished, is never shown. HELD/UNHELD are legal holds and change nothing.
-- A quarantine and a release at the same instant leave it hidden.
CREATE FUNCTION edition_readable(card UUID, known_at TIMESTAMPTZ) RETURNS BOOLEAN
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$
  SELECT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = card AND e.kind IN ('PUBLISHED','RELEASED') AND e.at <= known_at)
     AND NOT EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = card AND e.at <= known_at
                        AND (e.kind = 'SHREDDED'
                             OR (e.kind = 'QUARANTINED' AND NOT EXISTS (SELECT 1 FROM edition_events r WHERE r.card_id = card
                                   AND r.kind = 'RELEASED' AND r.at > e.at AND r.at <= known_at))))
$$;

-- The Edition a reader sees of a document at a time, as the system knew it then (known_at): among the Editions committed and readable
-- (edition_readable) by known_at, the newest one already effective at `at`. A held or quarantined @3 therefore leaves readers on @2. If that
-- one has expired, or the document's own window is shut, the reader sees nothing: an expired Edition never brings back the one it replaced.
-- A Curator view uses catalog_cards directly.
CREATE FUNCTION reader_edition(volume UUID, at TIMESTAMPTZ, known_at TIMESTAMPTZ) RETURNS UUID
  LANGUAGE sql STABLE PARALLEL SAFE AS
$$
  WITH newest AS (
    SELECT card_id, effective_at, expires_at FROM catalog_cards
     WHERE volume_node_id = volume AND committed_at <= known_at AND (effective_at IS NULL OR effective_at <= at)
       AND edition_readable(card_id, known_at)
     ORDER BY version_num DESC LIMIT 1)
  SELECT n.card_id FROM newest n
   WHERE visible_at(n.effective_at, n.expires_at, at)
     AND NOT EXISTS (SELECT 1 FROM volume_windows w WHERE w.volume_node_id = volume
                        AND w.tx_from <= known_at AND (w.tx_to IS NULL OR w.tx_to > known_at)
                        AND NOT visible_at(w.effective_at, w.expires_at, at))
$$;

-- The publication log (Sprint 10): every change to what readers may see of a document, in position order, written by the change's own
-- transaction (the triggers below). VisibleNow (Sprint 10), search (S11) and the change feed (S12) read this one log, each with OutboxCursor:
-- only rows whose transaction is older than every one still running, and positions without a gap (a lower position may commit later).
--   PUBLISHED, RELEASED, QUARANTINED, SUPERSEDED, SHREDDED: an Edition event (card_id set);
--   HELD, UNHELD (Sprint 12): a legal hold placed or lifted (card_id set). It changes nothing a reader sees; only curators hear of it;
--   WINDOW: the document's own window changed (card_id null);
--   WINDOW_OPENED, WINDOW_CLOSED (Sprint 12): a window boundary passed. No transaction changes anything then, so the feed's sweeper writes the
--     row under a lease, with at set to the boundary rather than the sweep;
--   ONTOLOGY_PUBLISHED (subject: the ontology IRI), MODEL_CARD_APPROVED (subject: the model card id), EXAM_COMPLETED (subject: the exam run
--     id): not about a document;
--   ACL_CHANGED, ROLE_CHANGED: who may read changed at node_id (null: the whole installation).
-- A row names the document; which Edition a reader then sees is still answered by reader_edition. Append-only, except that rows older than the
-- feed's retention are pruned by publication_log_prune and nothing else (below).
CREATE TABLE publication_log (
  position       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  kind           TEXT NOT NULL CONSTRAINT publication_log_kind CHECK (kind IN ('PUBLISHED','RELEASED','QUARANTINED','SUPERSEDED','SHREDDED',
                   'HELD','UNHELD','WINDOW','WINDOW_OPENED','WINDOW_CLOSED','ONTOLOGY_PUBLISHED','MODEL_CARD_APPROVED','EXAM_COMPLETED',
                   'ACL_CHANGED','ROLE_CHANGED')),
  volume_node_id UUID REFERENCES library_nodes(node_id),
  card_id        UUID REFERENCES catalog_cards(card_id),
  node_id        UUID REFERENCES library_nodes(node_id),
  subject        TEXT,
  tx_id          xid8 NOT NULL DEFAULT pg_current_xact_id(),
  at             TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT publication_log_document CHECK ((kind IN ('PUBLISHED','RELEASED','QUARANTINED','SUPERSEDED','SHREDDED','HELD','UNHELD','WINDOW',
                   'WINDOW_OPENED','WINDOW_CLOSED')) = (volume_node_id IS NOT NULL)),
  CONSTRAINT publication_log_card CHECK ((kind IN ('PUBLISHED','RELEASED','QUARANTINED','SUPERSEDED','SHREDDED','HELD','UNHELD')) = (card_id IS NOT NULL)),
  CONSTRAINT publication_log_node CHECK (node_id IS NULL OR kind IN ('ACL_CHANGED','ROLE_CHANGED')),
  CONSTRAINT publication_log_subject CHECK ((kind IN ('ONTOLOGY_PUBLISHED','MODEL_CARD_APPROVED','EXAM_COMPLETED')) = (subject IS NOT NULL)));
CREATE INDEX publication_log_volume ON publication_log (volume_node_id, position);
-- the feed's retention prune walks the oldest rows
CREATE INDEX publication_log_at ON publication_log (at);

-- A log's writer has its transaction id before it takes a position: a gap in the positions is then always held by a transaction a reader can
-- wait for (OutboxCursor). Column defaults alone would take the position first.
CREATE FUNCTION log_writer_id() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  PERFORM pg_current_xact_id();
  RETURN NULL;
END $$;
CREATE TRIGGER publication_log_writer_id BEFORE INSERT ON publication_log FOR EACH STATEMENT EXECUTE FUNCTION log_writer_id();

-- Each statement's rows are logged in one INSERT, and each document they touch is announced once on suci_visibility (a hint for VisibleNow on
-- every node: it still reads the log itself, so a lost notification only delays it). Legal holds are logged for curators but change nothing a
-- reader sees, so they neither refresh search's copy nor announce.
CREATE FUNCTION publication_log_editions() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE v UUID;
BEGIN
  INSERT INTO publication_log (kind, volume_node_id, card_id)
    SELECT e.kind, cc.volume_node_id, e.card_id FROM written e JOIN catalog_cards cc ON cc.card_id = e.card_id
     ORDER BY e.at, e.event_id;
  FOR v IN SELECT DISTINCT cc.volume_node_id FROM written e JOIN catalog_cards cc ON cc.card_id = e.card_id
            WHERE e.kind IN ('PUBLISHED','RELEASED','QUARANTINED','SUPERSEDED','SHREDDED') ORDER BY 1 LOOP
    PERFORM chunk_index_refresh(v);                    -- search's copy, in the same transaction
    PERFORM pg_notify('suci_visibility', v::text);
  END LOOP;
  RETURN NULL;
END $$;
CREATE TRIGGER edition_events_publication_log AFTER INSERT ON edition_events REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_editions();

CREATE FUNCTION publication_log_windows() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE v UUID;
BEGIN
  FOR v IN SELECT DISTINCT w.volume_node_id FROM written w ORDER BY 1 LOOP
    INSERT INTO publication_log (kind, volume_node_id) VALUES ('WINDOW', v);
    PERFORM chunk_index_refresh(v);
    PERFORM pg_notify('suci_visibility', v::text);
  END LOOP;
  RETURN NULL;
END $$;
-- a window is changed by closing the current row (UPDATE) and adding the new one (INSERT); one trigger per event, because a trigger with
-- transition tables has one event
CREATE TRIGGER volume_windows_publication_log_ins AFTER INSERT ON volume_windows REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_windows();
CREATE TRIGGER volume_windows_publication_log_upd AFTER UPDATE ON volume_windows REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_windows();

-- (No materialised "current Edition" view: what a reader sees depends on who, when and what they knew, so it is always
-- answered by reader_edition() / edition_readable() and never cached in a view that could drift from the publication rule.)

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Passages (Sprint 11): the authoritative copy of every Edition's text as search reads it, whatever the Edition's state; written by the Dock's
-- index step. No path is copied here, so moving a node rewrites no passage. An Edition with a key has its text sealed under that key
-- (content_enc), so shredding covers it; the heading is plain, and the shred deletes the rows. What readers search is a separate copy that holds
-- only Editions they can see now (chunk_index).
CREATE TABLE catalog_chunks (
  chunk_id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  card_id         UUID NOT NULL REFERENCES catalog_cards(card_id),
  card_no         BIGINT NOT NULL,
  ordinal         INT NOT NULL CHECK (ordinal >= 0),
  kind            TEXT NOT NULL CHECK (kind IN ('TEXT','TABLE')),
  lang            TEXT NOT NULL,                      -- the front matter's language, else und
  heading         TEXT NOT NULL,                      -- the headings above it, outermost first; empty for none
  span_ref        TEXT NOT NULL,                      -- char=start,end into the Edition's text, as extractions have it
  words           INT NOT NULL,
  chunk_sha256    TEXT NOT NULL,
  chunker_version TEXT NOT NULL,
  content         TEXT,
  content_enc     BYTEA,
  lex             TSVECTOR NOT NULL DEFAULT '',       -- its terms and the headings', made in Java (Analyzer); readable, so a shred deletes them
  lex_length      INT NOT NULL DEFAULT 0,             -- how many terms, repeats included
  UNIQUE (card_id, ordinal),
  CONSTRAINT catalog_chunks_one_text CHECK ((content IS NULL) <> (content_enc IS NULL)));

-- What an Edition's passages were made with, also when there are none (a document with no text): how the re-index sweep finds Editions never
-- indexed, or indexed by an older version, without reading a document. A row goes with the passages when they are deleted.
CREATE TABLE chunk_state (
  card_id    UUID PRIMARY KEY REFERENCES catalog_cards(card_id) ON DELETE CASCADE,
  version    TEXT NOT NULL,                           -- the chunker, analyzer and reader versions
  passages   INT NOT NULL,
  vectors_of TEXT,                                    -- the model every passage has a vector of; null until then
  indexed_at TIMESTAMPTZ NOT NULL DEFAULT now());

-- Deletes Editions' passages for good (a shred, search turned off) and asks for a vacuum of each Library that lost some. The request carries this
-- transaction's id: a vacuum started while any transaction can still see the rows would leave them.
CREATE FUNCTION chunks_erase(cards UUID[]) RETURNS VOID LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  -- the documents' locks first, in the order a refresh and a writer take them: their counts are set again below
  PERFORM 1 FROM chunk_index_documents d WHERE d.volume_node_id IN (SELECT cc.volume_node_id FROM catalog_cards cc WHERE cc.card_id = ANY (cards))
   ORDER BY d.volume_node_id FOR UPDATE;
  DELETE FROM chunk_state WHERE card_id = ANY (cards);
  WITH gone AS (DELETE FROM catalog_chunks WHERE card_id = ANY (cards) RETURNING card_id)
    INSERT INTO work_queue (kind, partition_key, payload)
    SELECT DISTINCT 'shred-vacuum', l.node_id::text, jsonb_build_object('library', l.node_id, 'xid', pg_current_xact_id()::text)
      FROM (SELECT DISTINCT card_id FROM gone) g JOIN catalog_cards cc USING (card_id) JOIN library_nodes n ON n.node_id = cc.volume_node_id
      JOIN library_nodes l ON l.ltree_path = subpath(n.ltree_path, 0, 1);
  -- the copy lost the passages with them (the cascade): the counts follow
  UPDATE chunk_index_documents d SET passages = (SELECT count(*) FROM chunk_index i WHERE i.volume_node_id = d.volume_node_id)
   WHERE d.volume_node_id IN (SELECT cc.volume_node_id FROM catalog_cards cc WHERE cc.card_id = ANY (cards));
END $$;

-- Where search is turned off (Sprint 11): a node and everything under it, with no exception lower down (an MNPI Wing). Turning it off deletes the
-- passages there in the same transaction, and nothing there is indexed while it is off; who did it, and when, is in the audit log too.
-- The shred vacuum waits for every snapshot that may still see deleted passages, which it can see only with pg_read_all_stats. Granted where
-- this role may grant it; elsewhere an administrator grants it (LIMITS), and the vacuum still never reports rows as gone that PostgreSQL kept.
DO $$ BEGIN
  EXECUTE format('GRANT pg_read_all_stats TO %I', current_user);
EXCEPTION WHEN insufficient_privilege OR invalid_grant_operation THEN
  RAISE NOTICE 'pg_read_all_stats was not granted to %: grant it for the shred vacuum', current_user;
END $$;

CREATE TABLE search_off (
  node_id  UUID PRIMARY KEY REFERENCES library_nodes(node_id),
  set_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  set_by   TEXT NOT NULL,
  reason   TEXT NOT NULL);

CREATE FUNCTION search_is_off(node UUID) RETURNS BOOLEAN LANGUAGE sql STABLE AS $$
  SELECT EXISTS (SELECT 1 FROM search_off s JOIN library_nodes o ON o.node_id = s.node_id JOIN library_nodes n ON n.node_id = node
                  WHERE o.ltree_path @> n.ltree_path)
$$;

-- Whether an Edition's passages may be written, held true until the caller's transaction ends: turning search off waits for it (and then deletes
-- what it wrote), and so does moving the document.
CREATE FUNCTION chunks_may_be_written(card UUID) RETURNS BOOLEAN LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE volume UUID;
BEGIN
  LOCK TABLE search_off IN SHARE MODE;
  SELECT n.node_id INTO volume FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = card FOR SHARE OF n;
  RETURN NOT search_is_off(volume);
END $$;

-- Deletes the passages under a node if search is off there: after turning it off, and after a move.
CREATE FUNCTION search_off_apply(node UUID) RETURNS VOID LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF search_is_off(node) THEN
    PERFORM chunks_erase(ARRAY(SELECT cc.card_id FROM library_nodes o JOIN library_nodes n ON n.ltree_path <@ o.ltree_path
      JOIN catalog_cards cc ON cc.volume_node_id = n.node_id WHERE o.node_id = node));
  END IF;
END $$;
CREATE FUNCTION search_off_set() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  PERFORM search_off_apply(NEW.node_id);
  RETURN NULL;
END $$;
CREATE TRIGGER search_off_deletes AFTER INSERT ON search_off FOR EACH ROW EXECUTE FUNCTION search_off_set();

-- What readers search (Sprint 11): the passages of the Editions a reader can see now (reader_edition), and of no other. Kept by
-- chunk_index_refresh in the transaction of the change itself (the publication log's triggers), so a quarantined, superseded or shredded
-- Edition leaves with the commit that hides it. What changes by the clock alone is bounded by window_to: a query must ask for
-- (window_to IS NULL OR window_to > now()), and chunk_index_sweep then brings the document up to date. The Library Card is applied by the
-- query, and it confirms its hits against the publication rule as every reader query does. 16 fixed partitions, so no DDL at run time.
CREATE TABLE chunk_index (
  chunk_id       BIGINT NOT NULL REFERENCES catalog_chunks(chunk_id) ON DELETE CASCADE,   -- a shred deletes the passage, and this with it
  library_id     UUID NOT NULL,
  volume_node_id UUID NOT NULL,
  card_no        BIGINT NOT NULL,
  lang           TEXT NOT NULL,
  lex            TSVECTOR NOT NULL DEFAULT '',
  lex_length     INT NOT NULL DEFAULT 0,
  window_to      TIMESTAMPTZ,                         -- the first instant at which what readers see of the document may change
  -- scope keys (S11 search speed §4): a reader's scope is tested as a hash probe on these, never by joining the tree. Set by the refresh and
  -- by a move (chunk_index_rekey); the wing is the node at depth 2 above the document (the Library if there is none), the shelf its parent.
  wing_node_id   UUID NOT NULL,
  shelf_node_id  UUID NOT NULL,
  -- the language whose terms the passage has (Analyzer.group): its own if it has a stemmer, else und
  lang_group     TEXT NOT NULL GENERATED ALWAYS AS (CASE WHEN lang IN ('en', 'fr', 'de') THEN lang ELSE 'und' END) STORED,
  -- (S12) the terms without their positions, kept in the row (STORAGE MAIN: compressed, not moved out), so matching never reads the
  -- out-of-line lex; lex, with positions, is read only for the passages being scored
  lex_terms      TSVECTOR STORAGE MAIN NOT NULL GENERATED ALWAYS AS (strip(lex)) STORED,
  -- (S12) the row's scope keys as one array, so the keyword index tests a carved scope in the same scan as the terms (GIN-first words):
  -- the index intersects them itself and only rows in scope reach the table
  scope_keys     UUID[] NOT NULL GENERATED ALWAYS AS (ARRAY[library_id, wing_node_id, shelf_node_id, volume_node_id]) STORED,
  PRIMARY KEY (chunk_id, library_id)) PARTITION BY HASH (library_id);
CREATE INDEX chunk_index_volume ON chunk_index (volume_node_id);
-- fastupdate off (S12): no pending list, which every scan reads whole, so a carved reader's GIN-first scan would take longer for
-- passages written lately anywhere in the partition, hidden ones included; each write updates the index at once instead
CREATE INDEX chunk_index_lex ON chunk_index USING GIN (lang_group, lex_terms, scope_keys) WITH (fastupdate = off);
DO $$ BEGIN
  FOR i IN 0..15 LOOP
    EXECUTE format('CREATE TABLE chunk_index_p%s PARTITION OF chunk_index FOR VALUES WITH (MODULUS 16, REMAINDER %s)', lpad(i::text, 2, '0'), i);
  END LOOP;
END $$;

-- A passage's vector in the model readers search with (Sprint 11), copied from chunk_vectors by the refresh; both null until the embed job has run.
-- (S15) halfvec with no size: the size is the model's (embed_models.dimensions), and each model's HNSW index casts to it (embed_model_index).
ALTER TABLE chunk_index ADD COLUMN model_id TEXT, ADD COLUMN embedding halfvec,
  ADD CONSTRAINT chunk_index_vector_with_its_model CHECK ((model_id IS NULL) = (embedding IS NULL));

-- One row for each document: the lock that makes its refreshes take turns, when the clock next changes what readers see of it, and how many
-- of its passages chunk_index holds (search chooses its route by the scope's sum of these, never by counting passages).
CREATE TABLE chunk_index_documents (
  volume_node_id UUID PRIMARY KEY REFERENCES library_nodes(node_id),
  next_at        TIMESTAMPTZ,
  passages       INT NOT NULL DEFAULT 0 CHECK (passages >= 0),
  -- the document's scope keys, as on its rows: a scope's passages are summed by key, without reading the tree (null until the first refresh)
  library_id     UUID,
  wing_node_id   UUID,
  shelf_node_id  UUID);
CREATE INDEX chunk_index_documents_due ON chunk_index_documents (next_at) WHERE next_at IS NOT NULL;
CREATE INDEX chunk_index_documents_library ON chunk_index_documents (library_id) WHERE passages > 0;
CREATE INDEX chunk_index_documents_wing ON chunk_index_documents (wing_node_id) WHERE passages > 0;
CREATE INDEX chunk_index_documents_shelf ON chunk_index_documents (shelf_node_id) WHERE passages > 0;

-- A document's scope keys from where it sits now: its Library, the node at depth 2 above it (the Library if there is none), its parent.
CREATE FUNCTION chunk_index_keys(volume UUID, OUT library UUID, OUT wing UUID, OUT shelf UUID) LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT l.node_id, w.node_id, s.node_id FROM library_nodes n
    JOIN library_nodes l ON l.ltree_path = subpath(n.ltree_path, 0, 1)
    JOIN library_nodes w ON w.ltree_path = subpath(n.ltree_path, 0, GREATEST(1, LEAST(2, nlevel(n.ltree_path) - 1)))
    JOIN library_nodes s ON s.ltree_path = subpath(n.ltree_path, 0, GREATEST(1, nlevel(n.ltree_path) - 1))
   WHERE n.node_id = volume
$$;

-- A passage written without its scope keys (a bulk load, a test) gets them from where its document sits; the refresh gives them itself.
CREATE FUNCTION chunk_index_keys_fill() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE k RECORD;
BEGIN
  SELECT * INTO k FROM chunk_index_keys(NEW.volume_node_id);
  NEW.wing_node_id := COALESCE(NEW.wing_node_id, k.wing);
  NEW.shelf_node_id := COALESCE(NEW.shelf_node_id, k.shelf);
  RETURN NEW;
END $$;
CREATE TRIGGER chunk_index_keys_fill BEFORE INSERT ON chunk_index FOR EACH ROW WHEN (NEW.wing_node_id IS NULL OR NEW.shelf_node_id IS NULL)
  EXECUTE FUNCTION chunk_index_keys_fill();

-- Sets a document's scope keys, on its row here and on its passages, to where it sits now; holds the document's lock, so a refresh waits for
-- the move that called it and then sees where the document went. Returns how many passages it changed.
CREATE FUNCTION chunk_index_rekey(volume UUID) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE k RECORD; n INT;
BEGIN
  INSERT INTO chunk_index_documents AS d (volume_node_id) VALUES (volume) ON CONFLICT (volume_node_id) DO UPDATE SET next_at = d.next_at;
  SELECT * INTO k FROM chunk_index_keys(volume);
  UPDATE chunk_index_documents d SET library_id = k.library, wing_node_id = k.wing, shelf_node_id = k.shelf WHERE d.volume_node_id = volume
     AND (d.library_id, d.wing_node_id, d.shelf_node_id) IS DISTINCT FROM (k.library, k.wing, k.shelf);
  UPDATE chunk_index i SET wing_node_id = k.wing, shelf_node_id = k.shelf WHERE i.volume_node_id = volume
     AND (i.wing_node_id, i.shelf_node_id) IS DISTINCT FROM (k.wing, k.shelf);
  GET DIAGNOSTICS n = ROW_COUNT;
  RETURN n;
END $$;

-- After a move: the scope keys of every document under the node's new place, in document order (the order refreshes lock in).
CREATE FUNCTION chunk_index_rekey_under(node UUID) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE v UUID; n INT := 0;
BEGIN
  FOR v IN SELECT d.node_id FROM library_nodes o JOIN library_nodes d ON d.ltree_path <@ o.ltree_path AND d.node_type = 'VOLUME' WHERE o.node_id = node
            ORDER BY d.node_id LOOP
    n := n + chunk_index_rekey(v);
  END LOOP;
  RETURN n;
END $$;

-- Makes the search copy of one document what a reader sees of it now. The row lock comes first, and clock_timestamp() after it: a refresh that
-- waited for another then sees what that one committed (READ COMMITTED takes a new snapshot for each statement), where now() is still the time
-- its own transaction began.
CREATE FUNCTION chunk_index_refresh(volume UUID) RETURNS VOID LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE t TIMESTAMPTZ; shown UUID; shown_no BIGINT; k RECORD; next TIMESTAMPTZ;
BEGIN
  INSERT INTO chunk_index_documents (volume_node_id) VALUES (volume) ON CONFLICT (volume_node_id) DO UPDATE SET next_at = NULL;
  SELECT * INTO k FROM chunk_index_keys(volume);       -- after the lock: a move that held it has committed, and this sees where it put the document
  UPDATE chunk_index_documents d SET library_id = k.library, wing_node_id = k.wing, shelf_node_id = k.shelf WHERE d.volume_node_id = volume
     AND (d.library_id, d.wing_node_id, d.shelf_node_id) IS DISTINCT FROM (k.library, k.wing, k.shelf);
  t := clock_timestamp();
  shown := reader_edition(volume, t, t);
  SELECT min(b.at) INTO next FROM (
      SELECT x.at FROM catalog_cards cc, LATERAL (VALUES (cc.effective_at), (cc.expires_at), (cc.committed_at)) x(at) WHERE cc.volume_node_id = volume
      UNION ALL SELECT x.at FROM volume_windows w, LATERAL (VALUES (w.effective_at), (w.expires_at), (w.tx_from), (w.tx_to)) x(at)
       WHERE w.volume_node_id = volume AND (w.tx_to IS NULL OR w.tx_to > t)
      UNION ALL SELECT e.at FROM edition_events e JOIN catalog_cards cc ON cc.card_id = e.card_id WHERE cc.volume_node_id = volume) b
   WHERE b.at > t;
  UPDATE chunk_index_documents SET next_at = next WHERE volume_node_id = volume AND next IS NOT NULL;
  SELECT cc.card_no INTO shown_no FROM catalog_cards cc WHERE cc.card_id = shown;
  DELETE FROM chunk_index i WHERE i.volume_node_id = volume AND i.card_no IS DISTINCT FROM shown_no;
  IF shown IS NOT NULL THEN
    UPDATE chunk_index i SET window_to = next WHERE i.volume_node_id = volume AND i.window_to IS DISTINCT FROM next;
    -- a move stays within its Library, so library_id never changes; the wing and shelf follow a move (chunk_index_rekey)
    INSERT INTO chunk_index (chunk_id, library_id, volume_node_id, card_no, lang, lex, lex_length, window_to, wing_node_id, shelf_node_id)
      SELECT c.chunk_id, k.library, volume, c.card_no, c.lang, c.lex, c.lex_length, next, k.wing, k.shelf FROM catalog_chunks c WHERE c.card_id = shown
         AND NOT EXISTS (SELECT 1 FROM chunk_index i WHERE i.chunk_id = c.chunk_id);
  END IF;
  PERFORM chunk_index_vectors(volume);
  UPDATE chunk_index_documents d SET passages = c.n FROM (SELECT count(*)::int AS n FROM chunk_index i WHERE i.volume_node_id = volume) c
   WHERE d.volume_node_id = volume AND d.passages IS DISTINCT FROM c.n;
END $$;

-- Refreshes the documents the clock has changed; any number of nodes may run it at once. Returns how many it did.
CREATE FUNCTION chunk_index_sweep(most INT) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE v UUID; n INT := 0;
BEGIN
  FOR v IN SELECT d.volume_node_id FROM chunk_index_documents d WHERE d.next_at <= clock_timestamp() ORDER BY d.volume_node_id LIMIT most
            FOR UPDATE SKIP LOCKED LOOP
    PERFORM chunk_index_refresh(v);
    n := n + 1;
  END LOOP;
  RETURN n;
END $$;

-- Search models and statistics (Sprint 11). Keyword ranking uses how rare a term was when a version of the statistics was made, never what the
-- documents say now, so hidden documents cannot move a visible one and an answer can be replayed. A version is never changed; which one is in
-- use, like which embedding model, is a maker-checker decision.
CREATE TABLE lex_stats_versions (
  stats_version  TEXT PRIMARY KEY CHECK (stats_version ~ '^[a-z0-9][a-z0-9.-]{0,62}$'),
  source         TEXT NOT NULL,                       -- the signed pack, or the subtree it was built from
  analyzer       TEXT NOT NULL,                       -- terms of another analyzer version do not match these
  sha256         TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  created_by     TEXT NOT NULL);
CREATE TABLE lex_stats_languages (
  stats_version  TEXT NOT NULL REFERENCES lex_stats_versions(stats_version),
  lang           TEXT NOT NULL,
  passages       BIGINT NOT NULL CHECK (passages > 0),
  average_length DOUBLE PRECISION NOT NULL CHECK (average_length > 0),
  highest_idf    DOUBLE PRECISION NOT NULL CHECK (highest_idf > 0),
  PRIMARY KEY (stats_version, lang));
CREATE TABLE lex_stats (
  stats_version  TEXT NOT NULL,
  lang           TEXT NOT NULL,
  term           TEXT NOT NULL,
  idf            DOUBLE PRECISION NOT NULL CHECK (idf >= 0),
  PRIMARY KEY (stats_version, lang, term),
  FOREIGN KEY (stats_version, lang) REFERENCES lex_stats_languages(stats_version, lang));
-- Which version search ranks with: the last row; each came from an approved change.
CREATE TABLE lex_stats_used (
  used_no        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  stats_version  TEXT NOT NULL REFERENCES lex_stats_versions(stats_version),
  used_from      TIMESTAMPTZ NOT NULL DEFAULT now(),
  change_id      UUID NOT NULL REFERENCES admin_changes(change_id));
-- Model cards (Sprint 12, F-AI-04): one row per (model, version), never deleted. What a model is for and not for, its limits, its training
-- data, its risk tier, its owner, how it is monitored and who oversees it (SR 11-7, OSFI E-23, EU AI Act). lock_entry is the model's models.lock
-- v2 entry as it stood, and model_sha256 the hash a gate compares with what runs (the model file's SHA-256, a GGUF's, or for Tier 1 the rule
-- pack's; null for a hosted language model, which has no files; S15: for a hosted embedding model, models.lock v2 runtime{provider, model} with
-- no files, its identity's SHA-256, which is embed_models.sha256, so the one gate serves both kinds). card is the canonical JSON of the whole
-- card and card_sha256 its SHA-256: an approval names that hash. A card's content never changes; only its state moves, DRAFT -> PROPOSED ->
-- APPROVED -> RETIRED (a draft or proposed card may also be retired), each step once, with who and when. Approving and retiring are
-- maker-checker kinds (model.card.approve, model.card.retire) and need a passing exam run on the same card_sha256 (exam_runs).
CREATE TABLE model_cards (
  model_card_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  model             TEXT NOT NULL,                      -- the entry's name in models.lock
  version           INT NOT NULL CHECK (version > 0),
  kind              TEXT NOT NULL CHECK (kind IN ('EXTRACT_T1','EXTRACT_T2','EMBED','LLM')),
  lock_entry        JSONB NOT NULL,
  lock_entry_sha256 TEXT NOT NULL CHECK (lock_entry_sha256 ~ '^[0-9a-f]{64}$'),
  model_sha256      TEXT CHECK (model_sha256 ~ '^[0-9a-f]{64}$'),
  intended_use      TEXT NOT NULL,
  out_of_scope_use  TEXT NOT NULL,
  limits            TEXT NOT NULL,
  training_data     TEXT NOT NULL,
  risk_tier         TEXT NOT NULL CHECK (risk_tier IN ('LOW','MEDIUM','HIGH')),
  owner             TEXT NOT NULL,
  monitoring        TEXT NOT NULL,
  human_oversight   TEXT NOT NULL,
  -- (S13) the languages the model passed its exam in, lower-case two-letter codes; part of the hashed card. Null means not limited, which only
  -- a card of another kind than LLM may say: Tier 3 holds a passage in any language an LLM card does not list.
  languages         TEXT[] CONSTRAINT model_cards_languages CHECK (languages IS NULL OR (cardinality(languages) BETWEEN 1 AND 64
                      AND array_position(languages, NULL) IS NULL AND array_to_string(languages, ',') ~ '^[a-z]{2}(,[a-z]{2})*$')),
  -- (S14) what an LLM card's model may be used for: EXTRACT (Tier 3) and ANSWER (the Librarian), each once; part of the hashed card. Null
  -- means EXTRACT only, as every card before S14 says. Only an LLM card may list usages: the Librarian refuses to answer unless an APPROVED
  -- card listing ANSWER matches the running model's digest.
  usages            TEXT[] CONSTRAINT model_cards_usages CHECK (usages IS NULL OR (kind = 'LLM' AND array_ndims(usages) = 1
                      AND cardinality(usages) BETWEEN 1 AND 2 AND array_position(usages, NULL) IS NULL AND usages <@ ARRAY['EXTRACT','ANSWER']
                      AND (cardinality(usages) = 1 OR usages[array_lower(usages, 1)] <> usages[array_lower(usages, 1) + 1]))),
  card              JSONB NOT NULL,
  card_sha256       TEXT NOT NULL CHECK (card_sha256 ~ '^[0-9a-f]{64}$'),
  state             TEXT NOT NULL DEFAULT 'DRAFT' CHECK (state IN ('DRAFT','PROPOSED','APPROVED','RETIRED')),
  created_by        TEXT NOT NULL REFERENCES principals(principal_id),
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  proposed_by       TEXT REFERENCES principals(principal_id),
  proposed_at       TIMESTAMPTZ,
  approved_by       TEXT REFERENCES principals(principal_id),
  approved_at       TIMESTAMPTZ,
  approve_change_id UUID REFERENCES admin_changes(change_id),
  retired_by        TEXT REFERENCES principals(principal_id),
  retired_at        TIMESTAMPTZ,
  retire_change_id  UUID REFERENCES admin_changes(change_id),
  UNIQUE (model, version),
  CHECK ((state IN ('PROPOSED','APPROVED')) <= (proposed_at IS NOT NULL AND proposed_by IS NOT NULL)),
  CHECK ((state = 'APPROVED') <= (approved_at IS NOT NULL AND approved_by IS NOT NULL AND approve_change_id IS NOT NULL)),
  CHECK ((state = 'RETIRED') = (retired_at IS NOT NULL)),
  CHECK (approved_by IS NULL OR approved_by <> proposed_by),    -- four eyes (admin_changes also counts an agent and its sponsor as one)
  CONSTRAINT model_cards_llm_languages CHECK (kind <> 'LLM' OR languages IS NOT NULL));
-- the gate's question: is there an APPROVED card for this hash
CREATE INDEX model_cards_approved ON model_cards (model_sha256) WHERE state = 'APPROVED';
-- the Librarian's gate: an APPROVED card for ANSWER at this hash
CREATE INDEX model_cards_answer ON model_cards (model_sha256) WHERE state = 'APPROVED' AND 'ANSWER' = ANY (usages);
CREATE UNIQUE INDEX model_cards_sha ON model_cards (card_sha256);

-- What may change of a card: its state, forward once per step, and the who and when of that step; nothing else, and never a delete.
CREATE FUNCTION model_cards_only_move() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE o JSONB; n JSONB;
  steps CONSTANT JSONB := '{"DRAFT":["PROPOSED","RETIRED"],"PROPOSED":["APPROVED","RETIRED"],"APPROVED":["RETIRED"],"RETIRED":[]}';
  decided CONSTANT TEXT[] := ARRAY['state','proposed_by','proposed_at','approved_by','approved_at','approve_change_id','retired_by','retired_at',
                                   'retire_change_id'];
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: model cards are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  o := to_jsonb(OLD); n := to_jsonb(NEW);
  IF (n - decided) <> (o - decided) THEN
    RAISE EXCEPTION 'suci: a model card is never altered; write a new version' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.state <> OLD.state AND NOT (steps -> OLD.state) ? NEW.state THEN
    RAISE EXCEPTION 'suci: a model card that is % cannot become %', OLD.state, NEW.state USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (OLD.proposed_at IS NOT NULL AND (NEW.proposed_at, NEW.proposed_by) IS DISTINCT FROM (OLD.proposed_at, OLD.proposed_by))
     OR (OLD.approved_at IS NOT NULL AND (NEW.approved_at, NEW.approved_by, NEW.approve_change_id)
                                         IS DISTINCT FROM (OLD.approved_at, OLD.approved_by, OLD.approve_change_id))
     OR (OLD.retired_at IS NOT NULL AND (NEW.retired_at, NEW.retired_by, NEW.retire_change_id)
                                        IS DISTINCT FROM (OLD.retired_at, OLD.retired_by, OLD.retire_change_id)) THEN
    RAISE EXCEPTION 'suci: each step of a model card is recorded once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER model_cards_only_move BEFORE UPDATE OR DELETE ON model_cards FOR EACH ROW EXECUTE FUNCTION model_cards_only_move();

-- The embedding models (Sprint 11; S15: hosted too). kind file: a model file this server or the worker loads, pinned by the file's SHA-256.
-- kind hosted: a model reached at an HTTP endpoint (launch settings suci.search.embed.hosted.*), with no file: identity is its canonical
-- JSON (sorted keys, UTF-8: protocol, family, model, revision, dimensions, prefixes, normalising, rounding; never the endpoint, so moving a
-- gateway does not force a re-embed) and sha256 that document's SHA-256. canary holds the vectors of eight fixed public sentences, taken when
-- a hosted model is proposed and shown to the checker: a name can hide a changed model, so the embedder repeats them and stops when they
-- drift. A row is added by search.model.add (change_id), never changed in what it pins, and never deleted while a vector names it.
CREATE TABLE embed_models (
  model_id       TEXT PRIMARY KEY CHECK (model_id ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$'),   -- written into search statements as a literal
  kind           TEXT NOT NULL DEFAULT 'file' CHECK (kind IN ('file','hosted')),
  sha256         TEXT NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),   -- the file's hash (file) or the identity's (hosted)
  identity       JSONB,
  canary         JSONB,
  dimensions     INT NOT NULL CHECK (dimensions BETWEEN 128 AND 2000),
  licence        TEXT NOT NULL,
  added_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  added_by       TEXT NOT NULL,
  change_id      UUID REFERENCES admin_changes(change_id),         -- S15: the search.model.add that added it (none for the seeded model)
  model_card_id  UUID REFERENCES model_cards(model_card_id),       -- Sprint 12: the APPROVED card the model embeds under in production
  CONSTRAINT embed_models_hosted_identity CHECK ((kind = 'hosted') = (identity IS NOT NULL)),
  CONSTRAINT embed_models_identity_shape CHECK (identity IS NULL OR (jsonb_typeof(identity) = 'object' AND identity ->> 'kind' = 'hosted'
                                                AND identity -> 'dimensions' = to_jsonb(dimensions))),
  CONSTRAINT embed_models_hosted_canary CHECK (kind = 'file' OR canary IS NOT NULL),
  CONSTRAINT embed_models_canary_shape CHECK (canary IS NULL OR CASE WHEN jsonb_typeof(canary) = 'array' THEN jsonb_array_length(canary) = 8
                                              ELSE FALSE END));
-- one row for one model: the same file or identity under two names would make two sets of vectors that mean the same
CREATE UNIQUE INDEX embed_models_sha ON embed_models (sha256);
-- what a row pins never changes (its index, the vectors' size check and every vector stored under it depend on it); its card, licence and
-- change may (CardApproveChange sets model_card_id)
CREATE FUNCTION embed_models_pinned() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (NEW.model_id, NEW.kind, NEW.sha256, NEW.identity, NEW.canary, NEW.dimensions)
     IS DISTINCT FROM (OLD.model_id, OLD.kind, OLD.sha256, OLD.identity, OLD.canary, OLD.dimensions) THEN
    RAISE EXCEPTION 'suci: an embedding model is never changed in what it pins; add a new one' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER embed_models_pinned BEFORE UPDATE ON embed_models FOR EACH ROW EXECUTE FUNCTION embed_models_pinned();
-- The model the owner approved for Release 1 (2026-12-21; its card and hashes are in suci-ml). The worker is asked for exactly this file.
INSERT INTO embed_models (model_id, sha256, dimensions, licence, added_by)
  VALUES ('multilingual-e5-small', 'ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665', 384, 'MIT', 'owner');

-- The model passages are embedded and searched with, for the whole installation (one model in use, never two: distances from two models
-- cannot be compared). S15: a row, changed only by search.model.set (change_id); the seeded model until then.
CREATE TABLE embed_model_in_use (
  singleton      BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
  model_id       TEXT NOT NULL REFERENCES embed_models(model_id),
  since          TIMESTAMPTZ NOT NULL DEFAULT now(),
  change_id      UUID REFERENCES admin_changes(change_id));
INSERT INTO embed_model_in_use (model_id) VALUES ('multilingual-e5-small');
-- the row is changed, never removed: without it no model is in use, every Edition looks due and the embedder cannot start
CREATE FUNCTION embed_model_in_use_stays() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'suci: the embedding model in use is switched, never removed' USING ERRCODE = 'insufficient_privilege';
END $$;
CREATE TRIGGER embed_model_in_use_no_delete BEFORE DELETE ON embed_model_in_use FOR EACH ROW EXECUTE FUNCTION embed_model_in_use_stays();
CREATE TRIGGER embed_model_in_use_no_truncate BEFORE TRUNCATE ON embed_model_in_use FOR EACH STATEMENT EXECUTE FUNCTION embed_model_in_use_stays();

-- The one place that says which model is in use. Qualified rather than SET search_path, so a call stays cheap; a statement that compares it
-- row by row writes (SELECT embed_model_used()), which PostgreSQL then evaluates once.
CREATE FUNCTION embed_model_used() RETURNS TEXT LANGUAGE sql STABLE AS $$ SELECT model_id FROM suci.embed_model_in_use $$;

-- Passages' vectors (Sprint 11), of every Edition whatever its state, so hiding an Edition and showing it again computes nothing. Written by
-- the embed job, once, after publication. A vector is a summary of the text in the clear: it goes with its passage when the Edition is shredded
-- or search is turned off. Readers' queries use the copy in chunk_index, never this table. S15: halfvec with no size, so a re-embed with the
-- next model writes its rows beside the old ones (the key is the passage and the model); a trigger refuses a vector whose size is not its model's.
CREATE TABLE chunk_vectors (
  chunk_id   BIGINT NOT NULL REFERENCES catalog_chunks(chunk_id) ON DELETE CASCADE,
  model_id   TEXT NOT NULL REFERENCES embed_models(model_id),
  embedding  halfvec NOT NULL,
  PRIMARY KEY (chunk_id, model_id));
CREATE FUNCTION chunk_vectors_size() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n INT;
BEGIN
  SELECT dimensions INTO n FROM embed_models WHERE model_id = NEW.model_id;
  -- no such model: the foreign key refuses the row, in its own words
  IF n IS NOT NULL AND vector_dims(NEW.embedding) <> n THEN
    RAISE EXCEPTION 'suci: a vector of % dimensions is not one of the model %, which has %', vector_dims(NEW.embedding), NEW.model_id, n
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER chunk_vectors_size BEFORE INSERT OR UPDATE OF model_id, embedding ON chunk_vectors FOR EACH ROW EXECUTE FUNCTION chunk_vectors_size();

-- Passages' vectors in one bit a dimension (Sprint 11, S11 search speed §3), for an exact search by Hamming distance over a scope's documents;
-- the halfvec in chunk_index then re-ranks the nearest. Like chunk_index, only the passages readers see now: kept by chunk_index_vectors, and
-- gone with their passage (a shred). The key puts a document's rows together, so a scope reads its documents' rows and no others. S15: varbit,
-- as many bits as the model has dimensions; varbit <~> bit needs no cast (the two are binary-coercible).
CREATE TABLE chunk_bits (
  volume_node_id UUID NOT NULL,
  chunk_id       BIGINT NOT NULL REFERENCES catalog_chunks(chunk_id) ON DELETE CASCADE,
  model_id       TEXT NOT NULL REFERENCES embed_models(model_id),
  bits           varbit NOT NULL,
  PRIMARY KEY (volume_node_id, chunk_id));
CREATE INDEX chunk_bits_chunk ON chunk_bits (chunk_id);   -- for the cascade of a shred

-- Gives the passages of one document that readers search their vectors, and their bits; takes away the bits of passages no longer there. Only
-- chunk_index_refresh calls it, holding the document's lock. After a model switch the refresh sweeper calls it for every document: a passage
-- whose vector in the model now in use exists takes it, and its bits follow.
CREATE FUNCTION chunk_index_vectors(volume UUID) RETURNS VOID LANGUAGE sql SET search_path = suci AS $$
  UPDATE chunk_index i SET model_id = v.model_id, embedding = v.embedding FROM chunk_vectors v
   WHERE i.volume_node_id = volume AND v.chunk_id = i.chunk_id AND v.model_id = (SELECT embed_model_used()) AND i.model_id IS DISTINCT FROM v.model_id;
  DELETE FROM chunk_bits b WHERE b.volume_node_id = volume
     AND NOT EXISTS (SELECT 1 FROM chunk_index i WHERE i.volume_node_id = volume AND i.chunk_id = b.chunk_id AND i.model_id = b.model_id);
  INSERT INTO chunk_bits (volume_node_id, chunk_id, model_id, bits)
    SELECT volume, i.chunk_id, i.model_id, binary_quantize(i.embedding) FROM chunk_index i
     WHERE i.volume_node_id = volume AND i.model_id IS NOT NULL
       AND NOT EXISTS (SELECT 1 FROM chunk_bits b WHERE b.volume_node_id = volume AND b.chunk_id = i.chunk_id);
$$;

-- One HNSW index for each model, because distances between two models' vectors mean nothing: partial, on the model's rows, over the vector cast
-- to the model's size (pgvector indexes a sized type; a search writes the same cast on both sides so the planner matches it). Vectors have unit
-- length, so the inner product ranks as the cosine does. ef_construction 128 (S11 search speed §3): better recall for scopes searched through the
-- index, for a build about twice as long. embed_model_index makes it when a model is approved (search.model.add): the model has no rows yet, so
-- the index is empty, but the build still reads chunk_index once and holds off writes meanwhile. Its name is the model's, made safe and unique.
CREATE FUNCTION embed_model_index_name(model TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE AS $$
  SELECT 'chunk_index_' || left(regexp_replace(lower(model), '[^a-z0-9]+', '_', 'g'), 34) || '_' || left(md5(model), 8) $$;
CREATE FUNCTION embed_model_index(model TEXT) RETURNS TEXT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n INT; name TEXT := embed_model_index_name(model);
BEGIN
  SELECT dimensions INTO n FROM embed_models WHERE model_id = model;
  IF n IS NULL THEN
    RAISE EXCEPTION 'suci: there is no embedding model %', model USING ERRCODE = 'no_data_found';
  END IF;
  EXECUTE format('CREATE INDEX IF NOT EXISTS %I ON chunk_index USING hnsw ((embedding::halfvec(%s)) halfvec_ip_ops) WITH (m = 16, ef_construction = 128) '
                 'WHERE model_id = %L', name, n, model);
  RETURN name;
END $$;
DO $$ BEGIN PERFORM embed_model_index('multilingual-e5-small'); END $$;

-- Embedding policies (S15): per subtree, how far its passages may travel to be embedded; the shape of llm_policies. The nearest policy wins; a
-- locked one stops a wider one below it; no policy means local, so approving a hosted model sends nothing until a policy is widened. Widening
-- is proposed and approved (embed.policy.set); narrowing applies at once and stops new sends, but keeps the vectors already made (the text has
-- left). Whatever a policy says, a passage of an ENVELOPE or personal-data Edition goes to a local embedder only (EmbedPolicy.allows, in code).
CREATE TABLE embed_policies (
  policy_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  scope_path    ltree NOT NULL,
  max_residency TEXT NOT NULL DEFAULT 'local' CHECK (max_residency IN ('local','bank-cloud','external')),
  locked        BOOLEAN NOT NULL DEFAULT FALSE,
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL,
  change_id     UUID REFERENCES admin_changes(change_id),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX embed_policies_scope ON embed_policies USING GIST (scope_path);
CREATE UNIQUE INDEX embed_policies_current ON embed_policies (scope_path) WHERE tx_to IS NULL AND valid_to IS NULL;

-- What embedding costs (S15): one row per day, model and kind, added to by each node (requests, texts, the provider's tokens, failures).
-- Counts only, never text; installation-wide, so it says nothing about any one node of the Library.
CREATE TABLE embed_usage (
  day       DATE NOT NULL,
  model_id  TEXT NOT NULL REFERENCES embed_models(model_id),
  kind      TEXT NOT NULL CHECK (kind IN ('QUERY','PASSAGE')),
  requests  BIGINT NOT NULL DEFAULT 0 CHECK (requests >= 0),
  texts     BIGINT NOT NULL DEFAULT 0 CHECK (texts >= 0),
  tokens    BIGINT NOT NULL DEFAULT 0 CHECK (tokens >= 0),
  failures  BIGINT NOT NULL DEFAULT 0 CHECK (failures >= 0),
  PRIMARY KEY (day, model_id, kind));

-- Facts as data (Sprint 10): the serving copy of the quantities Tiers 1 to 3 found, a projection (running a tier again rebuilds its rows; Tier 3
-- appends a new generation instead). value_text is the quantity exactly as written; value and value_hi (op between) are its number, never
-- converted: normalising within one dimension happens at read time, from a versioned table. A quantity has a UCUM unit or a currency, never
-- both. Readers reach a row only through its Edition (ReaderSql.published); recorded_at keeps later Tier 3 rows out of earlier as-of reads.
CREATE TABLE facts (
  card_id      UUID NOT NULL REFERENCES catalog_cards(card_id),
  tier         SMALLINT NOT NULL CHECK (tier IN (1, 2, 3)),
  ordinal      INT NOT NULL,
  kind         TEXT NOT NULL CHECK (kind IN ('AMOUNT','RATIO','PERCENT','THRESHOLD','LIMIT','DATE','DURATION','COUNT','QUANTITY')),
  subject_iri  TEXT,
  concept_iri  TEXT,
  op           TEXT NOT NULL DEFAULT '=' CHECK (op IN ('=','<','<=','>','>=','between','approx')),
  value        NUMERIC,
  value_hi     NUMERIC,
  value_text   TEXT NOT NULL,
  value_date   DATE,
  unit_ucum    TEXT,
  currency     TEXT CHECK (currency ~ '^[A-Z]{3}$'),
  as_of        DATE,
  as_of_basis  TEXT CHECK (as_of_basis IN ('DOCUMENT','EDITION_EFFECTIVE')),
  span_ref     TEXT NOT NULL,                          -- char=start,end into the Edition's text (RFC 5147)
  table_ref    TEXT CHECK (table_ref ~ '^t=[0-9]+,r=[0-9]+,c=[0-9]+$'),
  extractor    TEXT NOT NULL,                          -- Tier 1 version, Tier 2 fingerprint or the llm_calls call_id
  confidence   REAL CHECK (confidence BETWEEN 0 AND 1),
  recorded_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (card_id, tier, ordinal),
  CHECK (unit_ucum IS NULL OR currency IS NULL),
  CHECK ((op = 'between') = (value_hi IS NOT NULL)),
  CHECK ((as_of IS NULL) = (as_of_basis IS NULL)));
CREATE INDEX facts_concept ON facts (concept_iri, currency);
CREATE INDEX facts_value ON facts (kind, currency, value);

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Tier 3: the language-model gateway (Sprint 10, suci-llm). Off by default everywhere; a policy turns it on for a subtree.
--
-- Policies: bitemporal per subtree, the nearest one wins. max_residency is the furthest a passage may travel: local (this installation's own
-- model server), bank-cloud (the bank's tenancy) or external. locked: an off policy here cannot be turned on lower down (an MNPI Wing).
-- Widening (on, or a further residency) is proposed and approved (llm.policy.set); narrowing applies at once.
-- purpose (S14): EXTRACT is Tier 3 over one Edition's passage; ANSWER is the Librarian over a reader's passages. Each purpose has its own
-- policies, off where none is set, so ANSWER is off everywhere until someone turns it on (llm.policy.set, four eyes) and an EXTRACT policy
-- never turns the Librarian on. A lock of either purpose turns ANSWER off below it (an MNPI Wing is closed to every model); EXTRACT reads
-- EXTRACT rows only, as before S14. ANSWER goes to a local model only (owner decision 2) and has no after-publish queue.
CREATE TABLE llm_policies (
  policy_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  scope_path    ltree NOT NULL,
  purpose       TEXT NOT NULL DEFAULT 'EXTRACT' CHECK (purpose IN ('EXTRACT','ANSWER')),
  enabled       BOOLEAN NOT NULL DEFAULT FALSE,
  max_residency TEXT NOT NULL DEFAULT 'local' CHECK (max_residency IN ('local','bank-cloud','external')),
  locked        BOOLEAN NOT NULL DEFAULT FALSE,
  queue_after_publish BOOLEAN NOT NULL DEFAULT FALSE,  -- the extract3 work_queue kind runs for new Editions here
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL,
  change_id     UUID REFERENCES admin_changes(change_id),
  CHECK (NOT locked OR NOT enabled),
  CONSTRAINT llm_policies_answer_local CHECK (purpose = 'EXTRACT' OR (max_residency = 'local' AND NOT queue_after_publish)),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX llm_policies_scope ON llm_policies USING GIST (scope_path);
CREATE UNIQUE INDEX llm_policies_current ON llm_policies (scope_path, purpose) WHERE tx_to IS NULL AND valid_to IS NULL;

-- Prompt templates, versioned; never changed (a change is a new version).
CREATE TABLE llm_prompts (
  prompt_id     TEXT NOT NULL CHECK (prompt_id ~ '^[a-z0-9][a-z0-9.-]{0,62}$'),
  version       INT NOT NULL CHECK (version > 0),
  template      TEXT NOT NULL,
  template_sha256 TEXT NOT NULL CHECK (template_sha256 ~ '^[0-9a-f]{64}$'),
  output_schema JSONB NOT NULL,                          -- the JSON Schema the answer must meet, derived from the bound shapes
  created_by    TEXT NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (prompt_id, version));

-- Budgets per subtree and period; the tightest budget covering a request wins. Proposed and approved (llm.budget.set). A budget is for one
-- purpose (S14): EXTRACT budgets charge Tier 3 by the Edition's Volume; the Librarian's installation budget is one ANSWER row at the root
-- (scope_path ''), and its per-reader daily tokens are a setting (librarian.reader.daily-tokens), not a row.
CREATE TABLE llm_budgets (
  budget_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  scope_path    ltree NOT NULL,
  purpose       TEXT NOT NULL DEFAULT 'EXTRACT' CHECK (purpose IN ('EXTRACT','ANSWER')),
  period        TEXT NOT NULL CHECK (period IN ('DAY','MONTH')),
  max_tokens    BIGINT CHECK (max_tokens > 0),
  max_cost      NUMERIC CHECK (max_cost > 0),
  currency      TEXT CHECK (currency ~ '^[A-Z]{3}$'),
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL,
  change_id     UUID REFERENCES admin_changes(change_id),
  CHECK (max_tokens IS NOT NULL OR max_cost IS NOT NULL),
  CHECK ((max_cost IS NULL) = (currency IS NULL)),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX llm_budgets_scope ON llm_budgets USING GIST (scope_path) WHERE tx_to IS NULL;
CREATE UNIQUE INDEX llm_budgets_current ON llm_budgets (scope_path, purpose, period) WHERE tx_to IS NULL;

-- What each budget has spent and holds reserved in a period. Reserved before any network call, by one conditional UPDATE per covering budget
-- (in budget_id order, so two requests never deadlock), then settled with the actual usage or released; a sweeper releases what expired.
CREATE TABLE llm_budget_usage (
  budget_id       UUID NOT NULL REFERENCES llm_budgets(budget_id),
  period_start    TIMESTAMPTZ NOT NULL,
  used_tokens     BIGINT NOT NULL DEFAULT 0 CHECK (used_tokens >= 0),
  used_cost       NUMERIC NOT NULL DEFAULT 0 CHECK (used_cost >= 0),
  reserved_tokens BIGINT NOT NULL DEFAULT 0 CHECK (reserved_tokens >= 0),
  reserved_cost   NUMERIC NOT NULL DEFAULT 0 CHECK (reserved_cost >= 0),
  PRIMARY KEY (budget_id, period_start));

-- Every reservation, settlement and release, append-only: the usage rows above are its running totals.
CREATE TABLE llm_ledger (
  entry_id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  reservation_id  UUID NOT NULL,
  budget_id       UUID NOT NULL REFERENCES llm_budgets(budget_id),
  period_start    TIMESTAMPTZ NOT NULL,
  kind            TEXT NOT NULL CHECK (kind IN ('RESERVE','SETTLE','RELEASE')),
  tokens          BIGINT NOT NULL DEFAULT 0,
  cost            NUMERIC NOT NULL DEFAULT 0,
  call_id         UUID,
  expires_at      TIMESTAMPTZ,                           -- RESERVE: when the sweeper may release it
  at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK ((kind = 'RESERVE') = (expires_at IS NOT NULL)));
CREATE INDEX llm_ledger_reservation ON llm_ledger (reservation_id);
CREATE INDEX llm_ledger_open ON llm_ledger (expires_at) WHERE kind = 'RESERVE';

-- The evidence of every call, and the replay cache: a re-run with the same (card, model digest, template, parameters, input) replays the
-- recorded answer. cache_key never crosses Editions (a hit from another Edition would tell that the passage is there); for ENVELOPE Editions
-- request_sha256 is an HMAC under the Edition key, and the prompt and response are stored only encrypted under it (prompt_enc, response_enc).
-- For protection NONE they are stored as the Edition itself is, in plaintext. Shredding deletes the rows of the Edition's calls.
-- A Librarian call (S14) has answer_id and no card_id: it is never in the replay cache (which is per Edition), and it keeps hashes only, no
-- text in either form; the question and the answer are sealed in librarian_answers, and the prompt is rebuilt from the recorded passages.
-- answer_id has no foreign key: the call is recorded before its answer, which is written once the quotes are checked.
CREATE TABLE llm_calls (
  call_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id         UUID REFERENCES catalog_cards(card_id),
  principal       TEXT NOT NULL,                         -- who asked (or the Dock, for the after-publish queue)
  provider        TEXT NOT NULL,
  model           TEXT NOT NULL,
  model_digest    TEXT,                                  -- the model's digest, or its version where the provider gives no digest
  prompt_id       TEXT NOT NULL,
  prompt_version  INT NOT NULL,
  prompt_sha256   TEXT NOT NULL CHECK (prompt_sha256 ~ '^[0-9a-f]{64}$'),
  schema_sha256   TEXT NOT NULL CHECK (schema_sha256 ~ '^[0-9a-f]{64}$'),
  request_sha256  TEXT NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
  response_sha256 TEXT CHECK (response_sha256 ~ '^[0-9a-f]{64}$'),
  params          JSONB NOT NULL DEFAULT '{}',           -- temperature 0, seed where supported, max tokens
  tokens_in       INT CHECK (tokens_in >= 0),
  tokens_out      INT CHECK (tokens_out >= 0),
  cost            NUMERIC CHECK (cost >= 0),
  currency        TEXT CHECK (currency ~ '^[A-Z]{3}$'),
  residency       TEXT NOT NULL CHECK (residency IN ('local','bank-cloud','external')),
  attempt         INT NOT NULL DEFAULT 1 CHECK (attempt > 0),
  status          TEXT NOT NULL CHECK (status IN ('OK','POLICY','OVER_BUDGET','INVALID_OUTPUT','TIMEOUT','PROVIDER_ERROR')),
  cache_key       TEXT CHECK (cache_key ~ '^[0-9a-f]{64}$'),
  replayed_from   UUID REFERENCES llm_calls(call_id),
  generation      INT NOT NULL DEFAULT 1 CHECK (generation > 0),
  prompt_text     TEXT,
  response_text   TEXT,
  prompt_enc      BYTEA,
  response_enc    BYTEA,
  at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  model_card_id   UUID REFERENCES model_cards(model_card_id),   -- Sprint 12: the card the model ran under
  answer_id       UUID,                                          -- Sprint 14: the Librarian's answer this call was made for
  FOREIGN KEY (prompt_id, prompt_version) REFERENCES llm_prompts(prompt_id, version),
  CHECK (prompt_text IS NULL OR prompt_enc IS NULL),
  CHECK (response_text IS NULL OR response_enc IS NULL),
  CONSTRAINT llm_calls_answer CHECK (answer_id IS NULL OR (card_id IS NULL AND cache_key IS NULL AND prompt_text IS NULL AND response_text IS NULL
                                     AND prompt_enc IS NULL AND response_enc IS NULL)));
CREATE INDEX llm_calls_replay ON llm_calls (card_id, cache_key) WHERE status = 'OK';
CREATE INDEX llm_calls_card ON llm_calls (card_id, at);
CREATE INDEX llm_calls_answer ON llm_calls (answer_id) WHERE answer_id IS NOT NULL;
-- the Librarian's per-reader daily tokens are counted from the reader's own answer calls
CREATE INDEX llm_calls_answer_principal ON llm_calls (principal, at) WHERE answer_id IS NOT NULL;

-- Which model produced an Edition's extraction (Sprint 12): one row per Edition and tier each time the tier runs on it, never per mention. A
-- re-extraction adds a row; the newest says which card the Edition's current output came from, and older output keeps its older card.
-- models_lock_sha256 is the lock the worker reported (Tier 2), or the server's own (Tier 1's rule pack, in-server embedding).
CREATE TABLE extraction_runs (
  run_no             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  card_id            UUID NOT NULL REFERENCES catalog_cards(card_id),
  tier               TEXT NOT NULL CHECK (tier IN ('T1','T2','T3','EMBED')),
  model_card_id      UUID REFERENCES model_cards(model_card_id),
  models_lock_sha256 TEXT CHECK (models_lock_sha256 ~ '^[0-9a-f]{64}$'),
  at                 TIMESTAMPTZ NOT NULL DEFAULT now());
CREATE INDEX extraction_runs_card ON extraction_runs (card_id, tier, at DESC);
CREATE INDEX extraction_runs_model ON extraction_runs (model_card_id);

-- Library Exam runs (Sprint 12, suci-eval): one row per run of one exam version over one corpus. The report is canonical JSON (and its
-- markdown), signed with the Edition signer (ML-DSA-65 + Ed25519); report_sha256 is over the canonical JSON. model_card_id and
-- model_card_sha256 name the card under test (none for a leakage exam); an approval needs a passing run on that exact card_sha256. A run is
-- QUEUED (work kind exam.run), then RUNNING, then PASSED, FAILED (a threshold or leakage miss) or ERROR (it could not finish); a finished run
-- never changes again. A report is all-or-nothing: a caller without READ on the whole exam Library sees no report. T3_EXTRACT (the exam
-- lane): Tier 3 scored per language, the run an LLM card needs. ANSWER (S14): the Librarian's exam, the run a card listing ANSWER needs.
CREATE TABLE exam_runs (
  run_id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  exam_id            TEXT NOT NULL,
  exam_version       TEXT NOT NULL,
  exam_kind          TEXT NOT NULL CHECK (exam_kind IN ('T1_EXTRACT','T2_EXTRACT','T3_EXTRACT','SEARCH','LEAKAGE','ANSWER')),
  exam_sha256        TEXT NOT NULL CHECK (exam_sha256 ~ '^[0-9a-f]{64}$'),
  corpus_sha256      TEXT NOT NULL CHECK (corpus_sha256 ~ '^[0-9a-f]{64}$'),
  exam_library_id    UUID REFERENCES library_nodes(node_id),
  model_card_id      UUID REFERENCES model_cards(model_card_id),
  model_card_sha256  TEXT CHECK (model_card_sha256 ~ '^[0-9a-f]{64}$'),
  state              TEXT NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED','RUNNING','PASSED','FAILED','ERROR')),
  started_by         TEXT NOT NULL REFERENCES principals(principal_id),
  queued_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  started_at         TIMESTAMPTZ,
  finished_at        TIMESTAMPTZ,
  work_id            BIGINT,
  report             JSONB,
  report_markdown    TEXT,
  report_sha256      TEXT CHECK (report_sha256 ~ '^[0-9a-f]{64}$'),
  signature          BYTEA,
  signing_key_id     TEXT REFERENCES signing_keys(key_id),
  error              TEXT,
  CHECK ((model_card_id IS NULL) = (model_card_sha256 IS NULL)),
  CHECK ((state IN ('PASSED','FAILED','ERROR')) = (finished_at IS NOT NULL)),
  CHECK ((state IN ('PASSED','FAILED')) <= (report IS NOT NULL AND report_sha256 IS NOT NULL AND signature IS NOT NULL AND signing_key_id IS NOT NULL)),
  CHECK (error IS NULL OR state = 'ERROR'));
CREATE INDEX exam_runs_card ON exam_runs (model_card_sha256, state);
CREATE INDEX exam_runs_exam ON exam_runs (exam_id, queued_at DESC);

CREATE FUNCTION exam_runs_finish_once() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: exam runs are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF OLD.finished_at IS NOT NULL THEN
    RAISE EXCEPTION 'suci: a finished exam run never changes' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (to_jsonb(NEW) - ARRAY['state','started_at','finished_at','work_id','report','report_markdown','report_sha256','signature','signing_key_id','error'])
     <> (to_jsonb(OLD) - ARRAY['state','started_at','finished_at','work_id','report','report_markdown','report_sha256','signature','signing_key_id','error']) THEN
    RAISE EXCEPTION 'suci: what an exam run tests never changes' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER exam_runs_finish_once BEFORE UPDATE OR DELETE ON exam_runs FOR EACH ROW EXECUTE FUNCTION exam_runs_finish_once();

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Ontologies and their bindings: bitemporal, for the Time Machine. (Shelves, Sprint 13, come after the graph tables.)

-- Ontology Editions (F-ONT, Sprint 7): one published version of an ontology, as the compiler bundled it (suci-ontology-bundle/1): the
-- LinkML source and the OWL and SHACL compiled from it (Turtle), each with its SHA-256, and a manifest signed with the node's Edition key
-- (ML-DSA-65 + Ed25519), as content Editions are. Never changed or deleted (refuse_change below); a new version is a new Edition.
CREATE TABLE ontology_editions (
  version_iri     TEXT PRIMARY KEY,                     -- owl:versionIRI
  ontology_iri    TEXT NOT NULL,                        -- the owl:Ontology it is a version of
  version         TEXT NOT NULL,
  title           TEXT NOT NULL,
  linkml          TEXT NOT NULL,
  owl             TEXT NOT NULL,                        -- Turtle
  shacl           TEXT NOT NULL,                        -- Turtle
  linkml_sha256   TEXT NOT NULL CHECK (linkml_sha256 ~ '^[0-9a-f]{64}$'),
  owl_sha256      TEXT NOT NULL CHECK (owl_sha256 ~ '^[0-9a-f]{64}$'),
  shacl_sha256    TEXT NOT NULL CHECK (shacl_sha256 ~ '^[0-9a-f]{64}$'),
  bundle_sha256   TEXT NOT NULL CHECK (bundle_sha256 ~ '^[0-9a-f]{64}$'),   -- of the bundle's bytes as first published
  compiler        JSONB NOT NULL DEFAULT '{}',          -- {tool, linkml}, as the bundle says
  signature       BYTEA NOT NULL,                       -- ML-DSA-65 + Ed25519 over signed_manifest
  signing_key_id  TEXT NOT NULL REFERENCES signing_keys(key_id),
  signed_manifest TEXT NOT NULL,                        -- canonical JSON: IRIs, version, title, the four SHA-256, who, when, key
  published_by    TEXT NOT NULL,
  published_at    TIMESTAMPTZ NOT NULL DEFAULT now());
CREATE INDEX ontology_editions_ontology ON ontology_editions (ontology_iri, published_at DESC);

CREATE TABLE ontology_bindings (
  binding_id    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  ontology_iri  TEXT NOT NULL,
  version_iri   TEXT NOT NULL REFERENCES ontology_editions(version_iri),   -- the ontology Edition (owl:versionIRI)
  bound_by      TEXT NOT NULL,
  bound_at      TIMESTAMPTZ NOT NULL DEFAULT now(),   -- when it was bound (kept when a later change closes the row)
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to >= tx_from));
CREATE INDEX ontology_bindings_node ON ontology_bindings (node_id, ontology_iri);
-- Several ontologies may apply to one node at once (F-ONT-04), each bound once at a time; bindings add up down the tree
CREATE UNIQUE INDEX ontology_bindings_current ON ontology_bindings (node_id, ontology_iri) WHERE tx_to IS NULL AND valid_to IS NULL;

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Knowledge graphs (ADR-020): RDF quads in PostgreSQL, the default graph provider. Built for billions of statements: every term is
-- stored once in a dictionary and a statement is four 64-bit ids (about 70 bytes a row with PostgreSQL's overhead); three covering
-- index orders answer any bound position with one index range; the quads are hash-partitioned by graph, so vacuum, index builds and
-- bulk loads run per partition. ltree is NOT used for edges: it holds the Directory (Call Numbers), which is millions of rows, not billions.
-- Another provider (Neptune, a SPARQL store) is chosen in suci.yaml; these tables then stay empty and graph_outbox feeds that store.

-- The term dictionary: IRIs, blank nodes, literals, quoted triples. Looked up by hash (fixed size, whatever the literal's length).
-- A term's id is computed, not handed out (Sprint 8, TermIds in suci-graph-spi): the first 63 bits of SHA-256 over the canonical term (kind
-- byte, then lexical form, datatype IRI and language tag, each length-prefixed UTF-8; no Unicode normalisation), so every writer and the bulk
-- loader agree on ids without a round trip and terms can be inserted in id order with ON CONFLICT DO NOTHING. term_hash (the first 128 bits
-- of the same digest) stays the authority: if another term already holds the computed id, the newcomer takes its id from
-- rdf_term_collision_seq instead, a negative range that computed ids never reach.
CREATE SEQUENCE rdf_term_collision_seq AS BIGINT INCREMENT BY -1 MINVALUE -9223372036854775808 MAXVALUE -1 START WITH -1;
CREATE TABLE rdf_terms (
  term_id      BIGINT PRIMARY KEY,                  -- >= 0: computed; < 0: a collision, from rdf_term_collision_seq
  kind         SMALLINT NOT NULL CHECK (kind IN (1, 2, 3, 4)),     -- 1 IRI, 2 blank node, 3 literal, 4 quoted triple (RDF-star)
  lexical      TEXT NOT NULL,                       -- the IRI, the blank label, the literal's lexical form, or the triple's ids "s p o"
  datatype_id  BIGINT REFERENCES rdf_terms(term_id),-- literals only
  lang         TEXT,                                -- rdf:langString only, lower case
  term_hash    BYTEA NOT NULL UNIQUE CHECK (octet_length(term_hash) = 16),  -- first 128 bits of SHA-256 of the canonical form
  CHECK ((kind = 3) = (datatype_id IS NOT NULL)));
CREATE INDEX rdf_terms_datatype ON rdf_terms (datatype_id) WHERE datatype_id IS NOT NULL;

-- Domain KGs (Sprint 9, Tier B): a KG is defined at a Directory node, and its routes name the ontologies whose statements it takes. It is
-- logical: its statements are slices, one DOMAIN graph per source Edition (urn:kg:<slug>/<cardId>), admitted to a reader exactly as that
-- Edition's own graph is, so supersession, holds, windows and shredding need no retraction step. Reference data loaded into the KG itself
-- (e.g. FIBO) is a slice with no card, governed by the KG's node. A slug is never given again (slices carry it in their IRIs); a KG and a
-- route are retired by closing them in transaction time, never changed or deleted. Both are proposed and approved (admin_changes kinds
-- graph.domain.create and graph.domain.route, graph.manage at the node).
CREATE TABLE domain_kgs (
  kg_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  slug          TEXT UNIQUE NOT NULL CHECK (slug ~ '^[a-z0-9][a-z0-9-]{0,62}$' AND slug NOT IN ('mentions', 'facts', 'tier3')),   -- built-in slices (Tiers 1 to 3)
  iri           TEXT UNIQUE NOT NULL,
  display_name  TEXT NOT NULL,
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  created_by    TEXT NOT NULL,                        -- who proposed it (its change holds the approver)
  change_id     UUID REFERENCES admin_changes(change_id),
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  CHECK (iri = 'urn:kg:' || slug),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX domain_kgs_node ON domain_kgs (node_id) WHERE tx_to IS NULL;

CREATE TABLE domain_routes (
  kg_id         UUID NOT NULL REFERENCES domain_kgs(kg_id),
  ontology_iri  TEXT NOT NULL,                        -- the owl:Ontology whose namespace triples (plus rdf:type) the route step slices
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  change_id     UUID REFERENCES admin_changes(change_id),
  PRIMARY KEY (kg_id, ontology_iri, tx_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX domain_routes_current ON domain_routes (kg_id, ontology_iri) WHERE tx_to IS NULL;

CREATE FUNCTION only_close_in_tx_time() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' OR OLD.tx_to IS NOT NULL OR NEW.tx_to IS NULL OR (to_jsonb(NEW) - 'tx_to') <> (to_jsonb(OLD) - 'tx_to') THEN
    RAISE EXCEPTION 'suci: % rows are only ever closed', TG_TABLE_NAME USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER domain_kgs_close_only BEFORE UPDATE OR DELETE ON domain_kgs FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER domain_routes_close_only BEFORE UPDATE OR DELETE ON domain_routes FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();

-- Named graphs: every quad is in one; access (Library Card) and the Time Machine are decided per graph, in the catalog
CREATE TABLE rdf_graphs (
  graph_id     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  iri          TEXT UNIQUE NOT NULL,                -- urn:dn:... (Edition), urn:kg:... (domain), urn:focus:... (Shelf)
  tier         TEXT NOT NULL CHECK (tier IN ('EDITION','DOMAIN','SHELF')),
  card_id      UUID REFERENCES catalog_cards(card_id),            -- the Edition an EDITION graph belongs to
  ltree_path   ltree,                               -- the Directory node whose ACLs govern the graph
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  dropped_at   TIMESTAMPTZ,                         -- shredded or rebuilt; its quads are deleted
  CHECK ((tier = 'EDITION') = (card_id IS NOT NULL)));
CREATE INDEX rdf_graphs_path_gist ON rdf_graphs USING GIST (ltree_path);
CREATE INDEX rdf_graphs_card ON rdf_graphs (card_id) WHERE card_id IS NOT NULL;   -- an Edition's graph, when it is shredded or rebuilt
-- Sprint 9: a DOMAIN graph belongs to a Domain KG (kg_id). Each tier's shape:
--   EDITION: a card, no KG.  SHELF: no card, no KG (until Sprint 13: see rdf_graphs_shelf_place).
--   DOMAIN:  a KG, and either a card (a slice of that Edition) or none (reference data, governed by the KG's node). Tier 2's mention
--            slices (urn:kg:mentions/<cardId>) are DOMAIN graphs of no KG, always with their card.
ALTER TABLE rdf_graphs
  ADD COLUMN kg_id UUID REFERENCES domain_kgs(kg_id),
  DROP CONSTRAINT rdf_graphs_check,
  ADD CONSTRAINT rdf_graphs_edition CHECK (tier <> 'EDITION' OR (card_id IS NOT NULL AND kg_id IS NULL)),
  ADD CONSTRAINT rdf_graphs_domain CHECK (tier <> 'DOMAIN' OR kg_id IS NOT NULL OR (card_id IS NOT NULL AND iri LIKE 'urn:kg:mentions/%')),
  ADD CONSTRAINT rdf_graphs_shelf CHECK (tier <> 'SHELF' OR (card_id IS NULL AND kg_id IS NULL)),
  -- urn:suci:graph: names Sūci's own markers (the default graph, the empty scope), never a stored graph
  ADD CONSTRAINT rdf_graphs_reserved CHECK (iri NOT LIKE 'urn:suci:graph:%');
CREATE INDEX rdf_graphs_kg ON rdf_graphs (kg_id) WHERE kg_id IS NOT NULL;
-- Sprint 10: the facts slice (urn:kg:facts/<cardId>) and the Tier 3 slice (urn:kg:tier3/<cardId>) are built-in slices like the mention slices:
-- DOMAIN graphs of no KG, always with their card.
ALTER TABLE rdf_graphs DROP CONSTRAINT rdf_graphs_domain,
  ADD CONSTRAINT rdf_graphs_domain CHECK (tier <> 'DOMAIN' OR kg_id IS NOT NULL
    OR (card_id IS NOT NULL AND (iri LIKE 'urn:kg:mentions/%' OR iri LIKE 'urn:kg:facts/%' OR iri LIKE 'urn:kg:tier3/%')));

-- A DOMAIN graph's KG, card and place are derived here from its IRI, never taken from the writer: urn:kg:<slug> or urn:kg:<slug>/<x> is the
-- KG's (a current one); a final segment that is a card id makes it that Edition's slice, placed at the Edition's Volume; anything else is
-- reference data, placed at the KG's node. So no writer can put a slice where a reader of another subtree would see it.
CREATE FUNCTION rdf_graphs_domain_place() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE kg RECORD; tail TEXT; held TEXT; builtin TEXT;
BEGIN
  IF NEW.tier <> 'DOMAIN' THEN
    RETURN NEW;
  END IF;
  SELECT tier INTO held FROM rdf_graphs WHERE iri = NEW.iri;
  IF held IS NOT NULL AND held <> 'DOMAIN' THEN       -- checked here: the tier checks run before ON CONFLICT could see it
    RAISE EXCEPTION 'suci: the graph % is a % graph, not a DOMAIN one', NEW.iri, held USING ERRCODE = 'check_violation';
  END IF;
  builtin := substring(NEW.iri FROM '^urn:kg:(mentions|facts|tier3)/');
  IF builtin IS NOT NULL THEN
    NEW.kg_id := NULL;
    tail := substr(NEW.iri, length('urn:kg:' || builtin || '/') + 1);
  ELSE
    SELECT k.kg_id, k.iri, n.ltree_path INTO kg FROM domain_kgs k JOIN library_nodes n ON n.node_id = k.node_id
     WHERE k.tx_to IS NULL AND (NEW.iri = k.iri OR starts_with(NEW.iri, k.iri || '/'));
    IF NOT FOUND THEN
      RAISE EXCEPTION 'suci: there is no Domain KG for the graph %', NEW.iri USING ERRCODE = 'check_violation';
    END IF;
    NEW.kg_id := kg.kg_id;
    tail := CASE WHEN NEW.iri = kg.iri THEN '' ELSE substr(NEW.iri, length(kg.iri) + 2) END;
  END IF;
  NEW.card_id := CASE WHEN tail ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN tail::uuid END;
  IF NEW.card_id IS NOT NULL THEN
    SELECT n.ltree_path INTO NEW.ltree_path FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = NEW.card_id;
    IF NOT FOUND THEN
      RAISE EXCEPTION 'suci: there is no Edition % for the slice %', tail, NEW.iri USING ERRCODE = 'check_violation';
    END IF;
  ELSIF NEW.kg_id IS NOT NULL THEN
    NEW.ltree_path := kg.ltree_path;
  ELSE
    RAISE EXCEPTION 'suci: a built-in slice is named urn:kg:%/<card id>, not %', builtin, NEW.iri USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER rdf_graphs_domain_place BEFORE INSERT ON rdf_graphs FOR EACH ROW EXECUTE FUNCTION rdf_graphs_domain_place();

-- SHELF graphs (Sprint 13). A graph is governed by the ACL of the node it is placed at, so a SHELF graph placed by hand would be a grant by
-- placement. A SHELF graph is now one member Edition's part of a Shelf, urn:focus:<shelf id>/<card id>: its card and its place (the Edition's
-- Volume) are derived here from its IRI, never taken from the writer, on insert and on every update (a move re-derives the same path). The
-- transactional writer and the bulk loader refuse SHELF graphs, and S13 writes none: Tier C is worked out per reader from the member Editions'
-- own graphs.
ALTER TABLE rdf_graphs DROP CONSTRAINT rdf_graphs_shelf,
  ADD CONSTRAINT rdf_graphs_shelf CHECK (tier <> 'SHELF' OR (card_id IS NOT NULL AND kg_id IS NULL
    AND iri ~ '^urn:focus:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'));
CREATE FUNCTION rdf_graphs_shelf_place() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE parts TEXT[]; held TEXT;
BEGIN
  IF TG_OP = 'INSERT' THEN
    SELECT tier INTO held FROM rdf_graphs WHERE iri = NEW.iri;
    IF held IS NOT NULL AND held <> 'SHELF' THEN
      RAISE EXCEPTION 'suci: the graph % is a % graph, not a SHELF one', NEW.iri, held USING ERRCODE = 'check_violation';
    END IF;
  END IF;
  parts := regexp_match(NEW.iri, '^urn:focus:([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$');
  IF parts IS NULL THEN
    RAISE EXCEPTION 'suci: a Shelf graph is named urn:focus:<shelf id>/<card id>, not %', NEW.iri USING ERRCODE = 'check_violation';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM shelves WHERE shelf_id = parts[1]::uuid) THEN
    RAISE EXCEPTION 'suci: there is no shelf % for the graph %', parts[1], NEW.iri USING ERRCODE = 'check_violation';
  END IF;
  NEW.card_id := parts[2]::uuid;
  NEW.kg_id := NULL;
  SELECT n.ltree_path INTO NEW.ltree_path FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id WHERE cc.card_id = NEW.card_id;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'suci: there is no Edition % for the graph %', parts[2], NEW.iri USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER rdf_graphs_shelf_place BEFORE INSERT OR UPDATE ON rdf_graphs FOR EACH ROW WHEN (NEW.tier = 'SHELF') EXECUTE FUNCTION rdf_graphs_shelf_place();

-- The statements. Edition graphs are written once; domain and Shelf graphs keep history (tx_from/tx_to) for as-of reads.
CREATE TABLE rdf_quads (
  g        BIGINT NOT NULL,                         -- rdf_graphs.graph_id
  s        BIGINT NOT NULL,                         -- rdf_terms.term_id
  p        BIGINT NOT NULL,
  o        BIGINT NOT NULL,
  tx_from  TIMESTAMPTZ NOT NULL DEFAULT now(),
  tx_to    TIMESTAMPTZ,                             -- null: current
  CHECK (tx_to IS NULL OR tx_to > tx_from)
) PARTITION BY HASH (g);
DO $$
BEGIN
  FOR i IN 0..15 LOOP
    EXECUTE format('CREATE TABLE rdf_quads_p%s PARTITION OF rdf_quads FOR VALUES WITH (MODULUS 16, REMAINDER %s)', lpad(i::text, 2, '0'), i);
  END LOOP;
END $$;
-- One current statement per graph; the three access orders, each with the graph last so the scope filter is answered from the index.
CREATE UNIQUE INDEX rdf_quads_current ON rdf_quads (g, s, p, o) WHERE tx_to IS NULL;
CREATE INDEX rdf_quads_spo ON rdf_quads (s, p, o, g);
CREATE INDEX rdf_quads_pos ON rdf_quads (p, o, s, g);
CREATE INDEX rdf_quads_osp ON rdf_quads (o, s, p, g);
-- Scope first (Sprint 10): the compiler reads statements graph by graph, from the reader's scope (scope x rdf_quads on g), so a term used only
-- in graphs the reader cannot see costs nothing to look up. These two orders answer a bound predicate, with its subject or object, inside one
-- graph; the term-first orders above serve the writers, the term collector and the bulk loader. Their size is in LIMITS.md.
CREATE INDEX rdf_quads_gpso ON rdf_quads (g, p, s, o);
CREATE INDEX rdf_quads_gpos ON rdf_quads (g, p, o, s);

-- The graph outbox: every graph change, in position order. With the PostgreSQL provider it is the history of what was applied (in the
-- same transaction as the catalog); with another provider the graph-writer lease holder applies it to that store (§8.16).
CREATE TABLE graph_outbox (
  position     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  change_id    TEXT UNIQUE NOT NULL,                -- GraphChange.changeId: applying twice has the effect of once
  kind         TEXT NOT NULL CHECK (kind IN ('CREATE_GRAPH','ADD_QUADS','REMOVE_QUADS','DROP_GRAPH')),
  graph_iri    TEXT NOT NULL,
  body         BYTEA NOT NULL,                      -- the change, as RDF (N-Quads, compressed)
  -- The writing transaction. Positions are taken before commit, so a lower position may commit after a higher one; the relay reads only
  -- rows whose transaction is older than every one still running (tx_id < pg_snapshot_xmin(pg_current_snapshot())), and never skips one.
  tx_id        xid8 NOT NULL DEFAULT pg_current_xact_id(),
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now());

-- Sprint 10: a change to the outbox wakes its readers (the relay, the Graph Lens) at commit, with the highest position the statement wrote.
-- Only a hint: a reader still reads up to the snapshot horizon itself, so a lost or late notification delays it and never misleads it.
CREATE FUNCTION graph_outbox_notify() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE top BIGINT;
BEGIN
  SELECT max(position) INTO top FROM written;
  IF top IS NOT NULL THEN
    PERFORM pg_notify('suci_graph', top::text);
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER graph_outbox_writer_id BEFORE INSERT ON graph_outbox FOR EACH STATEMENT EXECUTE FUNCTION log_writer_id();
CREATE TRIGGER graph_outbox_notify AFTER INSERT ON graph_outbox REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION graph_outbox_notify();

-- Non-throwing casts for the graph query compiler (Sprint 8 gate fixes). A stored literal whose lexical form passes the compiler's pattern
-- but is not a value (2024-02-30T10:00:00Z, 1e999) reads as NULL, a SPARQL error, instead of failing the query: a query must never fail
-- because of a value, least of all one in a graph the reader cannot see (the planner may test it before applying the scope). The float and
-- numeric ones are IMMUTABLE so a constant folds safely at plan time; timestamptz input depends on settings, so STABLE.
CREATE FUNCTION suci_try_float8(t TEXT) RETURNS FLOAT8 LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE AS $$
BEGIN
  IF pg_input_is_valid(t, 'float8') THEN RETURN t::float8; END IF;
  RETURN NULL;
END $$;
CREATE FUNCTION suci_try_float4(t TEXT) RETURNS FLOAT4 LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE AS $$
BEGIN
  IF pg_input_is_valid(t, 'float4') THEN RETURN t::float4; END IF;
  RETURN NULL;
END $$;
CREATE FUNCTION suci_try_numeric(t TEXT) RETURNS NUMERIC LANGUAGE plpgsql IMMUTABLE STRICT PARALLEL SAFE AS $$
BEGIN
  IF pg_input_is_valid(t, 'numeric') THEN RETURN t::numeric; END IF;
  RETURN NULL;
END $$;
CREATE FUNCTION suci_try_timestamptz(t TEXT) RETURNS TIMESTAMPTZ LANGUAGE plpgsql STABLE STRICT PARALLEL SAFE AS $$
BEGIN
  IF pg_input_is_valid(t, 'timestamptz') THEN RETURN t::timestamptz; END IF;
  RETURN NULL;
END $$;

-- How far each graph store has applied the outbox (one row per provider in use)
CREATE TABLE graph_positions (
  provider     TEXT PRIMARY KEY,
  position     BIGINT NOT NULL DEFAULT 0,
  fencing_token BIGINT NOT NULL DEFAULT 0,
  updated_at   TIMESTAMPTZ NOT NULL DEFAULT now());

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Answer Receipts: an append-only log; Merkle leaves are sealed by the Merkle-log lease holder (§8.16)
CREATE SEQUENCE receipt_leaf_seq AS BIGINT MINVALUE 0 START WITH 0;   -- Merkle leaves are numbered from 0
CREATE TABLE answer_receipts (
  receipt_id   TEXT PRIMARY KEY,
  asked_at     TIMESTAMPTZ NOT NULL,
  as_of        TIMESTAMPTZ NOT NULL,
  principal    TEXT NOT NULL,
  agent        TEXT,
  scope_hash   TEXT NOT NULL,
  evidence     JSONB NOT NULL,
  claims       JSONB NOT NULL,
  models       JSONB NOT NULL,
  prompt_hash  TEXT NOT NULL,
  signature    BYTEA NOT NULL,
  merkle_leaf  BIGINT UNIQUE NOT NULL DEFAULT nextval('receipt_leaf_seq'),
  node_id      TEXT NOT NULL);                       -- the cluster node that answered

CREATE TABLE merkle_tree_heads (
  tree_size    BIGINT PRIMARY KEY,                   -- leaves 0 .. tree_size-1
  root_hash    BYTEA NOT NULL,
  signature    BYTEA NOT NULL,
  timestamp_token BYTEA,                             -- RFC 3161 / eIDAS
  sealed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  fencing_token BIGINT NOT NULL);

-- Receipts and Editions are never changed or deleted (shredding destroys keys, not rows)
CREATE FUNCTION refuse_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'suci: % is append-only', TG_TABLE_NAME;
END $$;
CREATE FUNCTION signing_keys_only_retire() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' OR NEW.key_id <> OLD.key_id OR NEW.ml_dsa_public <> OLD.ml_dsa_public OR NEW.ed25519_public <> OLD.ed25519_public
     OR NEW.node_id <> OLD.node_id OR (OLD.retired_at IS NOT NULL AND NEW.retired_at IS DISTINCT FROM OLD.retired_at) THEN
    RAISE EXCEPTION 'signing keys are only ever retired' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER signing_keys_retire_only BEFORE UPDATE OR DELETE ON signing_keys FOR EACH ROW EXECUTE FUNCTION signing_keys_only_retire();
CREATE TRIGGER answer_receipts_append_only BEFORE UPDATE OR DELETE ON answer_receipts FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER merkle_tree_heads_append_only BEFORE UPDATE OR DELETE ON merkle_tree_heads FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER catalog_cards_append_only BEFORE UPDATE OR DELETE ON catalog_cards FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER catalog_cards_chain BEFORE INSERT ON catalog_cards FOR EACH ROW EXECUTE FUNCTION catalog_cards_chain();
CREATE TRIGGER audit_log_append_only BEFORE UPDATE OR DELETE ON audit_log FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER edition_events_append_only BEFORE UPDATE OR DELETE ON edition_events FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER publication_log_append_only BEFORE UPDATE ON publication_log FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER publication_log_no_truncate BEFORE TRUNCATE ON publication_log FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER llm_ledger_append_only BEFORE UPDATE OR DELETE ON llm_ledger FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER llm_prompts_append_only BEFORE UPDATE OR DELETE ON llm_prompts FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER node_moves_append_only BEFORE UPDATE OR DELETE ON node_moves FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER ontology_editions_append_only BEFORE UPDATE OR DELETE ON ontology_editions FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER ontology_editions_no_truncate BEFORE TRUNCATE ON ontology_editions FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
-- A binding row is only ever closed in transaction time (tx_to set once, nothing else changed); a change of what holds is a new row
CREATE FUNCTION ontology_bindings_only_close() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' OR OLD.tx_to IS NOT NULL OR NEW.tx_to IS NULL OR (to_jsonb(NEW) - 'tx_to') <> (to_jsonb(OLD) - 'tx_to') THEN
    RAISE EXCEPTION 'suci: ontology bindings are only ever closed' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER ontology_bindings_close_only BEFORE UPDATE OR DELETE ON ontology_bindings FOR EACH ROW EXECUTE FUNCTION ontology_bindings_only_close();
CREATE TRIGGER ontology_bindings_no_truncate BEFORE TRUNCATE ON ontology_bindings FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER hold_shelf_no_truncate BEFORE TRUNCATE ON hold_shelf FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Shelves (Sprint 13, F-SHELF): a Shelf selects Volumes, by hand (STATIC), by a rule (DYNAMIC) or both (HYBRID: rule and INCLUDE, minus
-- EXCLUDE); a Study Table is a person's own static Shelf that expires. A Shelf is a selector, never a grant: what a reader gets from it is
-- always the reader's own scope intersected with its membership, worked out per reader (suci-shelves), so no table here holds a count, a
-- total or anything else about members a reader might not see. Versions, members and shares are bitemporal and only ever closed; matches
-- are ids only and never change, since an Edition's content and a version's rule never do. The epoch shelves follows the four tables that
-- say who sees what (Epochs.java).

-- A Shelf's identity, never updated. A homed Shelf (SHELF) lives at a Library or a Wing, whose content.read sees it; a Study Table may have
-- no home (personal). READING_ROOM and EXAM_ROOM stay in the vocabulary, but the API refuses them in S13. Re-homing a Shelf and publishing a
-- Study Table (the maker-checker kinds shelf.rehome and shelf.publish) make a new Shelf that names the one it replaces, which is retired:
-- so who could see what, as of any time, is the old row's answer and never rewritten.
CREATE TABLE shelves (
  shelf_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  kind          TEXT NOT NULL CHECK (kind IN ('SHELF','STUDY_TABLE','READING_ROOM','EXAM_ROOM')),
  home_node_id  UUID REFERENCES library_nodes(node_id),
  owner         TEXT NOT NULL REFERENCES principals(principal_id),
  created_by    TEXT NOT NULL REFERENCES principals(principal_id),
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  replaces      UUID REFERENCES shelves(shelf_id),
  CONSTRAINT shelves_homed CHECK (kind = 'STUDY_TABLE' OR home_node_id IS NOT NULL),
  CONSTRAINT shelves_replaces CHECK (replaces IS NULL OR replaces <> shelf_id));
CREATE INDEX shelves_home ON shelves (home_node_id) WHERE home_node_id IS NOT NULL;
CREATE INDEX shelves_owner ON shelves (owner);
CREATE UNIQUE INDEX shelves_replaced_once ON shelves (replaces) WHERE replaces IS NOT NULL;
CREATE FUNCTION shelves_home_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF NEW.home_node_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM library_nodes WHERE node_id = NEW.home_node_id AND node_type IN ('LIBRARY','WING')) THEN
    RAISE EXCEPTION 'suci: a Shelf''s home is a Library or a Wing' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER shelves_home_check BEFORE INSERT ON shelves FOR EACH ROW EXECUTE FUNCTION shelves_home_check();
CREATE TRIGGER shelves_append_only BEFORE UPDATE OR DELETE ON shelves FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER shelves_no_truncate BEFORE TRUNCATE ON shelves FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- What a Shelf is at a version: its name, its mode and its rule (a closed JSON tree, compiled by RuleSql; rule_sha256 the SHA-256 of its
-- canonical JSON), compiled_for the ontology Edition IRIs its type atoms were expanded against. A rule change writes a PENDING version (and its
-- shelf.backfill work) in one transaction; the backfill's last transaction closes the ACTIVE row and makes the PENDING one ACTIVE. A state
-- change is a closed row and a new one, never an update. At most one ACTIVE and one PENDING version per Shelf. A Study Table is static and
-- expires (30 days by default, at most 90 from when its version is written); at expiry its version closes and its shares end, nothing is
-- deleted. A retired Shelf is one with no open version. valid_from here and in shelf_members is '-infinity' unless an editor gives a valid
-- time: a Shelf answers in transaction time only, so a past validAt on a Shelf made now still answers, and a past knownAt does not.
CREATE TABLE shelf_versions (
  shelf_id      UUID NOT NULL REFERENCES shelves(shelf_id),
  version       INT NOT NULL CHECK (version > 0),
  name          TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
  description   TEXT CHECK (length(description) <= 4000),
  mode          TEXT NOT NULL CHECK (mode IN ('STATIC','DYNAMIC','HYBRID')),
  rule          JSONB,
  rule_sha256   TEXT CHECK (rule_sha256 ~ '^[0-9a-f]{64}$'),
  compiled_for  TEXT[] NOT NULL DEFAULT '{}',
  expires_at    TIMESTAMPTZ,
  state         TEXT NOT NULL CHECK (state IN ('PENDING','ACTIVE','SUPERSEDED','ABANDONED')),
  active_from   TIMESTAMPTZ,
  created_by    TEXT NOT NULL REFERENCES principals(principal_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT '-infinity', valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  PRIMARY KEY (shelf_id, version, tx_from),
  CONSTRAINT shelf_versions_rule CHECK ((mode = 'STATIC') = (rule IS NULL) AND (rule IS NULL) = (rule_sha256 IS NULL)),
  CONSTRAINT shelf_versions_active CHECK ((state = 'ACTIVE') <= (active_from IS NOT NULL)),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX shelf_versions_current ON shelf_versions (shelf_id, version) WHERE tx_to IS NULL;
CREATE UNIQUE INDEX shelf_versions_one_active ON shelf_versions (shelf_id) WHERE state = 'ACTIVE' AND tx_to IS NULL;
CREATE UNIQUE INDEX shelf_versions_one_pending ON shelf_versions (shelf_id) WHERE state = 'PENDING' AND tx_to IS NULL;
CREATE FUNCTION shelf_versions_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE k TEXT;
BEGIN
  SELECT kind INTO k FROM shelves WHERE shelf_id = NEW.shelf_id;
  IF k = 'STUDY_TABLE' AND (NEW.mode <> 'STATIC' OR NEW.expires_at IS NULL) THEN
    RAISE EXCEPTION 'suci: a Study Table is static and has an expiry' USING ERRCODE = 'check_violation';
  END IF;
  IF k = 'STUDY_TABLE' AND NEW.expires_at > NEW.tx_from + interval '90 days' THEN
    RAISE EXCEPTION 'suci: a Study Table expires within 90 days' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER shelf_versions_check BEFORE INSERT ON shelf_versions FOR EACH ROW EXECUTE FUNCTION shelf_versions_check();
CREATE TRIGGER shelf_versions_close_only BEFORE UPDATE OR DELETE ON shelf_versions FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER shelf_versions_no_truncate BEFORE TRUNCATE ON shelf_versions FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- The static node list: a Volume, or a Stack or Wing standing for its subtree, included or excluded (EXCLUDE beats a rule and an INCLUDE). A
-- pin names one Edition of the Volume itself; it shows only to a reader who may read that Edition (it is their current one, or they may read
-- history), so a pin never widens.
CREATE TABLE shelf_members (
  member_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  shelf_id      UUID NOT NULL REFERENCES shelves(shelf_id),
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  effect        TEXT NOT NULL CHECK (effect IN ('INCLUDE','EXCLUDE')),
  pinned_card   UUID REFERENCES catalog_cards(card_id),
  added_by      TEXT NOT NULL REFERENCES principals(principal_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT '-infinity', valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  CONSTRAINT shelf_members_pin CHECK (pinned_card IS NULL OR effect = 'INCLUDE'),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX shelf_members_shelf ON shelf_members (shelf_id, node_id) WHERE tx_to IS NULL;
CREATE INDEX shelf_members_shelf_closed ON shelf_members (shelf_id, node_id, tx_to) WHERE tx_to IS NOT NULL;   -- as-of reads of closed member rows stay keyed by the Shelf, never by the node (S13 leakage v7)
CREATE INDEX shelf_members_shelf_closed_at ON shelf_members (shelf_id, tx_to) WHERE tx_to IS NOT NULL;   -- a Shelf's rows closed after knownAt, without reading those closed before it (S13 leakage v7)
-- no index by node alone: a read by node passes every Shelf's rows there, hidden ones included (onPath ruling, s13-batch); nothing deletes a library_nodes row, so the foreign key needs none
CREATE FUNCTION shelf_members_pin_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF NEW.pinned_card IS NOT NULL AND NOT EXISTS (SELECT 1 FROM catalog_cards WHERE card_id = NEW.pinned_card AND volume_node_id = NEW.node_id) THEN
    RAISE EXCEPTION 'suci: a pin names an Edition of the Volume itself' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER shelf_members_pin_check BEFORE INSERT ON shelf_members FOR EACH ROW EXECUTE FUNCTION shelf_members_pin_check();
CREATE TRIGGER shelf_members_close_only BEFORE UPDATE OR DELETE ON shelf_members FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER shelf_members_no_truncate BEFORE TRUNCATE ON shelf_members FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- A rule version's under roots, for routing: the matcher finds the versions whose roots cover a card's Volume through the GiST index. Kept at
-- the roots' current paths by a move (PgStacks), as rdf_graphs is.
CREATE TABLE shelf_rule_roots (
  shelf_id      UUID NOT NULL REFERENCES shelves(shelf_id),
  version       INT NOT NULL,
  root_node_id  UUID NOT NULL REFERENCES library_nodes(node_id),
  root_path     ltree NOT NULL,
  PRIMARY KEY (shelf_id, version, root_node_id));
CREATE INDEX shelf_rule_roots_path ON shelf_rule_roots USING GIST (root_path);

-- Positive matches of a rule version, ids only: an Edition matches or not by its own immutable content and the pinned ontology, so a match
-- never changes. Whether a reader sees it is decided at read time (the Edition the reader sees, and the reader's scope). A shred deletes the
-- card's matches: a kept one would answer "was it on this shelf?" about shredded content.
CREATE TABLE shelf_matches (
  shelf_id        UUID NOT NULL REFERENCES shelves(shelf_id),
  version         INT NOT NULL,
  card_id         UUID NOT NULL REFERENCES catalog_cards(card_id),
  volume_node_id  UUID NOT NULL REFERENCES library_nodes(node_id),
  matched_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (shelf_id, version, card_id));
CREATE INDEX shelf_matches_card ON shelf_matches (card_id);

-- The Volumes with at least one matching card, by path, for reads that start from the reader's side: the reader's allowed-minus-denied
-- subtrees are ranges of path_ord, so hidden Volumes cost nothing. Kept at the Volumes' current paths by a move (PgStacks).
CREATE TABLE shelf_volume_index (
  shelf_id        UUID NOT NULL REFERENCES shelves(shelf_id),
  version         INT NOT NULL,
  path_ord        ltree NOT NULL,
  volume_node_id  UUID NOT NULL REFERENCES library_nodes(node_id),
  PRIMARY KEY (shelf_id, version, path_ord));
CREATE INDEX shelf_volume_index_volume ON shelf_volume_index (volume_node_id);

-- A rule version's backfill: card_no in (cursor_card_no, upper_card_no], a batch a transaction, each checked against its claim's fencing token;
-- it resumes from the cursor after a crash. ABANDONED: the rule changed again before it finished.
CREATE TABLE shelf_backfills (
  shelf_id        UUID NOT NULL REFERENCES shelves(shelf_id),
  version         INT NOT NULL,
  cursor_card_no  BIGINT NOT NULL DEFAULT 0 CHECK (cursor_card_no >= 0),
  upper_card_no   BIGINT NOT NULL CHECK (upper_card_no >= 0),
  state           TEXT NOT NULL DEFAULT 'RUNNING' CHECK (state IN ('RUNNING','DONE','ABANDONED')),
  fencing         BIGINT,
  started_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at     TIMESTAMPTZ,
  PRIMARY KEY (shelf_id, version),
  CHECK (cursor_card_no <= upper_card_no),
  CHECK ((state = 'RUNNING') = (finished_at IS NULL)));

-- Who else sees a Shelf (VIEW) or edits it (EDIT): a person, an agent or a group. Direct and audited for an owner's person-to-person VIEW
-- share of a Study Table inside its home Wing; otherwise through the maker-checker kind shelf.share (change_id). Revoking closes the row.
CREATE TABLE shelf_shares (
  shelf_id      UUID NOT NULL REFERENCES shelves(shelf_id),
  principal_id  TEXT NOT NULL REFERENCES principals(principal_id),
  role          TEXT NOT NULL CHECK (role IN ('VIEW','EDIT')),
  shared_by     TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID REFERENCES admin_changes(change_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  PRIMARY KEY (shelf_id, principal_id, tx_from),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX shelf_shares_current ON shelf_shares (shelf_id, principal_id) WHERE tx_to IS NULL;
CREATE INDEX shelf_shares_principal ON shelf_shares (principal_id) WHERE tx_to IS NULL;
CREATE TRIGGER shelf_shares_close_only BEFORE UPDATE OR DELETE ON shelf_shares FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER shelf_shares_no_truncate BEFORE TRUNCATE ON shelf_shares FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- The Librarian (Sprint 14): answers to a reader's question about a Reading Room, which is a view of a Shelf and not a stored object (owner
-- decision 6). The model reads only passages that LibrarySearch gave the asker, on that Shelf, at that instant; these tables record exactly
-- which, so an answer can be replayed and re-checked against the reader's scope at every later read.
--
-- An answer is append-only. What may change is only its sealed text, forgotten: question_enc and response_enc are AES-256-GCM (Envelope)
-- under the answer's own data key, bound to the answer_id, and key_enc is that key wrapped by a key ring's master key, as a feed
-- subscription's key_enc is. Forgetting deletes all three and says why (purged): EXPIRED, by the librarian.expire work after retention
-- (owner decision 5: 400 days by default, never under six months), or SHREDDED, when a card the answer's passages came from is shredded (a
-- kept answer would quote shredded text). Every hash stays, as proof of what was asked and answered.
-- question_mac is HMAC-SHA-256 of the question under a MAC key derived from a key ring's master key (label librarian-question), never a plain
-- hash: a short or guessed question cannot be confirmed from it once its text is forgotten. question_key_id names that key (the ring and the
-- label's version), so a MAC stays checkable after the ring rotates. The audit line carries the same MAC. response_sha256 and answer_sha256
-- stay plain SHA-256: long text, compared by the determinism check.
-- Only a person asks (owner decision 3): an answer is never recorded for an agent, a service or a group, whatever roles it holds.
-- valid_at and known_at are the one fixed pair every step used: a missing knownAt is the server's clock when the ask began, never "now" later.
-- search_request is the LibrarySearch request as made (modes, limit, statsVersion, embedModel, queryId). result: ANSWERED (at least one
-- sentence kept), NO_SUPPORT (no hit, or no sentence with a verified quote: the fixed refusal), POLICY (no passage may go to a model, or no
-- approved ANSWER card), OVER_BUDGET, FAILED. dropped: the sentences removed by the quote check. call_id is the model call, when one was made.
CREATE TABLE librarian_answers (
  answer_id        UUID PRIMARY KEY,
  ask_key          TEXT NOT NULL CHECK (char_length(ask_key) BETWEEN 1 AND 200),   -- the caller's idempotency key: a retry gets this answer
  principal        TEXT NOT NULL REFERENCES principals(principal_id),
  shelf_id         UUID NOT NULL REFERENCES shelves(shelf_id),
  shelf_version    INT NOT NULL CHECK (shelf_version > 0),
  valid_at         TIMESTAMPTZ NOT NULL,
  known_at         TIMESTAMPTZ NOT NULL,
  question_mac     TEXT NOT NULL CHECK (question_mac ~ '^[0-9a-f]{64}$'),
  question_key_id  TEXT NOT NULL CHECK (char_length(question_key_id) BETWEEN 1 AND 300),
  question_enc     BYTEA,
  key_enc          BYTEA,
  search_request   JSONB NOT NULL CHECK (jsonb_typeof(search_request) = 'object'),
  prompt_id        TEXT,
  prompt_version   INT,
  prompt_sha256    TEXT CHECK (prompt_sha256 ~ '^[0-9a-f]{64}$'),
  schema_sha256    TEXT CHECK (schema_sha256 ~ '^[0-9a-f]{64}$'),
  model            TEXT,
  model_digest     TEXT,
  model_card_id    UUID REFERENCES model_cards(model_card_id),
  params           JSONB CHECK (params IS NULL OR jsonb_typeof(params) = 'object'),   -- temperature 0, the seed, the token caps
  call_id          UUID REFERENCES llm_calls(call_id),
  request_sha256   TEXT CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
  response_sha256  TEXT CHECK (response_sha256 ~ '^[0-9a-f]{64}$'),                -- the model's output as it came
  response_enc     BYTEA,
  answer_sha256    TEXT CHECK (answer_sha256 ~ '^[0-9a-f]{64}$'),                  -- the answer as served, after the quote check
  dropped          INT NOT NULL DEFAULT 0 CHECK (dropped >= 0),
  result           TEXT NOT NULL CHECK (result IN ('ANSWERED','NO_SUPPORT','POLICY','OVER_BUDGET','FAILED')),
  purged           TEXT CHECK (purged IN ('EXPIRED','SHREDDED')),
  purged_at        TIMESTAMPTZ,
  at               TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (principal, ask_key),
  FOREIGN KEY (prompt_id, prompt_version) REFERENCES llm_prompts(prompt_id, version),
  CONSTRAINT librarian_answers_sealed CHECK ((question_enc IS NULL AND response_enc IS NULL) OR key_enc IS NOT NULL),
  CONSTRAINT librarian_answers_response CHECK (response_enc IS NULL OR response_sha256 IS NOT NULL),
  CONSTRAINT librarian_answers_call CHECK (call_id IS NULL OR (prompt_id IS NOT NULL AND prompt_version IS NOT NULL AND prompt_sha256 IS NOT NULL
                                           AND schema_sha256 IS NOT NULL AND model IS NOT NULL AND request_sha256 IS NOT NULL)),
  CONSTRAINT librarian_answers_answered CHECK (result <> 'ANSWERED' OR (call_id IS NOT NULL AND model_card_id IS NOT NULL
                                               AND response_sha256 IS NOT NULL AND answer_sha256 IS NOT NULL)),
  CONSTRAINT librarian_answers_purged CHECK ((purged IS NULL) = (purged_at IS NULL)
                                             AND (purged IS NULL OR (question_enc IS NULL AND response_enc IS NULL AND key_enc IS NULL))));
CREATE INDEX librarian_answers_own ON librarian_answers (principal, at DESC, answer_id);    -- a reader's own answers, newest first
CREATE INDEX librarian_answers_expiring ON librarian_answers (at)
  WHERE question_enc IS NOT NULL OR response_enc IS NOT NULL OR key_enc IS NOT NULL;   -- what librarian.expire still has to forget

-- The passages the Librarian was given, in prompt order (rank 1 is passage 1 of the prompt), in S11's unit: the card, the passage's ordinal
-- and the SHA-256 of its text. used: the passage went into the prompt; false when its nearest ANSWER policy is off (it is still listed,
-- since the reader may read it). injection_suspect: the passage matched the injection patterns; it is kept and flagged, never dropped. A
-- shred keeps these rows, which say which answers to forget, and empties their chunk_sha256 (a fingerprint of the shredded text, leakage v11
-- ruling 5): a passage with no hash is one whose support is gone.
CREATE TABLE librarian_answer_passages (
  answer_id          UUID NOT NULL REFERENCES librarian_answers(answer_id),
  rank               INT NOT NULL CHECK (rank BETWEEN 1 AND 64),
  card_id            UUID NOT NULL REFERENCES catalog_cards(card_id),
  ordinal            INT NOT NULL CHECK (ordinal >= 0),
  chunk_sha256       TEXT CHECK (chunk_sha256 IS NULL OR chunk_sha256 ~ '^[0-9a-f]{64}$'),
  used               BOOLEAN NOT NULL,
  injection_suspect  BOOLEAN NOT NULL DEFAULT FALSE,
  PRIMARY KEY (answer_id, rank));
CREATE INDEX librarian_answer_passages_card ON librarian_answer_passages (card_id);    -- for a shred

-- What may change of an answer: its sealed text, only ever to nothing, with why and when, once. Nothing else, and never a delete.
CREATE FUNCTION librarian_answers_only_forget() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  sealed CONSTANT TEXT[] := ARRAY['question_enc','response_enc','key_enc','purged','purged_at'];
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: answers are never deleted; only their sealed text is forgotten' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (to_jsonb(NEW) - sealed) <> (to_jsonb(OLD) - sealed) THEN
    RAISE EXCEPTION 'suci: an answer is never altered; only its sealed text is forgotten' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (NEW.question_enc IS NOT NULL AND NEW.question_enc IS DISTINCT FROM OLD.question_enc)
     OR (NEW.response_enc IS NOT NULL AND NEW.response_enc IS DISTINCT FROM OLD.response_enc)
     OR (NEW.key_enc IS NOT NULL AND NEW.key_enc IS DISTINCT FROM OLD.key_enc) THEN
    RAISE EXCEPTION 'suci: an answer''s sealed text is only ever forgotten' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF OLD.purged IS NOT NULL AND (NEW.purged, NEW.purged_at) IS DISTINCT FROM (OLD.purged, OLD.purged_at) THEN
    RAISE EXCEPTION 'suci: an answer is forgotten once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.purged IS NULL AND (NEW.question_enc, NEW.response_enc, NEW.key_enc) IS DISTINCT FROM (OLD.question_enc, OLD.response_enc, OLD.key_enc) THEN
    RAISE EXCEPTION 'suci: forgetting an answer''s text says why' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER librarian_answers_only_forget BEFORE UPDATE OR DELETE ON librarian_answers FOR EACH ROW EXECUTE FUNCTION librarian_answers_only_forget();

-- Only a person asks the Librarian: an agent holding reader somewhere would hold librarian.ask, so the store refuses it as well as the door.
CREATE FUNCTION librarian_answers_people_only() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.principal AND p.kind = 'USER') THEN
    RAISE EXCEPTION 'suci: only a person asks the Librarian' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER librarian_answers_people_only BEFORE INSERT ON librarian_answers FOR EACH ROW EXECUTE FUNCTION librarian_answers_people_only();
CREATE TRIGGER librarian_answers_no_truncate BEFORE TRUNCATE ON librarian_answers FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
-- What may change of an answer's passage: its hash, only ever to nothing, and only once its card is shredded. Nothing else, and never a delete.
CREATE FUNCTION librarian_answer_passages_only_forget() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: an answer''s passages are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (to_jsonb(NEW) - 'chunk_sha256') <> (to_jsonb(OLD) - 'chunk_sha256') OR NEW.chunk_sha256 IS NOT NULL
     OR NOT cards_shredded(ARRAY[OLD.card_id]) THEN
    RAISE EXCEPTION 'suci: an answer''s passage only loses its hash, when its Edition is shredded' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER librarian_answer_passages_only_forget BEFORE UPDATE OR DELETE ON librarian_answer_passages FOR EACH ROW
  EXECUTE FUNCTION librarian_answer_passages_only_forget();
CREATE TRIGGER librarian_answer_passages_no_truncate BEFORE TRUNCATE ON librarian_answer_passages FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- The old row versions of forgotten answers still hold the text and the wrapped key until a vacuum: asks the shred-vacuum work for one
-- (PgShredVacuum), once per transaction, when anything was forgotten.
CREATE FUNCTION librarian_vacuum(forgotten INT) RETURNS VOID LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF forgotten > 0 AND current_setting('suci.librarian_vacuum', true) IS DISTINCT FROM pg_current_xact_id()::text THEN
    INSERT INTO work_queue (kind, partition_key, payload)
      VALUES ('shred-vacuum', 'librarian_answers', jsonb_build_object('table', 'librarian_answers', 'xid', pg_current_xact_id()::text));
    PERFORM set_config('suci.librarian_vacuum', pg_current_xact_id()::text, true);
  END IF;
END $$;

-- The shred rule: forgets the sealed text of every answer given any passage of these cards, and empties the hashes of those passages of the
-- cards that are shredded (leakage v11 ruling 5), asking a vacuum for each table; returns how many answers it forgot. Called by whatever
-- erases what was read out of an Edition (PgEditionKeys.eraseDerived), in the shred's own transaction.
CREATE FUNCTION librarian_forget(cards UUID[]) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n INT; m INT;
BEGIN
  UPDATE librarian_answers a SET question_enc = NULL, response_enc = NULL, key_enc = NULL, purged = 'SHREDDED', purged_at = now()
   WHERE a.answer_id IN (SELECT p.answer_id FROM librarian_answer_passages p WHERE p.card_id = ANY (cards))
     AND (a.question_enc IS NOT NULL OR a.response_enc IS NOT NULL OR a.key_enc IS NOT NULL);
  GET DIAGNOSTICS n = ROW_COUNT;
  PERFORM librarian_vacuum(n);
  UPDATE librarian_answer_passages p SET chunk_sha256 = NULL
   WHERE p.card_id = ANY (ARRAY(SELECT x FROM unnest(cards) x WHERE cards_shredded(ARRAY[x]))) AND p.chunk_sha256 IS NOT NULL;
  GET DIAGNOSTICS m = ROW_COUNT;
  PERFORM shred_vacuum_ask('librarian_answer_passages', m);
  RETURN n;
END $$;

-- Retention (work kind librarian.expire): forgets the sealed text of at most batch answers recorded before cutoff, oldest first, never one
-- that used an Edition under legal hold; returns how many. Refuses a cutoff less than six months back (the EU AI Act keeps logs at least that long), whatever a setting says.
CREATE FUNCTION librarian_expire(cutoff TIMESTAMPTZ, batch INT) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n INT;
BEGIN
  IF cutoff > now() - interval '183 days' THEN
    RAISE EXCEPTION 'suci: answers are kept at least six months' USING ERRCODE = 'invalid_parameter_value';
  END IF;
  IF batch IS NULL OR batch < 1 OR batch > 10000 THEN
    RAISE EXCEPTION 'suci: an expiry batch is 1 to 10000 answers' USING ERRCODE = 'invalid_parameter_value';
  END IF;
  UPDATE librarian_answers a SET question_enc = NULL, response_enc = NULL, key_enc = NULL, purged = 'EXPIRED', purged_at = now()
   WHERE a.answer_id IN (SELECT x.answer_id FROM librarian_answers x
                          WHERE x.at < cutoff AND (x.question_enc IS NOT NULL OR x.response_enc IS NOT NULL OR x.key_enc IS NOT NULL)
                            -- a legal hold stops the expiry of an answer that used a held Edition (S17 §3)
                            AND NOT EXISTS (SELECT 1 FROM librarian_answer_passages p WHERE p.answer_id = x.answer_id
                                               AND EXISTS (SELECT 1 FROM card_holds(p.card_id)))
                          ORDER BY x.at, x.answer_id LIMIT batch FOR UPDATE SKIP LOCKED);
  GET DIAGNOSTICS n = ROW_COUNT;
  PERFORM librarian_vacuum(n);
  RETURN n;
END $$;

-- A reader's own recent Reading Rooms, for "pick up where you left off": written and read only for the principal themselves, and joined
-- through the Shelf visibility rule on every read, so a Shelf no longer visible is never listed.
CREATE TABLE room_visits (
  principal   TEXT NOT NULL REFERENCES principals(principal_id) ON DELETE CASCADE,
  shelf_id    UUID NOT NULL REFERENCES shelves(shelf_id),
  last_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (principal, shelf_id));
CREATE INDEX room_visits_recent ON room_visits (principal, last_at DESC, shelf_id);

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Semantic Diff and Impact Ripple (Sprint 16, F-DIFF-01, F-TRU-05). A diff is two reads: a reader sees of it only what they could read by
-- opening both Editions, so these tables hold references only (ordinals, hashes, fact keys, term ids), never text, a value or a label (ruling
-- 1); text, values and labels are read from the two Editions at read time through the doors that already exist. A ripple follows
-- publication_log after the publish, never inside it, reaches direct dependents only (owner decision 6), and makes no task across a read
-- boundary: an edge whose dependent's owner cannot read the changed Edition is not stored at all, and only its count is kept (ruling 2).

-- Whether a JSON value holds references only (tasks.detail): every string is a SHA-256 (64 hex), a UUID or one of the diff's section, kind
-- and cause names; every number is whole (ordinals, tiers, term ids, which may be negative); every key is a short camelCase name; booleans and
-- nulls are what else it may hold. No fraction (a fact's value) and no free word (a currency, a ticker, a label). A guard, not the proof:
-- leakage v10 searches every row for passage text, values and labels.
CREATE FUNCTION refs_only(j JSONB) RETURNS BOOLEAN LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT NOT EXISTS (SELECT 1 FROM jsonb_path_query(j, 'strict $.**') v
     WHERE (jsonb_typeof(v) = 'string'
            AND (v #>> '{}') !~ '^([0-9a-f]{64}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$'
            AND (v #>> '{}') NOT IN ('NUMBERS','TRIPLES','TEXT','ADDED','REMOVED','CHANGED','MOVED','CONTENT','EXTRACTOR'))
        OR (jsonb_typeof(v) = 'number'
            AND CASE WHEN jsonb_typeof(v) = 'number' THEN (v #>> '{}')::numeric <> trunc((v #>> '{}')::numeric) ELSE FALSE END)
        OR (jsonb_typeof(v) = 'object' AND EXISTS (SELECT 1 FROM jsonb_object_keys(CASE WHEN jsonb_typeof(v) = 'object' THEN v ELSE '{}' END) k
                                                    WHERE k !~ '^[a-z][a-zA-Z0-9]{0,31}$')))
$$;

-- Whether a diff's counts are counts: {"NUMBERS": {"CHANGED": 12, ...}, "TRIPLES": {...}, "TEXT": {...}}, sections and kinds by name
-- (EXTRACTOR: the section's items caused by a new extractor alone), each a whole number from 0.
CREATE FUNCTION diff_counts_only(c JSONB) RETURNS BOOLEAN LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT jsonb_typeof(c) = 'object' AND NOT EXISTS (
    SELECT 1 FROM jsonb_each(CASE WHEN jsonb_typeof(c) = 'object' THEN c ELSE '{}' END) s
     WHERE s.key NOT IN ('NUMBERS','TRIPLES','TEXT') OR jsonb_typeof(s.value) <> 'object'
        OR EXISTS (SELECT 1 FROM jsonb_each(CASE WHEN jsonb_typeof(s.value) = 'object' THEN s.value ELSE '{}' END) k
                    WHERE k.key NOT IN ('ADDED','REMOVED','CHANGED','MOVED','EXTRACTOR')
                       OR CASE WHEN jsonb_typeof(k.value) <> 'number' THEN TRUE
                               ELSE (k.value)::numeric < 0 OR (k.value)::numeric <> trunc((k.value)::numeric) END))
$$;

-- Whether any of these cards has been shredded: its key DESTROYED (the key row held FOR SHARE, so a shred waits for the caller's transaction
-- or the caller sees it), or a SHREDDED event. A diff or ripple job that read an Edition before its shred must not write its hashes after
-- ripple_forget has run: edition_diffs_check and tasks_check refuse then (S16 review L1).
CREATE FUNCTION cards_shredded(cards UUID[]) RETURNS BOOLEAN LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  PERFORM 1 FROM edition_keys k JOIN catalog_cards c ON c.key_id = k.key_id WHERE c.card_id = ANY (cards) ORDER BY k.key_id FOR SHARE OF k;
  RETURN EXISTS (SELECT 1 FROM edition_keys k JOIN catalog_cards c ON c.key_id = k.key_id WHERE c.card_id = ANY (cards) AND k.state = 'DESTROYED')
      OR EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = ANY (cards) AND e.kind = 'SHREDDED');
END $$;

-- A diff of two Editions of one Volume, the earlier first (the diff the other way round is its mirror, made at read time), by one algorithm:
-- semantic-diff-1 is pure Java with no model and no setting that changes its result, so a pair gives the same diff_sha256 on every run and
-- every node; a changed algorithm is a new name, and old rows are worked out again on demand under it. state: PENDING (a diff.compute job makes it), DONE (items written; diff_sha256 and counts set), FAILED
-- (the job's error says why), TOO_LARGE (over 100,000 passages an Edition: no items, one sentence). coarse: past a cap (20,000 passages an
-- Edition, 2,000 changed passage pairs with word marks, 100,000 blank-node labelling steps a graph) the text is compared by passage only, or a
-- graph's blank-node parts are reported as replaced. ontologies_differ: the two Editions were validated against different ontology versions,
-- and the triples were compared as stored. A finished diff never changes; a shred of either card deletes it, with its items (ripple_forget).
-- readings_a and readings_b: what each side's readings were when it was worked out (diff_readings). A tier run again on a card after its
-- diff was made (Tier 3 runs after publish) changes them; a reader or a request then deletes the stale row and works the pair out again, so
-- a stored reference always names the fact or statement it was made from (S16 review B4).
CREATE TABLE edition_diffs (
  diff_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  volume_node_id     UUID NOT NULL REFERENCES library_nodes(node_id),
  card_a             UUID NOT NULL REFERENCES catalog_cards(card_id),
  card_b             UUID NOT NULL REFERENCES catalog_cards(card_id),
  algo               TEXT NOT NULL DEFAULT 'semantic-diff-1' CHECK (algo ~ '^[a-z][a-z0-9]*(-[a-z0-9]+)*$' AND char_length(algo) <= 40),
  state              TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','DONE','FAILED','TOO_LARGE')),
  diff_sha256        TEXT CHECK (diff_sha256 ~ '^[0-9a-f]{64}$'),
  counts             JSONB CONSTRAINT edition_diffs_counts CHECK (counts IS NULL OR diff_counts_only(counts)),
  coarse             BOOLEAN NOT NULL DEFAULT FALSE,
  ontologies_differ  BOOLEAN NOT NULL DEFAULT FALSE,
  readings_a         TEXT CHECK (readings_a ~ '^[0-9a-f]{64}$'),   -- diff_readings(card_a) when it was worked out
  readings_b         TEXT CHECK (readings_b ~ '^[0-9a-f]{64}$'),
  requested_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  computed_at        TIMESTAMPTZ,
  UNIQUE (card_a, card_b, algo),
  CONSTRAINT edition_diffs_readings CHECK ((state IN ('DONE','TOO_LARGE')) = (readings_a IS NOT NULL AND readings_b IS NOT NULL)),
  CONSTRAINT edition_diffs_two CHECK (card_a <> card_b),
  CONSTRAINT edition_diffs_done CHECK ((state = 'DONE') = (diff_sha256 IS NOT NULL) AND (state = 'DONE') = (counts IS NOT NULL)),
  CONSTRAINT edition_diffs_computed CHECK ((state = 'PENDING') = (computed_at IS NULL)),
  CONSTRAINT edition_diffs_coarse CHECK (state = 'DONE' OR NOT (coarse OR ontologies_differ)));
CREATE INDEX edition_diffs_card_b ON edition_diffs (card_b);      -- a shred finds a card on either side (card_a leads the unique index)
CREATE INDEX edition_diffs_volume ON edition_diffs (volume_node_id);

-- A fingerprint of what the diff reads of a card beyond its passages (which never change): its facts, every field the diff compares, and
-- its Edition and Domain graphs (the facts' own slice left out, as the diff leaves it out) by id, live statement count and newest statement.
-- Equal only while nothing the diff read has been written again; written without the session's date or time zone settings.
CREATE FUNCTION diff_readings(card UUID) RETURNS TEXT LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT encode(sha256(convert_to('facts' || E'\n'
    || COALESCE((SELECT string_agg(concat_ws('|', f.tier, f.ordinal, quote_nullable(f.kind), quote_nullable(f.subject_iri), quote_nullable(f.concept_iri),
                   quote_nullable(f.op), quote_nullable(f.value), quote_nullable(f.value_hi), quote_nullable(to_char(f.value_date, 'YYYY-MM-DD')), quote_nullable(f.unit_ucum),
                   quote_nullable(f.currency), quote_nullable(to_char(f.as_of, 'YYYY-MM-DD')), quote_nullable(f.table_ref), quote_nullable(f.span_ref), quote_nullable(f.extractor)),
                   E'\n' ORDER BY f.tier, f.ordinal) FROM facts f WHERE f.card_id = card), '')
    || E'\ngraphs\n'
    || COALESCE((SELECT string_agg(x.line, E'\n' ORDER BY x.graph_id) FROM (
         SELECT g.graph_id, g.graph_id || '|' || count(q.g) || '|' || COALESCE((extract(epoch FROM max(q.tx_from)) * 1000000)::bigint::text, '-') AS line
           FROM rdf_graphs g LEFT JOIN rdf_quads q ON q.g = g.graph_id AND q.tx_to IS NULL
          WHERE g.card_id = card AND g.dropped_at IS NULL AND g.tier IN ('EDITION','DOMAIN') AND g.iri NOT LIKE 'urn:kg:facts/%'
          GROUP BY g.graph_id) x), ''), 'UTF8')), 'hex')
$$;

-- Both Editions are the diff's own Volume's; what names the pair never changes, and a DONE or TOO_LARGE diff never changes at all. A PENDING
-- or FAILED one is finished (or tried again) by its job.
CREATE FUNCTION edition_diffs_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF (SELECT count(*) FROM catalog_cards c WHERE c.card_id IN (NEW.card_a, NEW.card_b) AND c.volume_node_id = NEW.volume_node_id) <> 2 THEN
      RAISE EXCEPTION 'suci: a diff compares two Editions of its own Volume' USING ERRCODE = 'check_violation';
    END IF;
    IF (SELECT a.version_num FROM catalog_cards a WHERE a.card_id = NEW.card_a) > (SELECT b.version_num FROM catalog_cards b WHERE b.card_id = NEW.card_b) THEN
      RAISE EXCEPTION 'suci: a diff names the earlier Edition first' USING ERRCODE = 'check_violation';
    END IF;
    IF cards_shredded(ARRAY[NEW.card_a, NEW.card_b]) THEN
      RAISE EXCEPTION 'suci: a shredded Edition is never compared' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.diff_id, NEW.volume_node_id, NEW.card_a, NEW.card_b, NEW.algo, NEW.requested_at)
     IS DISTINCT FROM (OLD.diff_id, OLD.volume_node_id, OLD.card_a, OLD.card_b, OLD.algo, OLD.requested_at) THEN
    RAISE EXCEPTION 'suci: a diff''s Editions and algorithm never change' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF OLD.state IN ('DONE','TOO_LARGE') THEN
    RAISE EXCEPTION 'suci: a finished diff never changes' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.state = 'DONE' AND cards_shredded(ARRAY[NEW.card_a, NEW.card_b]) THEN
    RAISE EXCEPTION 'suci: a shredded Edition is never compared' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER edition_diffs_check BEFORE INSERT OR UPDATE ON edition_diffs FOR EACH ROW EXECUTE FUNCTION edition_diffs_check();

-- Whether one side of a diff item is a well-formed reference of its section: TRUE (there, well formed), FALSE (absent: every column null),
-- NULL (malformed). NUMBERS: a fact key, tier and ordinal (the card is the side's: card_a or card_b). TEXT: a passage's ordinal and its
-- chunk_sha256. TRIPLES: a quad's ids, {graph, subject, predicate, object} (rdf_graphs.graph_id and rdf_terms.term_id).
CREATE FUNCTION diff_side(section TEXT, tier SMALLINT, ord INT, sha TEXT, quad BIGINT[]) RETURNS BOOLEAN
  LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT CASE
    WHEN tier IS NULL AND ord IS NULL AND sha IS NULL AND quad IS NULL THEN FALSE
    WHEN section = 'NUMBERS' AND tier IS NOT NULL AND ord IS NOT NULL AND sha IS NULL AND quad IS NULL THEN TRUE
    WHEN section = 'TEXT' AND tier IS NULL AND ord IS NOT NULL AND sha IS NOT NULL AND quad IS NULL THEN TRUE
    WHEN section = 'TRIPLES' AND tier IS NULL AND ord IS NULL AND sha IS NULL AND array_ndims(quad) = 1 AND cardinality(quad) = 4
         AND array_position(quad, NULL) IS NULL THEN TRUE
  END
$$;

-- A diff's items, in the diff's order within each section (numbers first, then triples, then text). References only: a fact key, a quad's
-- term ids, or a passage ordinal with its chunk_sha256, for side a (card_a) and side b (card_b). No text, no value, no label: a column that
-- could hold one does not exist. ADDED has side b only, REMOVED side a only, CHANGED and MOVED both; MOVED is a passage whose hash is equal
-- on both sides outside the aligned sequence. cause EXTRACTOR: the passage's text is the same on both sides and only the extractor moved (the
-- reading changed, not the document); such items are shown apart and start no ripple, and a passage is never one. under: a NUMBERS item
-- stated by a tier S10's precedence does not prefer is listed under the item of the tier it prefers (that item's ordinal).
CREATE TABLE edition_diff_items (
  diff_id    UUID NOT NULL REFERENCES edition_diffs(diff_id) ON DELETE CASCADE,
  section    TEXT NOT NULL CHECK (section IN ('NUMBERS','TRIPLES','TEXT')),
  ordinal    INT NOT NULL CHECK (ordinal >= 0),
  kind       TEXT NOT NULL CHECK (kind IN ('ADDED','REMOVED','CHANGED','MOVED')),
  cause      TEXT NOT NULL DEFAULT 'CONTENT' CHECK (cause IN ('CONTENT','EXTRACTOR')),
  under      INT CHECK (under >= 0),
  a_tier     SMALLINT CHECK (a_tier IN (1, 2, 3)),
  a_ordinal  INT CHECK (a_ordinal >= 0),
  a_sha256   TEXT CHECK (a_sha256 ~ '^[0-9a-f]{64}$'),
  a_quad     BIGINT[],
  b_tier     SMALLINT CHECK (b_tier IN (1, 2, 3)),
  b_ordinal  INT CHECK (b_ordinal >= 0),
  b_sha256   TEXT CHECK (b_sha256 ~ '^[0-9a-f]{64}$'),
  b_quad     BIGINT[],
  PRIMARY KEY (diff_id, section, ordinal),
  CONSTRAINT edition_diff_items_sides CHECK (CASE kind
    WHEN 'ADDED' THEN diff_side(section, a_tier, a_ordinal, a_sha256, a_quad) IS FALSE AND diff_side(section, b_tier, b_ordinal, b_sha256, b_quad) IS TRUE
    WHEN 'REMOVED' THEN diff_side(section, a_tier, a_ordinal, a_sha256, a_quad) IS TRUE AND diff_side(section, b_tier, b_ordinal, b_sha256, b_quad) IS FALSE
    ELSE diff_side(section, a_tier, a_ordinal, a_sha256, a_quad) IS TRUE AND diff_side(section, b_tier, b_ordinal, b_sha256, b_quad) IS TRUE END),
  CONSTRAINT edition_diff_items_moved CHECK (kind <> 'MOVED' OR (section = 'TEXT' AND a_sha256 = b_sha256)),
  CONSTRAINT edition_diff_items_text CHECK (section <> 'TEXT' OR kind <> 'CHANGED' OR a_sha256 <> b_sha256),
  CONSTRAINT edition_diff_items_cause CHECK (cause = 'CONTENT' OR section <> 'TEXT'),
  CONSTRAINT edition_diff_items_under CHECK (under IS NULL OR (section = 'NUMBERS' AND under <> ordinal)));
-- written once with the diff; gone only with it
CREATE TRIGGER edition_diff_items_never_change BEFORE UPDATE ON edition_diff_items FOR EACH ROW EXECUTE FUNCTION refuse_change();

-- Who owns a document (owner decision 2): a Volume may name one owner, a person or a group, set at once by a curator at the Volume and
-- audited (volume.owner.set, under change_id: no maker-checker, since owning grants nothing; an owner still needs a read of the document to
-- see a task about it). With no owner, a Volume's tasks belong to whoever holds content.curate there. Bitemporal and close-only: removing the
-- owner closes the row. Who sees a task is worked out at read time from these rows and the reader's scope now, so a change takes effect at once.
CREATE TABLE volume_owners (
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  principal_id  TEXT REFERENCES principals(principal_id),
  group_id      TEXT REFERENCES principals(principal_id),
  set_by        TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID NOT NULL,                       -- the id of the volume.owner.set audit line; no admin_changes row (no maker-checker)
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  PRIMARY KEY (node_id, tx_from),
  CONSTRAINT volume_owners_one CHECK (num_nonnulls(principal_id, group_id) = 1),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX volume_owners_current ON volume_owners (node_id) WHERE tx_to IS NULL;
CREATE INDEX volume_owners_principal ON volume_owners (principal_id) WHERE tx_to IS NULL AND principal_id IS NOT NULL;
CREATE INDEX volume_owners_group ON volume_owners (group_id) WHERE tx_to IS NULL AND group_id IS NOT NULL;
CREATE FUNCTION volume_owners_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  -- S17: naming an owner can put the Volume's Editions under a custodian hold (card_holds), so it takes the hold lock exclusively, as a
  -- new matter scope does: it waits for a destruction already past card_held, and every later one sees it
  PERFORM pg_advisory_xact_lock(hashtextextended('suci-legal-holds', 0));
  IF NOT EXISTS (SELECT 1 FROM library_nodes n WHERE n.node_id = NEW.node_id AND n.node_type = 'VOLUME') THEN
    RAISE EXCEPTION 'suci: only a Volume names an owner' USING ERRCODE = 'check_violation';
  END IF;
  IF (NEW.principal_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.principal_id AND p.kind = 'USER'))
     OR (NEW.group_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.group_id AND p.kind = 'GROUP')) THEN
    RAISE EXCEPTION 'suci: an owner is a person or a group' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER volume_owners_check BEFORE INSERT ON volume_owners FOR EACH ROW EXECUTE FUNCTION volume_owners_check();
CREATE TRIGGER volume_owners_close_only BEFORE UPDATE OR DELETE ON volume_owners FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER volume_owners_no_truncate BEFORE TRUNCATE ON volume_owners FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- One ripple run for each published Edition that has a previous one (unique on card_id: a run is idempotent, and a job killed halfway runs it
-- again), found by following publication_log at log_position. diff_id: the diff from the previous Edition to this one (null until it is
-- made, and again after a shred deletes it). withheld: how many dependents' edges a read boundary kept from becoming tasks, which are never
-- stored; read only by ripple.oversee, never in an audit line or on the publisher's page. truncated: the run stopped at 5,000 counted edges.
-- A DONE run never changes, except that a shred takes its diff away.
CREATE TABLE ripple_runs (
  run_id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id           UUID NOT NULL UNIQUE REFERENCES catalog_cards(card_id),
  previous_card_id  UUID NOT NULL REFERENCES catalog_cards(card_id),
  diff_id           UUID REFERENCES edition_diffs(diff_id) ON DELETE SET NULL,
  log_position      BIGINT NOT NULL CHECK (log_position > 0),
  state             TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','RUNNING','DONE','FAILED')),
  truncated         BOOLEAN NOT NULL DEFAULT FALSE,
  withheld          INT NOT NULL DEFAULT 0 CHECK (withheld >= 0),
  started_at        TIMESTAMPTZ,
  finished_at       TIMESTAMPTZ,
  CONSTRAINT ripple_runs_two CHECK (card_id <> previous_card_id),
  CONSTRAINT ripple_runs_started CHECK ((state = 'PENDING') = (started_at IS NULL)),
  CONSTRAINT ripple_runs_finished CHECK ((state IN ('DONE','FAILED')) = (finished_at IS NOT NULL)),
  CONSTRAINT ripple_runs_counted CHECK (state = 'DONE' OR (withheld = 0 AND NOT truncated)));
CREATE INDEX ripple_runs_previous ON ripple_runs (previous_card_id);    -- for a shred
CREATE INDEX ripple_runs_diff ON ripple_runs (diff_id) WHERE diff_id IS NOT NULL;
CREATE FUNCTION ripple_runs_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'INSERT' AND NOT EXISTS (SELECT 1 FROM catalog_cards n JOIN catalog_cards p ON p.volume_node_id = n.volume_node_id
                                       AND p.version_num < n.version_num WHERE n.card_id = NEW.card_id AND p.card_id = NEW.previous_card_id) THEN
    RAISE EXCEPTION 'suci: a ripple runs from an earlier Edition of the same Volume' USING ERRCODE = 'check_violation';
  END IF;
  IF TG_OP = 'UPDATE' THEN
    IF (NEW.run_id, NEW.card_id, NEW.previous_card_id, NEW.log_position) IS DISTINCT FROM (OLD.run_id, OLD.card_id, OLD.previous_card_id, OLD.log_position) THEN
      RAISE EXCEPTION 'suci: a ripple run''s Editions never change' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.state = 'DONE' AND ((to_jsonb(NEW) - 'diff_id') <> (to_jsonb(OLD) - 'diff_id') OR NEW.diff_id IS NOT NULL AND NEW.diff_id IS DISTINCT FROM OLD.diff_id) THEN
      RAISE EXCEPTION 'suci: a finished ripple run never changes' USING ERRCODE = 'insufficient_privilege';
    END IF;
  END IF;
  IF NEW.diff_id IS NOT NULL AND (TG_OP = 'INSERT' OR NEW.diff_id IS DISTINCT FROM OLD.diff_id)
     AND NOT EXISTS (SELECT 1 FROM edition_diffs d WHERE d.diff_id = NEW.diff_id AND d.card_a = NEW.previous_card_id AND d.card_b = NEW.card_id) THEN
    RAISE EXCEPTION 'suci: a ripple''s diff is from its previous Edition to its own' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER ripple_runs_check BEFORE INSERT OR UPDATE ON ripple_runs FOR EACH ROW EXECUTE FUNCTION ripple_runs_check();
CREATE TRIGGER ripple_runs_never_deleted BEFORE DELETE ON ripple_runs FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER ripple_runs_no_truncate BEFORE TRUNCATE ON ripple_runs FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Tasks: work about one document (node_id, a Volume), for its owner (assignee_principal or assignee_group, from volume_owners) or, with no
-- owner, for whoever holds a permission there (by_permission: content.curate). General, so S17's workflow adds kinds, not a table; S16 owns
-- the ripple kinds: ripple.quote (the document quotes a fact the source changed or removed), ripple.citation (its graph cites the source, or an
-- entity the new Edition no longer states), ripple.pin (a Shelf, shelf_id, pins the source's previous Edition; node_id is the pinned Volume).
-- A pin task has no assignee: it is for the Shelf's editors, worked out at read time through shelf_id (no fan-out rows). A ripple task names
-- its run, the source Volume and Edition (source_card, the run's card), the dependent Edition its references are in (dependent_card; for a pin,
-- the pinned Edition), and in detail the references behind it (diff items, the dependent's fact keys or quads): refs_only, never text. One open task per document, source Volume, kind and Shelf: a later
-- ripple replaces its references. Who may see a task is decided at read time, from the reader's scope now (ruling 5), and its text is made
-- then from the references. DONE and DISMISSED take one sentence of note from the person closing it (closed_why PERSON), sealed: note_enc is
-- AES-256-GCM under the task's own data key, bound to task_id, and key_enc that key wrapped by a key ring's master key. A shred of the source
-- card, of either card of its run, or of the dependent Edition empties detail and the note and dismisses an open task (closed_why SHREDDED);
-- the row stays. A task whose subject ended with no person (a DSAR case ran out) is DISMISSED by nobody with no note (closed_why EXPIRED).
-- Sprint 17 adds its kinds, each about a subject_id (never a ripple's columns): review.step (a workflow run, workflow_runs.run_id),
-- disposition.review (a disposition item), dsar.review (a DSAR case), each also about one Edition (card_id) and its Volume (node_id);
-- hold.notice (a legal matter, to a custodian), breakglass.review (a break-glass grant) and crossing.review (a wall crossing), about no
-- document (node_id null). One open task per kind, subject, Edition and assignee. due_at is when it is due (null: cut line 1). A shred of the
-- Edition empties an S17 task as it empties a ripple task (records_forget).
CREATE TABLE tasks (
  task_id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  kind                TEXT NOT NULL CONSTRAINT tasks_kind CHECK (kind IN ('ripple.quote','ripple.citation','ripple.pin',
                        'review.step','disposition.review','dsar.review','hold.notice','breakglass.review','crossing.review')),
  node_id             UUID REFERENCES library_nodes(node_id),
  source_volume       UUID REFERENCES library_nodes(node_id),
  shelf_id            UUID REFERENCES shelves(shelf_id),
  assignee_principal  TEXT REFERENCES principals(principal_id),
  assignee_group      TEXT REFERENCES principals(principal_id),
  by_permission       TEXT REFERENCES permissions(permission),
  state               TEXT NOT NULL DEFAULT 'OPEN' CHECK (state IN ('OPEN','DONE','DISMISSED')),
  source_run          UUID REFERENCES ripple_runs(run_id),
  source_card         UUID REFERENCES catalog_cards(card_id),
  dependent_card      UUID REFERENCES catalog_cards(card_id),
  detail              JSONB CONSTRAINT tasks_detail CHECK (detail IS NULL OR (jsonb_typeof(detail) = 'object' AND refs_only(detail))),
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  replaced_at         TIMESTAMPTZ,                     -- when a later ripple last replaced its references
  closed_by           TEXT REFERENCES principals(principal_id),
  closed_at           TIMESTAMPTZ,
  closed_why          TEXT CHECK (closed_why IN ('PERSON','SHREDDED','EXPIRED')),   -- S17: EXPIRED, its subject ended with no person (a case ran out)
  note_enc            BYTEA,
  key_enc             BYTEA,
  shredded_at         TIMESTAMPTZ,
  subject_id          UUID,                            -- S17: the run, item, case, matter, grant or crossing (by kind; no foreign key across kinds)
  card_id             UUID REFERENCES catalog_cards(card_id),   -- S17: the Edition a review.step, disposition.review or dsar.review is about
  due_at              TIMESTAMPTZ,                     -- S17: when it is due; null while due dates are cut (cut line 1)
  CONSTRAINT tasks_subject CHECK ((kind LIKE 'ripple.%') = (subject_id IS NULL)),
  CONSTRAINT tasks_records CHECK (kind LIKE 'ripple.%' OR (source_volume IS NULL AND source_run IS NULL AND source_card IS NULL
                                  AND dependent_card IS NULL AND shelf_id IS NULL)),
  CONSTRAINT tasks_document CHECK ((kind IN ('hold.notice','breakglass.review','crossing.review')) = (node_id IS NULL)),
  CONSTRAINT tasks_card CHECK ((kind IN ('review.step','disposition.review','dsar.review')) = (card_id IS NOT NULL)),
  CONSTRAINT tasks_assignee CHECK ((kind = 'ripple.pin' AND num_nonnulls(assignee_principal, assignee_group, by_permission) = 0)
                                   OR (kind <> 'ripple.pin' AND num_nonnulls(assignee_principal, assignee_group, by_permission) = 1)),
  CONSTRAINT tasks_ripple CHECK (kind NOT LIKE 'ripple.%' OR (source_volume IS NOT NULL AND source_run IS NOT NULL AND source_card IS NOT NULL
                                 AND dependent_card IS NOT NULL AND (detail IS NOT NULL OR shredded_at IS NOT NULL))),
  CONSTRAINT tasks_pin CHECK ((kind = 'ripple.pin') = (shelf_id IS NOT NULL)),
  CONSTRAINT tasks_open CHECK ((state = 'OPEN') = (closed_at IS NULL) AND (closed_at IS NULL) = (closed_why IS NULL)),
  CONSTRAINT tasks_closed_by CHECK ((closed_why IS NOT DISTINCT FROM 'PERSON') = (closed_by IS NOT NULL)),
  CONSTRAINT tasks_sealed CHECK ((note_enc IS NULL) = (key_enc IS NULL) AND (note_enc IS NULL OR closed_why = 'PERSON')),
  CONSTRAINT tasks_note CHECK (closed_why IS DISTINCT FROM 'PERSON' OR note_enc IS NOT NULL OR shredded_at IS NOT NULL),
  CONSTRAINT tasks_shredded CHECK (shredded_at IS NULL OR (detail IS NULL AND note_enc IS NULL AND key_enc IS NULL)),
  CONSTRAINT tasks_shred_close CHECK (closed_why IS DISTINCT FROM 'SHREDDED' OR (shredded_at IS NOT NULL AND state = 'DISMISSED')),
  -- S17 (S17 review, privacy ruling 2): a task the system closes because its subject ended (a DSAR case ran out) is DISMISSED, by nobody, with no note
  CONSTRAINT tasks_expired CHECK (closed_why IS DISTINCT FROM 'EXPIRED' OR state = 'DISMISSED'));
CREATE UNIQUE INDEX tasks_one_open ON tasks (node_id, source_volume, kind, shelf_id) NULLS NOT DISTINCT WHERE state = 'OPEN' AND kind LIKE 'ripple.%';
CREATE UNIQUE INDEX tasks_one_open_subject ON tasks (kind, subject_id, card_id, assignee_principal, assignee_group, by_permission) NULLS NOT DISTINCT
  WHERE state = 'OPEN' AND kind NOT LIKE 'ripple.%';
CREATE INDEX tasks_card ON tasks (card_id) WHERE card_id IS NOT NULL;                                   -- for a shred (S17)
CREATE INDEX tasks_principal ON tasks (assignee_principal, state, created_at) WHERE assignee_principal IS NOT NULL;
CREATE INDEX tasks_group ON tasks (assignee_group, state, created_at) WHERE assignee_group IS NOT NULL;
CREATE INDEX tasks_node ON tasks (node_id, state);
CREATE INDEX tasks_source_volume ON tasks (source_volume, state) WHERE source_volume IS NOT NULL;   -- the Edition page's affected documents
CREATE INDEX tasks_source_card ON tasks (source_card) WHERE source_card IS NOT NULL;                -- for a shred
CREATE INDEX tasks_source_run ON tasks (source_run) WHERE source_run IS NOT NULL;
CREATE INDEX tasks_dependent_card ON tasks (dependent_card) WHERE dependent_card IS NOT NULL;          -- for a shred
CREATE INDEX tasks_shelf ON tasks (shelf_id, state) WHERE shelf_id IS NOT NULL;                       -- a pin task, read through its Shelf

-- What may change of a task. Never deleted. What it is about (its document, kind, source Volume, Shelf, creation) never changes. An open task
-- may have its references and assignee replaced by a later ripple, be closed once, or be emptied by a shred. A closed task never changes
-- again, except that a shred empties its detail and note. A task's assignee is a person or a group, never an agent (an agent owns no task).
-- A ripple task's source card is its run's card. References are never written about a shredded Edition (cards_shredded, S16 review L1): a
-- job that read one before its shred cannot write after ripple_forget has run.
CREATE FUNCTION tasks_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE
  emptied CONSTANT TEXT[] := ARRAY['detail','note_enc','key_enc','shredded_at'];
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: tasks are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'UPDATE' THEN
    IF (NEW.task_id, NEW.kind, NEW.node_id, NEW.source_volume, NEW.shelf_id, NEW.created_at, NEW.subject_id, NEW.card_id)
       IS DISTINCT FROM (OLD.task_id, OLD.kind, OLD.node_id, OLD.source_volume, OLD.shelf_id, OLD.created_at, OLD.subject_id, OLD.card_id) THEN
      RAISE EXCEPTION 'suci: what a task is about never changes' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.shredded_at IS NOT NULL AND NEW.shredded_at IS DISTINCT FROM OLD.shredded_at THEN
      RAISE EXCEPTION 'suci: a task is emptied by a shred once' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF OLD.state <> 'OPEN' THEN
      IF (to_jsonb(NEW) - emptied) <> (to_jsonb(OLD) - emptied)
         OR (NEW.detail IS NOT NULL AND NEW.detail IS DISTINCT FROM OLD.detail)
         OR (NEW.note_enc IS NOT NULL AND NEW.note_enc IS DISTINCT FROM OLD.note_enc)
         OR (NEW.key_enc IS NOT NULL AND NEW.key_enc IS DISTINCT FROM OLD.key_enc) THEN
        RAISE EXCEPTION 'suci: a closed task never changes; only a shred empties it' USING ERRCODE = 'insufficient_privilege';
      END IF;
      RETURN NEW;
    END IF;
  ELSIF NEW.node_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM library_nodes n WHERE n.node_id = NEW.node_id AND n.node_type = 'VOLUME') THEN
    RAISE EXCEPTION 'suci: a task is about a document' USING ERRCODE = 'check_violation';
  ELSIF NEW.card_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM catalog_cards cc WHERE cc.card_id = NEW.card_id AND cc.volume_node_id = NEW.node_id) THEN
    RAISE EXCEPTION 'suci: a task''s Edition is of its document' USING ERRCODE = 'check_violation';
  END IF;
  IF (NEW.assignee_principal IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.assignee_principal AND p.kind = 'USER'))
     OR (NEW.assignee_group IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.assignee_group AND p.kind = 'GROUP')) THEN
    RAISE EXCEPTION 'suci: a task belongs to a person or a group' USING ERRCODE = 'check_violation';
  END IF;
  IF TG_OP = 'INSERT' OR (NEW.source_run, NEW.source_card, NEW.dependent_card, NEW.detail)
                          IS DISTINCT FROM (OLD.source_run, OLD.source_card, OLD.dependent_card, OLD.detail) THEN
    IF NEW.source_run IS NOT NULL AND NOT EXISTS (SELECT 1 FROM ripple_runs r WHERE r.run_id = NEW.source_run AND r.card_id = NEW.source_card) THEN
      RAISE EXCEPTION 'suci: a ripple task''s source is its run''s Edition' USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.detail IS NOT NULL AND cards_shredded(ARRAY(SELECT x FROM unnest(ARRAY[NEW.source_card, NEW.dependent_card, NEW.card_id,
                                    (SELECT r.previous_card_id FROM ripple_runs r WHERE r.run_id = NEW.source_run)]) x WHERE x IS NOT NULL)) THEN
      RAISE EXCEPTION 'suci: a task never refers to a shredded Edition' USING ERRCODE = 'insufficient_privilege';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER tasks_check BEFORE INSERT OR UPDATE OR DELETE ON tasks FOR EACH ROW EXECUTE FUNCTION tasks_check();
CREATE TRIGGER tasks_no_truncate BEFORE TRUNCATE ON tasks FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Stale-answer notices (owner decision 4): one row per Librarian answer that used a passage of a run's previous Edition whose chunk_sha256 the
-- new Edition no longer has. Ids only. When the asker opens /tasks each notice is checked as S14 checks an old answer (every used passage
-- against the asker's scope now); a notice that fails is not shown, and nothing says it exists. NEW goes to SEEN once; a shred deletes it.
CREATE TABLE answer_notices (
  answer_id   UUID NOT NULL REFERENCES librarian_answers(answer_id),
  run_id      UUID NOT NULL REFERENCES ripple_runs(run_id),
  state       TEXT NOT NULL DEFAULT 'NEW' CHECK (state IN ('NEW','SEEN')),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  seen_at     TIMESTAMPTZ,
  PRIMARY KEY (answer_id, run_id),
  CONSTRAINT answer_notices_seen CHECK ((state = 'SEEN') = (seen_at IS NOT NULL)));
CREATE INDEX answer_notices_run ON answer_notices (run_id);
CREATE FUNCTION answer_notices_only_seen() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF OLD.state <> 'NEW' OR NEW.state <> 'SEEN' OR (to_jsonb(NEW) - 'state' - 'seen_at') <> (to_jsonb(OLD) - 'state' - 'seen_at') THEN
    RAISE EXCEPTION 'suci: a notice is only ever seen, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER answer_notices_only_seen BEFORE UPDATE ON answer_notices FOR EACH ROW EXECUTE FUNCTION answer_notices_only_seen();
-- Nothing is written about a shredded Edition (as edition_diffs_check and tasks_check): a ripple job that read a run's Editions before a shred
-- cannot write a notice for that run after ripple_forget has run. cards_shredded holds the cards' key rows FOR SHARE, so a shred waits for the
-- writer or the writer sees it.
CREATE FUNCTION answer_notices_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF cards_shredded(ARRAY(SELECT x FROM ripple_runs r CROSS JOIN LATERAL unnest(ARRAY[r.card_id, r.previous_card_id]) x WHERE r.run_id = NEW.run_id)) THEN
    RAISE EXCEPTION 'suci: a notice never refers to a shredded Edition' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER answer_notices_check BEFORE INSERT ON answer_notices FOR EACH ROW EXECUTE FUNCTION answer_notices_check();

-- Asks the shred-vacuum work (PgShredVacuum) to vacuum one of the tables a shred empties here, once per table and transaction, when anything
-- changed: the old row versions still hold the hashes and the sealed notes until a vacuum.
CREATE FUNCTION shred_vacuum_ask(tbl TEXT, changed INT) RETURNS VOID LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE mark TEXT := 'suci.vacuum_' || tbl;
BEGIN
  IF tbl NOT IN ('tasks','answer_notices','edition_diffs','edition_diff_items','dsar_hits','disposition_items','workflow_runs',
                 'librarian_answer_passages') THEN
    RAISE EXCEPTION 'suci: % is not vacuumed for a shred', tbl USING ERRCODE = 'invalid_parameter_value';
  END IF;
  IF changed > 0 AND current_setting(mark, true) IS DISTINCT FROM pg_current_xact_id()::text THEN
    INSERT INTO work_queue (kind, partition_key, payload) VALUES ('shred-vacuum', tbl, jsonb_build_object('table', tbl, 'xid', pg_current_xact_id()::text));
    PERFORM set_config(mark, pg_current_xact_id()::text, true);
  END IF;
END $$;

-- The shred rule (S16 §0): for these cards, deletes every diff either is in (its items with it; a run keeps its ids and loses its diff), the
-- notices of every run from or to them, and empties the detail and note of every task whose source card, either card of whose run, or whose
-- dependent Edition is one of them (chunk_sha256 of shredded text is a fingerprint of it, a term id is a hash of its term, and a task's
-- references point into the diff and the dependent Edition); an open one is dismissed, with one
-- sentence made at read time from closed_why. Returns how many rows it changed. Called by PgEditionKeys.eraseDerived, in the shred's own
-- transaction.
CREATE FUNCTION ripple_forget(cards UUID[]) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n INT; total INT := 0;
BEGIN
  DELETE FROM answer_notices x USING ripple_runs r
   WHERE x.run_id = r.run_id AND (r.card_id = ANY (cards) OR r.previous_card_id = ANY (cards));
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('answer_notices', n);
  UPDATE tasks t SET detail = NULL, note_enc = NULL, key_enc = NULL, shredded_at = now(),
         state = CASE WHEN t.state = 'OPEN' THEN 'DISMISSED' ELSE t.state END,
         closed_at = coalesce(t.closed_at, now()), closed_why = coalesce(t.closed_why, 'SHREDDED')
   WHERE t.shredded_at IS NULL
     AND (t.source_card = ANY (cards) OR t.dependent_card = ANY (cards)
          OR t.source_run IN (SELECT r.run_id FROM ripple_runs r WHERE r.card_id = ANY (cards) OR r.previous_card_id = ANY (cards)));
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('tasks', n);
  DELETE FROM edition_diffs d WHERE d.card_a = ANY (cards) OR d.card_b = ANY (cards);
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('edition_diffs', n);
  PERFORM shred_vacuum_ask('edition_diff_items', n);
  RETURN total;
END $$;

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Records, privacy and barriers (Sprint 17, F-RM-01..03, F-PRIV-01/02, F-WF-01, F-SEC-04, F-SEC-09): information walls and their crossings,
-- break-glass, legal holds, retention and disposition, certificates of destruction, DSAR cases and erasure, review workflows. The rule for
-- all of it: a wall only takes away; a hold only keeps; and the two doors that add (a crossing, break-glass) are timed grants with a sealed
-- reason, a second person, an end and a review. What tightens applies at once (audited); what loosens carries an approved admin_changes row.
-- Sealed columns (*_enc) are AES-256-GCM under the row's own data key, bound to the row's id, and key_enc is that key wrapped by a key ring's
-- master key, as tasks.note_enc is. No table here holds a title, passage text or a hash of content.

-- The identities of a principal at a point: itself and every group it is in then, through nested groups (16 levels, as PgAccessControl).
CREATE FUNCTION identities_at(p TEXT, at TIMESTAMPTZ, known TIMESTAMPTZ) RETURNS SETOF TEXT LANGUAGE sql STABLE SET search_path = suci AS $$
  WITH RECURSIVE ids(id, depth) AS (
    SELECT p, 0
    UNION
    SELECT gm.group_id, ids.depth + 1 FROM group_members gm JOIN ids ON gm.member_id = ids.id
     WHERE gm.valid_from <= at AND (gm.valid_to IS NULL OR gm.valid_to > at) AND gm.tx_from <= known AND (gm.tx_to IS NULL OR gm.tx_to > known)
       AND ids.depth < 16)
  SELECT DISTINCT id FROM ids
$$;

-- Whether a change is approved (APPROVED or APPLIED, decided by a second person) and of one of the kinds named (L3 of the S17 review).
CREATE FUNCTION change_is(change UUID, kinds TEXT[]) RETURNS BOOLEAN LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT EXISTS (SELECT 1 FROM admin_changes c WHERE c.change_id = change AND c.kind = ANY (kinds) AND c.state IN ('APPROVED','APPLIED')
                    AND c.decided_by IS NOT NULL)
$$;
-- A row that carries a change_id carries an approved change of the kinds its trigger names (TG_ARGV), checked when the change is written.
CREATE FUNCTION records_change_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE ch UUID := (to_jsonb(NEW) ->> 'change_id')::uuid;
BEGIN
  IF ch IS NOT NULL AND (TG_OP = 'INSERT' OR ch IS DISTINCT FROM (to_jsonb(OLD) ->> 'change_id')::uuid) AND NOT change_is(ch, TG_ARGV) THEN
    RAISE EXCEPTION 'suci: % carries an approved change of kind %', TG_TABLE_NAME, array_to_string(TG_ARGV, ' or ') USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;

-- An information wall (F-SEC-04, ruling 1): a set of nodes (wall_nodes) and the people and groups inside it (wall_insiders). While a wall is
-- OPEN, everyone else is denied every node inside it, whatever role or grant they hold, administrators, curators and system-admin included:
-- the wall is taken out of the reader's allowed set where scope is worked out (walled_paths, then CardScope.walledOff), once, so every door
-- obeys it and a walled node answers as a missing one. wall.manage manages a wall without being inside it. Two desks apart are two walls.
-- The identity is fixed (append-only); the state is bitemporal in wall_states. A code names it, never what it guards.
CREATE TABLE walls (
  wall_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  code          TEXT UNIQUE NOT NULL CHECK (code ~ '^[A-Z0-9][A-Z0-9._-]{0,39}$'),
  created_by    TEXT NOT NULL REFERENCES principals(principal_id),
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now());
CREATE TRIGGER walls_append_only BEFORE UPDATE OR DELETE ON walls FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER walls_no_truncate BEFORE TRUNCATE ON walls FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- A wall's state, closed in transaction time only: a change of state closes the current row (tx_to) and writes the new state as the
-- current row; the past stays answerable as it was known. A wall opens at once with no insiders (ruling 8), so an OPEN row carries no
-- change; closing loosens, so a CLOSED row carries the approved wall.close change (records_change_check).
CREATE TABLE wall_states (
  wall_id       UUID NOT NULL REFERENCES walls(wall_id),
  state         TEXT NOT NULL CHECK (state IN ('OPEN','CLOSED')),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID REFERENCES admin_changes(change_id),
  -- S17 review ruling 3: why the wall was opened, sealed under a data key wrapped by a key ring (key_enc: the ring's id, length-prefixed,
  -- then the wrapped key, as a task's note). Kept on the OPEN row when a reason was given; never in the clear.
  reason_enc    BYTEA,
  key_enc       BYTEA,
  PRIMARY KEY (wall_id, tx_from),
  CONSTRAINT wall_states_close CHECK ((state = 'CLOSED') = (change_id IS NOT NULL)),
  CONSTRAINT wall_states_reason CHECK ((reason_enc IS NULL) = (key_enc IS NULL) AND (reason_enc IS NULL OR state = 'OPEN')),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX wall_states_current ON wall_states (wall_id) WHERE tx_to IS NULL;
CREATE TRIGGER wall_states_close_only BEFORE UPDATE OR DELETE ON wall_states FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER wall_states_no_truncate BEFORE TRUNCATE ON wall_states FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- The nodes a wall protects (each with its subtree), bitemporal and close-only. Adding a node tightens and applies at once, with no change; a
-- removal loosens: it closes the current row and writes a successor with valid_to that carries the approved wall.node.remove change. The
-- current index leaves such successors out, so the node can be added back at once.
CREATE TABLE wall_nodes (
  wall_id       UUID NOT NULL REFERENCES walls(wall_id),
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID REFERENCES admin_changes(change_id),
  PRIMARY KEY (wall_id, node_id, tx_from),
  CONSTRAINT wall_nodes_change CHECK ((valid_to IS NULL) = (change_id IS NULL)),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX wall_nodes_current ON wall_nodes (wall_id, node_id) WHERE tx_to IS NULL AND valid_to IS NULL;
CREATE INDEX wall_nodes_node ON wall_nodes (node_id) WHERE tx_to IS NULL;
CREATE TRIGGER wall_nodes_close_only BEFORE UPDATE OR DELETE ON wall_nodes FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER wall_nodes_no_truncate BEFORE TRUNCATE ON wall_nodes FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Who is inside a wall: a person (principal_id, a USER) or a group (group_id), bitemporal and close-only. Adding an insider loosens: an open
-- row carries the approved wall.insider.add change (or the wall.open change that named the first insiders); removing one tightens and
-- applies at once: the row is closed and its successor, with valid_to, carries no change. Who is inside is itself a secret: read only with wall.manage
-- or audit.read, and an insider is not told who else is. An agent is never named: it is inside only when every person behind it is.
CREATE TABLE wall_insiders (
  insider_row   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  wall_id       UUID NOT NULL REFERENCES walls(wall_id),
  principal_id  TEXT REFERENCES principals(principal_id),
  group_id      TEXT REFERENCES principals(principal_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID REFERENCES admin_changes(change_id),
  CONSTRAINT wall_insiders_one CHECK (num_nonnulls(principal_id, group_id) = 1),
  CONSTRAINT wall_insiders_change CHECK ((valid_to IS NULL) = (change_id IS NOT NULL)),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX wall_insiders_current ON wall_insiders (wall_id, principal_id, group_id) NULLS NOT DISTINCT WHERE tx_to IS NULL AND valid_to IS NULL;
CREATE FUNCTION wall_insiders_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF (NEW.principal_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.principal_id AND p.kind = 'USER'))
     OR (NEW.group_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.group_id AND p.kind = 'GROUP')) THEN
    RAISE EXCEPTION 'suci: an insider is a person or a group' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER wall_insiders_check BEFORE INSERT ON wall_insiders FOR EACH ROW EXECUTE FUNCTION wall_insiders_check();
CREATE TRIGGER wall_insiders_close_only BEFORE UPDATE OR DELETE ON wall_insiders FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER wall_insiders_no_truncate BEFORE TRUNCATE ON wall_insiders FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- A crossing (owner decision 3): one wall lifted for one person, from valid_from until expires_at (at most 90 days: the setting's ceiling is
-- never over it), counted only while live, read in the scope query: no sweep ends it. It grants nothing (the person still needs an ordinary
-- grant to read). Proposed by the person or their manager, approved by wall.cross.approve, never the person (the change's subject is the
-- person, so admin_changes refuses them as its approver); its reason is sealed. Ending it early tightens: at once, audited. When it ends a
-- crossing.review task goes to a reviewer who is neither the person nor the approver; the outcome takes one sealed sentence. An agent gets none.
CREATE TABLE wall_crossings (
  crossing_id   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  wall_id       UUID NOT NULL REFERENCES walls(wall_id),
  principal_id  TEXT NOT NULL REFERENCES principals(principal_id),
  reason_enc    BYTEA NOT NULL,
  key_enc       BYTEA NOT NULL,
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at    TIMESTAMPTZ NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  change_id     UUID NOT NULL REFERENCES admin_changes(change_id),
  ended_at      TIMESTAMPTZ,
  ended_by      TEXT REFERENCES principals(principal_id),
  reviewed_by   TEXT REFERENCES principals(principal_id),
  reviewed_at   TIMESTAMPTZ,
  outcome       TEXT CHECK (outcome IN ('JUSTIFIED','NOT_JUSTIFIED')),
  note_enc      BYTEA,
  CONSTRAINT wall_crossings_window CHECK (expires_at > valid_from AND expires_at <= valid_from + interval '90 days'),
  CONSTRAINT wall_crossings_ended CHECK ((ended_at IS NULL) = (ended_by IS NULL) AND (ended_at IS NULL OR ended_at < expires_at)),
  CONSTRAINT wall_crossings_review CHECK ((reviewed_at IS NULL) = (reviewed_by IS NULL) AND (reviewed_at IS NULL) = (outcome IS NULL)
                                          AND (reviewed_at IS NULL) = (note_enc IS NULL)));
CREATE UNIQUE INDEX wall_crossings_change ON wall_crossings (change_id);   -- one approval opens one crossing
CREATE INDEX wall_crossings_live ON wall_crossings (wall_id, principal_id, expires_at);
CREATE INDEX wall_crossings_unreviewed ON wall_crossings (expires_at) WHERE reviewed_at IS NULL;

-- Break-glass (F-SEC-09, owner decision 4, ruling 2): a row the scope query reads as an ALLOW of READ at one node while
-- opened_at <= t < expires_at and it is not closed. Reads then go through the doors that exist; there is no administrator read path. It does
-- not cross a wall (walls are taken out after it is added), lift a hold, open a shredded Edition, reach the Hold Shelf or give WRITE. Asked
-- for by a person (breakglass.request, never an agent) with a sealed reason; APPROVED: opened by breakglass.open, approved by
-- breakglass.approve, never the requester; EMERGENCY (off unless suci.break-glass.emergency): opens at once, every compliance officer gets a
-- task in the same transaction, and a second emergency grant is refused while one is unreviewed. At most 24 hours. When it ends a
-- breakglass.review task goes to a reviewer who is neither the requester nor the approver; JUSTIFIED or NOT_JUSTIFIED with one sealed sentence.
CREATE TABLE break_glass_grants (
  grant_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  principal_id  TEXT NOT NULL REFERENCES principals(principal_id),
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  reason_enc    BYTEA NOT NULL,
  key_enc       BYTEA NOT NULL,
  mode          TEXT NOT NULL CHECK (mode IN ('APPROVED','EMERGENCY')),
  opened_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at    TIMESTAMPTZ NOT NULL,
  closed_at     TIMESTAMPTZ,
  closed_by     TEXT REFERENCES principals(principal_id),
  change_id     UUID REFERENCES admin_changes(change_id),
  reviewed_by   TEXT REFERENCES principals(principal_id),
  reviewed_at   TIMESTAMPTZ,
  outcome       TEXT CHECK (outcome IN ('JUSTIFIED','NOT_JUSTIFIED')),
  note_enc      BYTEA,
  CONSTRAINT break_glass_grants_approved CHECK ((mode = 'APPROVED') = (change_id IS NOT NULL)),
  CONSTRAINT break_glass_grants_window CHECK (expires_at > opened_at AND expires_at <= opened_at + interval '24 hours'),
  CONSTRAINT break_glass_grants_closed CHECK ((closed_at IS NULL) = (closed_by IS NULL) AND (closed_at IS NULL OR closed_at < expires_at)),
  CONSTRAINT break_glass_grants_review CHECK ((reviewed_at IS NULL) = (reviewed_by IS NULL) AND (reviewed_at IS NULL) = (outcome IS NULL)
                                              AND (reviewed_at IS NULL) = (note_enc IS NULL)));
CREATE UNIQUE INDEX break_glass_grants_change ON break_glass_grants (change_id) WHERE change_id IS NOT NULL;   -- one approval, one grant
CREATE INDEX break_glass_grants_live ON break_glass_grants (principal_id, expires_at);
CREATE INDEX break_glass_grants_unreviewed ON break_glass_grants (expires_at) WHERE reviewed_at IS NULL;

-- What may change of a crossing or a grant: it is ended early once (tightening), and reviewed once after it ended, by someone who is neither
-- its person nor its approver (same_person: an agent and its sponsor are one). Its person, place, reason and window never change; never
-- deleted. A crossing's or an approved grant's change is of its own kind and names the person as its subject. A crossing and a grant are
-- for people only.
CREATE FUNCTION barrier_grants_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE
  kind_needed TEXT := CASE TG_TABLE_NAME WHEN 'wall_crossings' THEN 'wall.cross' ELSE 'breakglass.open' END;
  ended_col TEXT := CASE TG_TABLE_NAME WHEN 'wall_crossings' THEN 'ended_at' ELSE 'closed_at' END;
  by_col TEXT := CASE TG_TABLE_NAME WHEN 'wall_crossings' THEN 'ended_by' ELSE 'closed_by' END;
  n JSONB; o JSONB; approver TEXT; ends TIMESTAMPTZ;
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: % rows are never deleted', TG_TABLE_NAME USING ERRCODE = 'insufficient_privilege';
  END IF;
  n := to_jsonb(NEW);
  IF NEW.change_id IS NOT NULL THEN
    SELECT c.decided_by INTO approver FROM admin_changes c WHERE c.change_id = NEW.change_id;
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.principal_id AND p.kind = 'USER') THEN
      RAISE EXCEPTION 'suci: only a person may cross a wall or break the glass' USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.change_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM admin_changes c WHERE c.change_id = NEW.change_id AND c.kind = kind_needed
                                                    AND c.subject_principal = NEW.principal_id AND c.state IN ('APPROVED','APPLIED')
                                                    AND c.decided_by IS NOT NULL) THEN
      RAISE EXCEPTION 'suci: the change is an approved % for this person', kind_needed USING ERRCODE = 'check_violation';
    END IF;
    IF approver IS NOT NULL AND same_person(approver, NEW.principal_id) THEN
      RAISE EXCEPTION 'suci: nobody approves their own %', kind_needed USING ERRCODE = 'check_violation';
    END IF;
    IF TG_TABLE_NAME = 'break_glass_grants' AND n ->> 'mode' = 'EMERGENCY' THEN
      PERFORM pg_advisory_xact_lock(hashtextextended('suci-break-glass-emergency', 0));
      IF EXISTS (SELECT 1 FROM break_glass_grants g WHERE g.mode = 'EMERGENCY' AND g.reviewed_at IS NULL) THEN
        RAISE EXCEPTION 'suci: an emergency break-glass is still unreviewed' USING ERRCODE = 'insufficient_privilege';
      END IF;
    END IF;
    IF n -> ended_col <> 'null'::jsonb OR NEW.reviewed_at IS NOT NULL THEN
      RAISE EXCEPTION 'suci: a % starts open and unreviewed', TG_TABLE_NAME USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  o := to_jsonb(OLD);
  IF (n - ended_col - by_col - 'reviewed_by' - 'reviewed_at' - 'outcome' - 'note_enc') <> (o - ended_col - by_col - 'reviewed_by' - 'reviewed_at' - 'outcome' - 'note_enc')
     OR (o -> ended_col <> 'null'::jsonb AND (n -> ended_col, n -> by_col) IS DISTINCT FROM (o -> ended_col, o -> by_col))
     OR (OLD.reviewed_at IS NOT NULL AND (n -> 'reviewed_by', n -> 'reviewed_at', n -> 'outcome', n -> 'note_enc')
                                         IS DISTINCT FROM (o -> 'reviewed_by', o -> 'reviewed_at', o -> 'outcome', o -> 'note_enc')) THEN
    RAISE EXCEPTION 'suci: a % is only ended early, or reviewed, once', TG_TABLE_NAME USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.reviewed_at IS NOT NULL AND OLD.reviewed_at IS NULL THEN
    ends := LEAST(NEW.expires_at, (n ->> ended_col)::timestamptz);
    IF NEW.reviewed_at < ends THEN
      RAISE EXCEPTION 'suci: a % is reviewed after it ends', TG_TABLE_NAME USING ERRCODE = 'check_violation';
    END IF;
    IF same_person(NEW.reviewed_by, NEW.principal_id) OR (approver IS NOT NULL AND same_person(NEW.reviewed_by, approver)) THEN
      RAISE EXCEPTION 'suci: the reviewer is neither the person nor the approver' USING ERRCODE = 'check_violation';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER wall_crossings_check BEFORE INSERT OR UPDATE OR DELETE ON wall_crossings FOR EACH ROW EXECUTE FUNCTION barrier_grants_check();
CREATE TRIGGER wall_crossings_no_truncate BEFORE TRUNCATE ON wall_crossings FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER break_glass_grants_check BEFORE INSERT OR UPDATE OR DELETE ON break_glass_grants FOR EACH ROW EXECUTE FUNCTION barrier_grants_check();
CREATE TRIGGER break_glass_grants_no_truncate BEFORE TRUNCATE ON break_glass_grants FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Whether person p (or one of its groups then) is named inside wall w at a point (valid at `at`, known at `known`).
CREATE FUNCTION wall_insider(w UUID, p TEXT, at TIMESTAMPTZ, known TIMESTAMPTZ) RETURNS BOOLEAN LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT EXISTS (SELECT 1 FROM wall_insiders i WHERE i.wall_id = w
                    AND i.valid_from <= at AND (i.valid_to IS NULL OR i.valid_to > at) AND i.tx_from <= known AND (i.tx_to IS NULL OR i.tx_to > known)
                    AND COALESCE(i.principal_id, i.group_id) IN (SELECT identities_at(p, at, known)))
$$;

-- Whether person p holds a crossing of wall w live at a point: recorded by `known`, inside its window at `at`, and not ended by then (as
-- known then). The Time Machine's rule (S14, then and now) asks both instants, so a crossing that has ended gives nothing afterwards, even
-- for the days it was live.
CREATE FUNCTION wall_crossed(w UUID, p TEXT, at TIMESTAMPTZ, known TIMESTAMPTZ) RETURNS BOOLEAN LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT EXISTS (SELECT 1 FROM wall_crossings c WHERE c.wall_id = w AND c.principal_id = p AND c.created_at <= known
                    AND c.valid_from <= at AND c.expires_at > at AND (c.ended_at IS NULL OR c.ended_at > at OR c.ended_at > known))
$$;

-- Whether principal p is inside wall w at a point. A person: named (or a group of theirs is), or holding a live crossing. An agent
-- (intersection, as S13): only when every person behind it (people_behind, the agent itself left out) is named inside; crossings do not count
-- for an agent, and an agent with nobody behind it is outside. Services and everyone else: as a person, and they hold no crossing.
CREATE FUNCTION wall_inside(w UUID, p TEXT, at TIMESTAMPTZ, known TIMESTAMPTZ) RETURNS BOOLEAN LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT CASE WHEN EXISTS (SELECT 1 FROM principals a WHERE a.principal_id = p AND a.kind = 'AGENT') THEN
           EXISTS (SELECT 1 FROM people_behind(p) b WHERE b <> p)
           AND NOT EXISTS (SELECT 1 FROM people_behind(p) b WHERE b <> p AND NOT wall_insider(w, b, at, known))
         ELSE wall_insider(w, p, at, known) OR wall_crossed(w, p, at, known) END
$$;

-- THE wall rule in SQL (ruling 1): the nodes principal p is walled off from at a point: every node of every wall OPEN then that p is not
-- inside. The reader's allowed set is ALLOW - DENY - these subtrees (CardScope.walledOff); nothing else checks a wall, so a door cannot
-- forget one. A walled node is then exactly a node the reader has no grant for: the same 404, by the same reads.
CREATE FUNCTION walled_paths(p TEXT, at TIMESTAMPTZ, known TIMESTAMPTZ) RETURNS TABLE (node_id UUID, call_number TEXT, ltree_path ltree)
  LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT DISTINCT n.node_id, n.call_number, n.ltree_path
    FROM wall_states s
    JOIN wall_nodes wn ON wn.wall_id = s.wall_id
     AND wn.valid_from <= at AND (wn.valid_to IS NULL OR wn.valid_to > at) AND wn.tx_from <= known AND (wn.tx_to IS NULL OR wn.tx_to > known)
    JOIN library_nodes n ON n.node_id = wn.node_id
   WHERE s.state = 'OPEN'
     AND s.valid_from <= at AND (s.valid_to IS NULL OR s.valid_to > at) AND s.tx_from <= known AND (s.tx_to IS NULL OR s.tx_to > known)
     AND NOT wall_inside(s.wall_id, p, at, known)
$$;

-- The nodes break-glass opens to person p for READ at a point: grants recorded by `known`, inside their window at `at` and not closed by
-- then (as known then). The scope query adds them to READ only, before walls are taken out; an agent never has one.
CREATE FUNCTION break_glass_paths(p TEXT, at TIMESTAMPTZ, known TIMESTAMPTZ) RETURNS TABLE (grant_id UUID, node_id UUID, call_number TEXT, ltree_path ltree)
  LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT g.grant_id, n.node_id, n.call_number, n.ltree_path
    FROM break_glass_grants g JOIN library_nodes n ON n.node_id = g.node_id
   WHERE g.principal_id = p AND g.opened_at <= known AND g.opened_at <= at AND g.expires_at > at
     AND (g.closed_at IS NULL OR g.closed_at > at OR g.closed_at > known)
$$;

-- Legal holds (F-RM-02, ruling 3). A matter is opened at once (hold.manage) and released only through the approved matter.release change.
-- Its code is what a holder of hold.manage is told when a destruction is refused; its title is sealed. A matter is read only with hold.manage
-- or audit.read. A row is evidence: it is released once and never deleted.
CREATE TABLE legal_matters (
  matter_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  code          TEXT UNIQUE NOT NULL CHECK (code ~ '^[A-Z0-9][A-Z0-9._-]{0,39}$'),
  title_enc     BYTEA NOT NULL,
  key_enc       BYTEA NOT NULL,
  state         TEXT NOT NULL DEFAULT 'OPEN' CHECK (state IN ('OPEN','RELEASED')),
  opened_by     TEXT NOT NULL REFERENCES principals(principal_id),
  opened_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  released_at   TIMESTAMPTZ,
  released_by   TEXT REFERENCES principals(principal_id),
  change_id     UUID REFERENCES admin_changes(change_id),
  CONSTRAINT legal_matters_released CHECK ((state = 'RELEASED') = (released_at IS NOT NULL) AND (released_at IS NULL) = (released_by IS NULL)
                                           AND (released_at IS NULL) = (change_id IS NULL)));
CREATE FUNCTION legal_matters_check() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: legal matters are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.state <> 'OPEN' THEN
      RAISE EXCEPTION 'suci: a matter opens OPEN' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  IF OLD.state <> 'OPEN' OR NEW.state <> 'RELEASED'
     OR (to_jsonb(NEW) - 'state' - 'released_at' - 'released_by' - 'change_id') <> (to_jsonb(OLD) - 'state' - 'released_at' - 'released_by' - 'change_id') THEN
    RAISE EXCEPTION 'suci: a matter is only ever released, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER legal_matters_check BEFORE INSERT OR UPDATE OR DELETE ON legal_matters FOR EACH ROW EXECUTE FUNCTION legal_matters_check();
CREATE TRIGGER legal_matters_no_truncate BEFORE TRUNCATE ON legal_matters FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- What a matter holds: a node (everything under it, Editions published later included), a Volume, one Edition (CARD), or a custodian (the
-- Editions that person or an agent of theirs acquired and those of the Volumes they own under volume_owners; cut line 5; scope_covers).
-- Bitemporal and close-only; adding a scope applies at once, and a scope is never removed: to narrow a matter, open the narrower one and
-- release the wide one (matter.release, two people; ruling 3 of the records review). Adding one takes the hold lock exclusively (matter_scopes_check), so it waits
-- for every destruction already past card_held, and every destruction after it sees it: a matter opened one instant before a destruction
-- wins, and one opened after finds the Edition already gone.
CREATE TABLE matter_scopes (
  scope_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  matter_id     UUID NOT NULL REFERENCES legal_matters(matter_id),
  kind          TEXT NOT NULL CHECK (kind IN ('NODE','VOLUME','CARD','CUSTODIAN')),
  node_id       UUID REFERENCES library_nodes(node_id),
  card_id       UUID REFERENCES catalog_cards(card_id),
  principal_id  TEXT REFERENCES principals(principal_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  added_by      TEXT NOT NULL REFERENCES principals(principal_id),
  CONSTRAINT matter_scopes_ref CHECK (CASE kind
    WHEN 'CARD' THEN card_id IS NOT NULL AND node_id IS NULL AND principal_id IS NULL
    WHEN 'CUSTODIAN' THEN principal_id IS NOT NULL AND node_id IS NULL AND card_id IS NULL
    ELSE node_id IS NOT NULL AND card_id IS NULL AND principal_id IS NULL END),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE INDEX matter_scopes_matter ON matter_scopes (matter_id) WHERE tx_to IS NULL;
CREATE INDEX matter_scopes_node ON matter_scopes (node_id) WHERE tx_to IS NULL AND node_id IS NOT NULL;
CREATE INDEX matter_scopes_card ON matter_scopes (card_id) WHERE tx_to IS NULL AND card_id IS NOT NULL;
CREATE INDEX matter_scopes_custodian ON matter_scopes (principal_id) WHERE tx_to IS NULL AND principal_id IS NOT NULL;
CREATE FUNCTION matter_scopes_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  PERFORM pg_advisory_xact_lock(hashtextextended('suci-legal-holds', 0));
  IF NOT EXISTS (SELECT 1 FROM legal_matters m WHERE m.matter_id = NEW.matter_id AND m.state = 'OPEN') THEN
    RAISE EXCEPTION 'suci: a released matter holds nothing' USING ERRCODE = 'check_violation';
  END IF;
  IF NEW.kind = 'VOLUME' AND NOT EXISTS (SELECT 1 FROM library_nodes n WHERE n.node_id = NEW.node_id AND n.node_type = 'VOLUME') THEN
    RAISE EXCEPTION 'suci: a VOLUME scope names a Volume' USING ERRCODE = 'check_violation';
  END IF;
  IF NEW.kind = 'CUSTODIAN' AND NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.principal_id AND p.kind = 'USER') THEN
    RAISE EXCEPTION 'suci: a custodian is a person' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER matter_scopes_check BEFORE INSERT ON matter_scopes FOR EACH ROW EXECUTE FUNCTION matter_scopes_check();
CREATE TRIGGER matter_scopes_close_only BEFORE UPDATE OR DELETE ON matter_scopes FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER matter_scopes_no_truncate BEFORE TRUNCATE ON matter_scopes FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- A custodian's notice: a hold.notice task with the matter's code and the instruction to keep, acknowledged once. It lists no document.
CREATE TABLE matter_custodians (
  matter_id       UUID NOT NULL REFERENCES legal_matters(matter_id),
  principal_id    TEXT NOT NULL REFERENCES principals(principal_id),
  notified_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  acknowledged_at TIMESTAMPTZ,
  PRIMARY KEY (matter_id, principal_id),
  CHECK (acknowledged_at IS NULL OR acknowledged_at >= notified_at));
CREATE FUNCTION matter_custodians_check() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' OR OLD.acknowledged_at IS NOT NULL OR NEW.acknowledged_at IS NULL
     OR (to_jsonb(NEW) - 'acknowledged_at') <> (to_jsonb(OLD) - 'acknowledged_at') THEN
    RAISE EXCEPTION 'suci: a notice is only ever acknowledged, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER matter_custodians_check BEFORE UPDATE OR DELETE ON matter_custodians FOR EACH ROW EXECUTE FUNCTION matter_custodians_check();

-- What one scope of a matter covers (S17 §3; the one rule, L7r): a CARD scope that Edition, a NODE or VOLUME scope every Edition at or
-- under its node (following the node's live path; moving out of a held node is refused, library_nodes_hold_move), a CUSTODIAN what they
-- acquired themselves or through an agent of theirs (people_behind, L7), and the Volumes they have owned at any time since the scope was added
-- (a later change of owner, made at once by one person, never lifts a hold: only matter.release does). A group's Volumes are not a person's.
CREATE FUNCTION scope_covers(p_kind TEXT, p_node UUID, p_card UUID, p_principal TEXT, p_since TIMESTAMPTZ, p_target UUID, p_volume UUID,
                             p_volume_path ltree) RETURNS BOOLEAN LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT CASE p_kind
    WHEN 'CARD' THEN p_card = p_target
    WHEN 'NODE' THEN EXISTS (SELECT 1 FROM library_nodes h WHERE h.node_id = p_node AND h.ltree_path @> p_volume_path)
    WHEN 'VOLUME' THEN EXISTS (SELECT 1 FROM library_nodes h WHERE h.node_id = p_node AND h.ltree_path @> p_volume_path)
    WHEN 'CUSTODIAN' THEN EXISTS (SELECT 1 FROM acquisitions a WHERE a.card_id = p_target AND p_principal IN (SELECT people_behind(a.acquired_by)))
                       OR EXISTS (SELECT 1 FROM volume_owners o WHERE o.node_id = p_volume AND o.principal_id = p_principal
                                     AND (o.tx_to IS NULL OR o.tx_to > p_since))
    ELSE FALSE END
$$;

-- The OPEN matters that hold a card now, from the matters themselves (never from a list a job keeps), by scope_covers. Read with hold.manage
-- only.
CREATE FUNCTION card_holds(card UUID) RETURNS TABLE (matter_id UUID, code TEXT) LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT DISTINCT m.matter_id, m.code
    FROM catalog_cards c
    JOIN library_nodes v ON v.node_id = c.volume_node_id
    JOIN matter_scopes s ON s.tx_to IS NULL AND s.valid_from <= now() AND (s.valid_to IS NULL OR s.valid_to > now())
    JOIN legal_matters m ON m.matter_id = s.matter_id AND m.state = 'OPEN'
   WHERE c.card_id = card
     AND scope_covers(s.kind, s.node_id, s.card_id, s.principal_id, s.tx_from, c.card_id, c.volume_node_id, v.ltree_path)
$$;

-- The Editions a matter's current scopes cover, open or released, by the same rule (L7r): what HELD and UNHELD are worked out over.
CREATE FUNCTION matter_cards(matter UUID) RETURNS SETOF UUID LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT DISTINCT c.card_id
    FROM matter_scopes s
    JOIN catalog_cards c ON (s.kind = 'CARD' AND c.card_id = s.card_id)
                         OR (s.kind IN ('NODE','VOLUME') AND c.volume_node_id IN (SELECT v2.node_id FROM library_nodes h JOIN library_nodes v2
                                                                                   ON h.ltree_path @> v2.ltree_path WHERE h.node_id = s.node_id))
                         OR (s.kind = 'CUSTODIAN' AND (c.card_id IN (SELECT a.card_id FROM acquisitions a WHERE s.principal_id IN (SELECT people_behind(a.acquired_by)))
                                                       OR c.volume_node_id IN (SELECT o.node_id FROM volume_owners o WHERE o.principal_id = s.principal_id)))
    JOIN library_nodes v ON v.node_id = c.volume_node_id
   WHERE s.matter_id = matter AND s.tx_to IS NULL AND s.valid_from <= now() AND (s.valid_to IS NULL OR s.valid_to > now())
     AND scope_covers(s.kind, s.node_id, s.card_id, s.principal_id, s.tx_from, c.card_id, c.volume_node_id, v.ltree_path)
$$;

-- THE one function for "is it held" (S17 §0): whether any OPEN matter holds the card now. Called inside the transaction that destroys
-- (key.shred, disposition, erasure), after the card's key row is locked: it takes the hold lock shared, so it waits for a matter being opened
-- (matter_scopes_check holds it exclusively) and reads the matters with a snapshot taken after that wait (plpgsql: each statement its own).
-- Volatile on purpose: never folded into a caller's snapshot.
CREATE FUNCTION card_held(card UUID) RETURNS BOOLEAN LANGUAGE plpgsql VOLATILE SET search_path = suci AS $$
BEGIN
  PERFORM pg_advisory_xact_lock_shared(hashtextextended('suci-legal-holds', 0));
  RETURN EXISTS (SELECT 1 FROM card_holds(card));
END $$;

-- The hold, closed in the schema too (leakage v11 ruling 3): a SHREDDED event for a held card, or a key destroyed while any card sealed with it
-- is held, is refused whatever path writes it. Every destroying path judged card_held already, under the key's lock; this is the floor beneath
-- them. A passage delete is not refused (PgChunks re-runs an Edition's passages).
CREATE FUNCTION hold_refuses_destruction() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_TABLE_NAME = 'edition_events' THEN
    IF card_held(NEW.card_id) THEN
      RAISE EXCEPTION 'suci: refused: under legal hold' USING ERRCODE = 'insufficient_privilege';
    END IF;
  ELSIF EXISTS (SELECT 1 FROM catalog_cards c WHERE c.key_id = NEW.key_id AND card_held(c.card_id)) THEN
    RAISE EXCEPTION 'suci: refused: under legal hold' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER edition_events_hold BEFORE INSERT ON edition_events FOR EACH ROW WHEN (NEW.kind = 'SHREDDED')
  EXECUTE FUNCTION hold_refuses_destruction();
CREATE TRIGGER edition_keys_hold BEFORE UPDATE ON edition_keys FOR EACH ROW WHEN (OLD.state = 'ACTIVE' AND NEW.state = 'DESTROYED')
  EXECUTE FUNCTION hold_refuses_destruction();

-- A move out of a held node (B5 of the records review): a NODE or VOLUME scope follows the node's live path, so moving a Volume out from under
-- an OPEN matter's node would lift the hold with directory.manage alone, which only matter.release (two people) may do. A move takes the hold
-- lock exclusively (so it waits for a destruction past card_held, and a destruction waits for it), and is refused while the old place is held
-- and the new one is not. Checked per statement, after it, so a subtree moving with its held node is allowed.
CREATE FUNCTION library_nodes_hold_lock() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF NEW.ltree_path IS DISTINCT FROM OLD.ltree_path THEN
    PERFORM pg_advisory_xact_lock(hashtextextended('suci-legal-holds', 0));
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER library_nodes_hold_lock BEFORE UPDATE OF ltree_path ON library_nodes FOR EACH ROW EXECUTE FUNCTION library_nodes_hold_lock();
CREATE FUNCTION library_nodes_hold_move() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM moved_old o JOIN moved_new n ON n.node_id = o.node_id AND n.ltree_path IS DISTINCT FROM o.ltree_path
               JOIN matter_scopes s ON s.kind IN ('NODE','VOLUME') AND s.tx_to IS NULL AND s.valid_from <= now() AND (s.valid_to IS NULL OR s.valid_to > now())
               JOIN legal_matters m ON m.matter_id = s.matter_id AND m.state = 'OPEN'
               JOIN library_nodes h ON h.node_id = s.node_id
               LEFT JOIN moved_old ho ON ho.node_id = h.node_id
              WHERE coalesce(ho.ltree_path, h.ltree_path) @> o.ltree_path AND NOT (h.ltree_path @> n.ltree_path)) THEN
    RAISE EXCEPTION 'suci: refused: under legal hold' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER library_nodes_hold_move AFTER UPDATE ON library_nodes REFERENCING OLD TABLE AS moved_old NEW TABLE AS moved_new
  FOR EACH STATEMENT EXECUTE FUNCTION library_nodes_hold_move();

-- Retention schedules (F-RM-01, owner decision 7): rows, not rules evaluated from the ontology. A schedule (code, ISO 8601 period, trigger,
-- action, the citation it rests on) is bound to a record class of the ontology (record_class_iri; at most one schedule per class) or to nodes
-- (retention_bindings); packs ship them. Each change is a new version (retention.schedule.set, maker-checker), bitemporal and close-only.
-- trigger: PUBLISHED (from publication), SUPERSEDED (from the day the Edition stopped being the newest), EVENT (from a recorded
-- retention_events row of event_concept for its Volume; cut line 4). action: REVIEW (a person decides) or DESTROY (a person still decides:
-- disposition is never automatic, owner decision 8).
CREATE TABLE retention_schedules (
  schedule_id       UUID NOT NULL DEFAULT gen_random_uuid(),
  version           INT NOT NULL CHECK (version > 0),
  code              TEXT NOT NULL CHECK (code ~ '^[A-Z0-9][A-Z0-9._-]{0,39}$'),
  record_class_iri  TEXT CHECK (record_class_iri ~ '^[a-zA-Z][a-zA-Z0-9+.-]*:[^\s<>"]+$'),
  period            TEXT NOT NULL CHECK (period ~ '^P([0-9]+Y)?([0-9]+M)?([0-9]+W)?([0-9]+D)?$' AND period <> 'P'),
  trigger           TEXT NOT NULL CHECK (trigger IN ('PUBLISHED','SUPERSEDED','EVENT')),
  event_concept     TEXT CHECK (event_concept ~ '^[a-zA-Z][a-zA-Z0-9+.-]*:[^\s<>"]+$'),
  action            TEXT NOT NULL CHECK (action IN ('REVIEW','DESTROY')),
  citation          TEXT NOT NULL CHECK (char_length(citation) BETWEEN 1 AND 200),
  valid_from        TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from           TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by            TEXT NOT NULL REFERENCES principals(principal_id),
  change_id         UUID NOT NULL REFERENCES admin_changes(change_id),
  PRIMARY KEY (schedule_id, version),
  CONSTRAINT retention_schedules_event CHECK ((trigger = 'EVENT') = (event_concept IS NOT NULL)),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX retention_schedules_current ON retention_schedules (schedule_id) WHERE tx_to IS NULL;
CREATE UNIQUE INDEX retention_schedules_code ON retention_schedules (code) WHERE tx_to IS NULL;
CREATE UNIQUE INDEX retention_schedules_class ON retention_schedules (record_class_iri) WHERE tx_to IS NULL AND record_class_iri IS NOT NULL;
CREATE TRIGGER retention_schedules_close_only BEFORE UPDATE OR DELETE ON retention_schedules FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER retention_schedules_no_truncate BEFORE TRUNCATE ON retention_schedules FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- A schedule bound to a node (retention.bind, maker-checker): an Edition's schedule is its record class's if the ontology gives it one, else
-- the nearest binding up the tree, else none (and then nothing is ever due). Bitemporal and close-only.
CREATE TABLE retention_bindings (
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  schedule_id   UUID NOT NULL,
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID NOT NULL REFERENCES admin_changes(change_id),
  PRIMARY KEY (node_id, tx_from),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX retention_bindings_current ON retention_bindings (node_id) WHERE tx_to IS NULL;
CREATE FUNCTION retention_bindings_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM retention_schedules s WHERE s.schedule_id = NEW.schedule_id AND s.tx_to IS NULL) THEN
    RAISE EXCEPTION 'suci: a binding names a current schedule' USING ERRCODE = 'foreign_key_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER retention_bindings_check BEFORE INSERT ON retention_bindings FOR EACH ROW EXECUTE FUNCTION retention_bindings_check();
CREATE TRIGGER retention_bindings_close_only BEFORE UPDATE OR DELETE ON retention_bindings FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER retention_bindings_no_truncate BEFORE TRUNCATE ON retention_bindings FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- An event a schedule may count from (cut line 4): a concept that happened to a Volume on a day (the bank's time zone). Append-only.
CREATE TABLE retention_events (
  event_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  volume_node_id  UUID NOT NULL REFERENCES library_nodes(node_id),
  event_concept   TEXT NOT NULL CHECK (event_concept ~ '^[a-zA-Z][a-zA-Z0-9+.-]*:[^\s<>"]+$'),
  occurred_on     DATE NOT NULL,
  recorded_by     TEXT NOT NULL REFERENCES principals(principal_id),
  recorded_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  change_id       UUID NOT NULL);                     -- the retention.event audit line's id (recording an event tightens nothing it hides)
CREATE INDEX retention_events_volume ON retention_events (volume_node_id, event_concept);
CREATE TRIGGER retention_events_append_only BEFORE UPDATE OR DELETE ON retention_events FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER retention_events_no_truncate BEFORE TRUNCATE ON retention_events FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- A certificate of destruction (ruling 6): one per destroyed Edition, written in the transaction that marks it destroyed, signed as Editions
-- are (ML-DSA-65 + Ed25519) over body, its canonical JSON. It holds the card id, the Call Number, the Edition number, the key id and when its
-- wrapped key was wiped, the schedule's code, version and citation or the erasure request's basis, the three people, the count of derived
-- rows removed by kind, the instant, and the one sentence from LIMITS on backups and logs. It holds no title, no text and no hash of the
-- content (a hash would let anyone with a copy prove what was destroyed). Read with retention.manage or audit.read; append-only.
-- Whether a JSON text has no object with a key twice, anywhere (jsonb keeps the last of two, so a check on body::jsonb alone would not see a
-- value the signed text still holds).
CREATE FUNCTION json_keys_unique(j JSON) RETURNS BOOLEAN LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS $$
DECLARE k TEXT; v JSON; n INT; d INT;
BEGIN
  IF json_typeof(j) = 'object' THEN
    SELECT count(*), count(DISTINCT key) INTO n, d FROM json_object_keys(j) key;
    IF n <> d THEN
      RETURN FALSE;
    END IF;
    FOR k, v IN SELECT key, value FROM json_each(j) LOOP
      IF NOT json_keys_unique(v) THEN
        RETURN FALSE;
      END IF;
    END LOOP;
  ELSIF json_typeof(j) = 'array' THEN
    FOR v IN SELECT value FROM json_array_elements(j) LOOP
      IF NOT json_keys_unique(v) THEN
        RETURN FALSE;
      END IF;
    END LOOP;
  END IF;
  RETURN TRUE;
END $$;

-- Whether a certificate body holds only what a certificate may (B4 of the S17 review): a JSON object with no key twice; each top-level key
-- named, each with its type; schedule {code, version, citation} and erasure {requestId, basis} closed; removed a map of short camelCase kind
-- names (none naming a passage, text, content, a hash or a body: name kinds like chunks, facts) to whole numbers; limits at most 300
-- characters; and no string anywhere that holds 32 or more hex digits or 43 or more base64 characters in a row (a content hash in any
-- encoding). The Call Number, Edition and key are compared with the card itself on insert (destruction_certificates_check). A guard, not the
-- proof: leakage v11 searches every certificate for text, titles and content hashes.
CREATE FUNCTION certificate_body_ok(body TEXT) RETURNS BOOLEAN LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE AS $$
DECLARE j JSONB; k TEXT; v JSONB;
  uuid_re CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
  ts_re CONSTANT TEXT := '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})$';
BEGIN
  BEGIN
    IF NOT json_keys_unique(body::json) THEN
      RETURN FALSE;
    END IF;
    j := body::jsonb;
  EXCEPTION WHEN others THEN
    RETURN FALSE;
  END;
  IF jsonb_typeof(j) <> 'object' THEN
    RETURN FALSE;
  END IF;
  -- no string anywhere that could carry a hash, but the Call Number and the three seats (B1 of the records review): a long Volume name or a
  -- pairwise OIDC subject is not a hash, and destruction_certificates_check pins each of them to the card and to principals
  IF EXISTS (SELECT 1 FROM jsonb_path_query(j - 'callNumber' - 'decidedBy' - 'approvedBy' - 'destroyedBy', 'strict $.**') x WHERE jsonb_typeof(x) = 'string'
                AND (x #>> '{}' ~ '[0-9A-Fa-f]{32,}' OR x #>> '{}' ~ '[A-Za-z0-9+/_-]{43,}')) THEN
    RETURN FALSE;
  END IF;
  FOR k, v IN SELECT key, value FROM jsonb_each(j) LOOP
    IF NOT (CASE k
      WHEN 'v' THEN v = '1'::jsonb
      WHEN 'certificateId' THEN jsonb_typeof(v) = 'string' AND v #>> '{}' ~ uuid_re
      WHEN 'cardId' THEN jsonb_typeof(v) = 'string' AND v #>> '{}' ~ uuid_re
      WHEN 'callNumber' THEN jsonb_typeof(v) = 'string' AND char_length(v #>> '{}') BETWEEN 1 AND 2048
      WHEN 'edition' THEN jsonb_typeof(v) = 'number' AND (v #>> '{}') ~ '^[1-9][0-9]{0,8}$'
      WHEN 'keyId' THEN jsonb_typeof(v) = 'string' AND v #>> '{}' ~ '^[A-Za-z0-9_-]{1,40}$'
      WHEN 'keyWipedAt' THEN jsonb_typeof(v) = 'string' AND v #>> '{}' ~ ts_re
      WHEN 'at' THEN jsonb_typeof(v) = 'string' AND v #>> '{}' ~ ts_re
      WHEN 'basis' THEN v IN ('"SCHEDULE"'::jsonb, '"ERASURE"'::jsonb)
      WHEN 'schedule' THEN jsonb_typeof(v) = 'object'
        AND NOT EXISTS (SELECT 1 FROM jsonb_object_keys(v) x WHERE x NOT IN ('code','version','citation'))
        AND (v -> 'code' IS NULL OR (jsonb_typeof(v -> 'code') = 'string' AND v ->> 'code' ~ '^[A-Z0-9][A-Z0-9._-]{0,39}$'))
        AND (v -> 'version' IS NULL OR (jsonb_typeof(v -> 'version') = 'number' AND v ->> 'version' ~ '^[1-9][0-9]{0,8}$'))
        AND (v -> 'citation' IS NULL OR (jsonb_typeof(v -> 'citation') = 'string' AND char_length(v ->> 'citation') BETWEEN 1 AND 200))
      WHEN 'erasure' THEN jsonb_typeof(v) = 'object'
        AND NOT EXISTS (SELECT 1 FROM jsonb_object_keys(v) x WHERE x NOT IN ('requestId','basis'))
        AND (v -> 'requestId' IS NULL OR (jsonb_typeof(v -> 'requestId') = 'string' AND v ->> 'requestId' ~ uuid_re))
        AND (v -> 'basis' IS NULL OR v -> 'basis' IN ('"DSAR"'::jsonb, '"RETENTION"'::jsonb, '"ORDER"'::jsonb))
      WHEN 'decidedBy' THEN jsonb_typeof(v) = 'string' AND char_length(v #>> '{}') BETWEEN 1 AND 256
      WHEN 'approvedBy' THEN jsonb_typeof(v) = 'string' AND char_length(v #>> '{}') BETWEEN 1 AND 256
      WHEN 'destroyedBy' THEN jsonb_typeof(v) = 'string' AND char_length(v #>> '{}') BETWEEN 1 AND 256
      WHEN 'removed' THEN jsonb_typeof(v) = 'object'
        AND NOT EXISTS (SELECT 1 FROM jsonb_each(v) r WHERE r.key !~ '^[a-z][a-zA-Z0-9]{0,31}$'
                           OR r.key ~* '(title|text|hash|sha|digest|content|passage|body)'
                           OR jsonb_typeof(r.value) <> 'number' OR (r.value #>> '{}') !~ '^(0|[1-9][0-9]{0,17})$')
      WHEN 'limits' THEN jsonb_typeof(v) = 'string' AND char_length(v #>> '{}') <= 300
      ELSE FALSE END) THEN
      RETURN FALSE;
    END IF;
  END LOOP;
  RETURN TRUE;
END $$;
CREATE TABLE destruction_certificates (
  certificate_id  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id         UUID UNIQUE NOT NULL REFERENCES catalog_cards(card_id),
  body            TEXT NOT NULL CONSTRAINT destruction_certificates_body CHECK (certificate_body_ok(body)),
  body_sha256     TEXT NOT NULL CHECK (body_sha256 ~ '^[0-9a-f]{64}$'),
  signature       BYTEA NOT NULL,
  signing_key_id  TEXT NOT NULL REFERENCES signing_keys(key_id),
  at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT destruction_certificates_sha CHECK (body_sha256 = encode(sha256(convert_to(body, 'UTF8')), 'hex')),
  CONSTRAINT destruction_certificates_card CHECK ((body::jsonb ->> 'cardId') = card_id::text));
-- A certificate is written for an Edition whose key is already gone (L5 of the S17 review), and what it says of the card is the card's: its
-- Call Number, Edition number and key, when named. So a Call Number cannot carry anything but the Call Number.
CREATE FUNCTION destruction_certificates_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE j JSONB := NEW.body::jsonb; c RECORD;
BEGIN
  SELECT cc.version_num, cc.key_id, n.call_number INTO c FROM catalog_cards cc JOIN library_nodes n ON n.node_id = cc.volume_node_id
   WHERE cc.card_id = NEW.card_id;
  IF NOT cards_shredded(ARRAY[NEW.card_id]) THEN
    RAISE EXCEPTION 'suci: a certificate is written only after the Edition''s key is destroyed' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (j ? 'callNumber' AND j ->> 'callNumber' IS DISTINCT FROM c.call_number)
     OR (j ? 'edition' AND (j ->> 'edition')::int IS DISTINCT FROM c.version_num)
     OR (j ? 'keyId' AND j ->> 'keyId' IS DISTINCT FROM c.key_id) THEN
    RAISE EXCEPTION 'suci: a certificate says of its card only what the card is' USING ERRCODE = 'check_violation';
  END IF;
  IF EXISTS (SELECT 1 FROM unnest(ARRAY[j ->> 'decidedBy', j ->> 'approvedBy', j ->> 'destroyedBy']) p
              WHERE p IS NOT NULL AND NOT EXISTS (SELECT 1 FROM principals x WHERE x.principal_id = p)) THEN
    RAISE EXCEPTION 'suci: the people on a certificate are principals' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER destruction_certificates_check BEFORE INSERT ON destruction_certificates FOR EACH ROW EXECUTE FUNCTION destruction_certificates_check();
CREATE TRIGGER destruction_certificates_append_only BEFORE UPDATE OR DELETE ON destruction_certificates FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER destruction_certificates_no_truncate BEFORE TRUNCATE ON destruction_certificates FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Whether three seats of a destruction are held by three different people (ruling 5): the proposer (or decider), the approver and the key
-- custodian who destroys; an agent and its sponsor are one person (same_person). An empty seat compares with nobody.
CREATE FUNCTION three_people(proposer TEXT, approver TEXT, executor TEXT) RETURNS BOOLEAN LANGUAGE sql STABLE SET search_path = suci AS $$
  SELECT NOT ((proposer IS NOT NULL AND approver IS NOT NULL AND same_person(proposer, approver))
           OR (proposer IS NOT NULL AND executor IS NOT NULL AND same_person(proposer, executor))
           OR (approver IS NOT NULL AND executor IS NOT NULL AND same_person(approver, executor)))
$$;

-- Disposition (F-RM-03, owner decision 8): the retention sweep makes an item when an Edition's schedule falls due (due_on, a day in the bank's
-- time zone): DUE, or HELD when card_held. It destroys nothing. A person with disposition.decide proposes DESTROY or KEEP (KEEP takes a new
-- review date, keep_until); a second person approves (disposition.approve, change_id); a holder of keys.manage who is neither destroys it with
-- the existing key.shred. The newest Edition of a live Volume is destroyed only with the Volume withdrawn in the same change. A failure
-- leaves the item FAILED and the key whole or gone, never half; it is retried until it ends. The schedule and its version are recorded when
-- the item is made. On a shred the note goes; the row stays as the proof.
CREATE TABLE disposition_items (
  item_id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id           UUID NOT NULL REFERENCES catalog_cards(card_id),
  schedule_id       UUID NOT NULL,
  schedule_version  INT NOT NULL,
  due_on            DATE NOT NULL,
  state             TEXT NOT NULL DEFAULT 'DUE' CHECK (state IN ('DUE','HELD','APPROVED','KEPT','DESTROYED','FAILED')),
  decision          TEXT CHECK (decision IN ('DESTROY','KEEP')),
  keep_until        DATE,
  decided_by        TEXT REFERENCES principals(principal_id),
  decided_at        TIMESTAMPTZ,
  approved_by       TEXT REFERENCES principals(principal_id),
  approved_at       TIMESTAMPTZ,
  change_id         UUID REFERENCES admin_changes(change_id),
  destroyed_by      TEXT REFERENCES principals(principal_id),
  destroyed_at      TIMESTAMPTZ,
  certificate_id    UUID REFERENCES destruction_certificates(certificate_id),
  failure           TEXT,
  note_enc          BYTEA,
  key_enc           BYTEA,
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  FOREIGN KEY (schedule_id, schedule_version) REFERENCES retention_schedules(schedule_id, version),
  CONSTRAINT disposition_items_decision CHECK ((decision IS NULL) = (decided_by IS NULL) AND (decided_by IS NULL) = (decided_at IS NULL)
                                               AND (keep_until IS NULL OR decision = 'KEEP') AND (decision IS DISTINCT FROM 'KEEP' OR keep_until IS NOT NULL)),
  CONSTRAINT disposition_items_approval CHECK ((approved_by IS NULL) = (approved_at IS NULL) AND (approved_by IS NULL) = (change_id IS NULL)
                                               AND (approved_by IS NULL OR decided_by IS NOT NULL)),
  CONSTRAINT disposition_items_seats CHECK ((decided_by IS NULL OR approved_by IS NULL OR decided_by <> approved_by)
                                            AND (decided_by IS NULL OR destroyed_by IS NULL OR decided_by <> destroyed_by)
                                            AND (approved_by IS NULL OR destroyed_by IS NULL OR approved_by <> destroyed_by)),
  CONSTRAINT disposition_items_approved CHECK (state NOT IN ('APPROVED','DESTROYED','FAILED') OR (decision = 'DESTROY' AND approved_by IS NOT NULL)),
  CONSTRAINT disposition_items_kept CHECK (state <> 'KEPT' OR (decision = 'KEEP' AND approved_by IS NOT NULL)),
  CONSTRAINT disposition_items_destroyed CHECK ((state = 'DESTROYED') = (destroyed_at IS NOT NULL) AND (destroyed_at IS NULL) = (destroyed_by IS NULL)
                                                AND (state = 'DESTROYED') = (certificate_id IS NOT NULL)),
  CONSTRAINT disposition_items_failure CHECK ((state <> 'FAILED' OR failure IS NOT NULL) AND (failure IS NULL OR failure ~ '^[a-z][a-z0-9.-]{0,63}$')),
  CONSTRAINT disposition_items_sealed CHECK ((note_enc IS NULL) = (key_enc IS NULL)));
CREATE UNIQUE INDEX disposition_items_open ON disposition_items (card_id) WHERE state IN ('DUE','HELD','APPROVED','FAILED');
CREATE INDEX disposition_items_card ON disposition_items (card_id);
CREATE INDEX disposition_items_due ON disposition_items (state, due_on);

-- What may change of a disposition item. Never deleted; what it is about (card, schedule, due day) never changes. Its decision, approval and
-- destruction are each written once. The state moves DUE <-> HELD, DUE -> APPROVED | KEPT, APPROVED -> HELD | DESTROYED | FAILED,
-- FAILED -> DESTROYED | HELD; KEPT and DESTROYED are final. DESTROYED is refused while card_held (judged here, in the destroying transaction,
-- as PgEditionKeys judges it), and needs three different people (three_people). The note is written once and emptied only by a shred.
CREATE FUNCTION disposition_items_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n JSONB; o JSONB;
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: disposition items are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.state NOT IN ('DUE','HELD') OR num_nonnulls(NEW.decided_by, NEW.approved_by, NEW.destroyed_by, NEW.certificate_id) > 0 THEN
      RAISE EXCEPTION 'suci: an item starts DUE or HELD, undecided' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  n := to_jsonb(NEW); o := to_jsonb(OLD);
  IF (NEW.item_id, NEW.card_id, NEW.schedule_id, NEW.schedule_version, NEW.due_on, NEW.created_at)
     IS DISTINCT FROM (OLD.item_id, OLD.card_id, OLD.schedule_id, OLD.schedule_version, OLD.due_on, OLD.created_at) THEN
    RAISE EXCEPTION 'suci: what a disposition item is about never changes' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (OLD.decided_by IS NOT NULL AND (n -> 'decision', n -> 'keep_until', n -> 'decided_by', n -> 'decided_at')
                                     IS DISTINCT FROM (o -> 'decision', o -> 'keep_until', o -> 'decided_by', o -> 'decided_at'))
     OR (OLD.approved_by IS NOT NULL AND (n -> 'approved_by', n -> 'approved_at', n -> 'change_id') IS DISTINCT FROM (o -> 'approved_by', o -> 'approved_at', o -> 'change_id'))
     OR (OLD.destroyed_by IS NOT NULL AND (n -> 'destroyed_by', n -> 'destroyed_at', n -> 'certificate_id')
                                          IS DISTINCT FROM (o -> 'destroyed_by', o -> 'destroyed_at', o -> 'certificate_id')) THEN
    RAISE EXCEPTION 'suci: a decision, an approval and a destruction are each written once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.state <> OLD.state AND NOT ((OLD.state, NEW.state) IN (('DUE','HELD'), ('HELD','DUE'), ('DUE','APPROVED'), ('DUE','KEPT'), ('APPROVED','HELD'),
                                                                 ('APPROVED','DESTROYED'), ('APPROVED','FAILED'), ('FAILED','DESTROYED'), ('FAILED','HELD'))) THEN
    RAISE EXCEPTION 'suci: a disposition item that is % cannot become %', OLD.state, NEW.state USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF (OLD.note_enc IS NOT NULL AND NEW.note_enc IS NULL AND NOT cards_shredded(ARRAY[OLD.card_id]))
     OR (OLD.note_enc IS NOT NULL AND NEW.note_enc IS NOT NULL AND (NEW.note_enc, NEW.key_enc) IS DISTINCT FROM (OLD.note_enc, OLD.key_enc))
     OR (OLD.note_enc IS NULL AND NEW.note_enc IS NOT NULL AND cards_shredded(ARRAY[OLD.card_id])) THEN
    RAISE EXCEPTION 'suci: a disposition note is written once and emptied only by a shred' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NOT three_people(NEW.decided_by, NEW.approved_by, NEW.destroyed_by) THEN
    RAISE EXCEPTION 'suci: the proposer, the approver and the destroyer are three different people' USING ERRCODE = 'check_violation';
  END IF;
  IF NEW.approved_by IS NOT NULL AND OLD.approved_by IS NULL
     AND NOT EXISTS (SELECT 1 FROM admin_changes c WHERE c.change_id = NEW.change_id AND c.decided_by = NEW.approved_by) THEN
    RAISE EXCEPTION 'suci: the approver is the person who approved the change' USING ERRCODE = 'check_violation';
  END IF;
  -- the key's destruction is the commit point: an item is DESTROYED only once its Edition is gone (key.shred judged the hold under the
  -- key's lock), and a matter opened after that does not stop it recording what happened; before it, a hold refuses
  IF NEW.state = 'DESTROYED' AND OLD.state <> 'DESTROYED' AND NOT cards_shredded(ARRAY[NEW.card_id]) THEN
    IF card_held(NEW.card_id) THEN
      RAISE EXCEPTION 'suci: refused: under legal hold' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RAISE EXCEPTION 'suci: an Edition is marked destroyed only after its key is destroyed' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.certificate_id IS NOT NULL AND OLD.certificate_id IS NULL
     AND NOT EXISTS (SELECT 1 FROM destruction_certificates d WHERE d.certificate_id = NEW.certificate_id AND d.card_id = NEW.card_id) THEN
    RAISE EXCEPTION 'suci: the certificate is of this Edition' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER disposition_items_check BEFORE INSERT OR UPDATE OR DELETE ON disposition_items FOR EACH ROW EXECUTE FUNCTION disposition_items_check();
CREATE TRIGGER disposition_items_no_truncate BEFORE TRUNCATE ON disposition_items FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- DSAR cases (F-PRIV-02, owner decision 5, ruling 4): proposed by dsar.manage with the subject's names and identifiers (sealed), opened by a
-- second person (dsar.open, change_id), live for 30 days (suci.dsar.case-days). The search reads every Edition, whatever the officer may read,
-- and writes references only (dsar_hits); the officer sees every place, walls included, and the words only where their own scope reads them.
-- A case's page shows its state and hits, never a time taken or a count of Editions read. Never deleted.
CREATE TABLE dsar_cases (
  case_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  subject_enc   BYTEA NOT NULL,
  key_enc       BYTEA NOT NULL,
  state         TEXT NOT NULL DEFAULT 'PROPOSED' CHECK (state IN ('PROPOSED','OPEN','SEARCHED','CLOSED')),
  opened_by     TEXT NOT NULL REFERENCES principals(principal_id),        -- who proposed it
  proposed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  change_id     UUID NOT NULL REFERENCES admin_changes(change_id),
  opened_at     TIMESTAMPTZ,
  expires_at    TIMESTAMPTZ,
  closed_at     TIMESTAMPTZ,
  CONSTRAINT dsar_cases_open CHECK ((opened_at IS NULL) = (expires_at IS NULL) AND (expires_at IS NULL OR expires_at > opened_at)
                                    AND (state = 'PROPOSED' OR state = 'CLOSED' OR opened_at IS NOT NULL) AND (state <> 'PROPOSED' OR opened_at IS NULL)),
  CONSTRAINT dsar_cases_closed CHECK ((state = 'CLOSED') = (closed_at IS NOT NULL)));
CREATE FUNCTION dsar_cases_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: DSAR cases are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.state <> 'PROPOSED' OR num_nonnulls(NEW.opened_at, NEW.expires_at, NEW.closed_at) > 0 THEN
      RAISE EXCEPTION 'suci: a DSAR case starts PROPOSED' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.state = 'OPEN' AND OLD.state = 'PROPOSED' AND NOT change_is(NEW.change_id, ARRAY['dsar.open']) THEN
    RAISE EXCEPTION 'suci: a DSAR case opens on its approved dsar.open change' USING ERRCODE = 'check_violation';
  END IF;
  IF (to_jsonb(NEW) - 'state' - 'opened_at' - 'expires_at' - 'closed_at') <> (to_jsonb(OLD) - 'state' - 'opened_at' - 'expires_at' - 'closed_at')
     OR (OLD.opened_at IS NOT NULL AND (NEW.opened_at, NEW.expires_at) IS DISTINCT FROM (OLD.opened_at, OLD.expires_at))
     OR (NEW.state <> OLD.state AND NOT ((OLD.state, NEW.state) IN (('PROPOSED','OPEN'), ('PROPOSED','CLOSED'), ('OPEN','SEARCHED'), ('OPEN','CLOSED'),
                                                                    ('SEARCHED','CLOSED'))))
     OR (OLD.state = 'CLOSED') THEN
    RAISE EXCEPTION 'suci: a DSAR case only moves forward, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER dsar_cases_check BEFORE INSERT OR UPDATE OR DELETE ON dsar_cases FOR EACH ROW EXECUTE FUNCTION dsar_cases_check();
CREATE TRIGGER dsar_cases_no_truncate BEFORE TRUNCATE ON dsar_cases FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Where a case's subject is named: references only, each in its own column, and no column that could hold text. PASSAGE: a passage's
-- ordinal; MENTION: an extraction of any tier (tier, ordinal; S17 review, privacy ruling 4); FACT: a fact's key (tier, ordinal); TRIPLE: a quad's four ids; ANSWER: a
-- Librarian answer asked by the subject; AUDIT: an audit line about the subject (cut line 7: ANSWER and AUDIT). review: the officer, or
-- outside the officer's scope the Volume's owner or curators through a dsar.review task, marks a hit INCLUDED or EXCLUDED, once. A shred of
-- the card deletes its hits (records_forget), and nothing else does.
CREATE TABLE dsar_hits (
  hit_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  case_id       UUID NOT NULL REFERENCES dsar_cases(case_id),
  card_id       UUID REFERENCES catalog_cards(card_id),
  kind          TEXT NOT NULL CHECK (kind IN ('PASSAGE','MENTION','FACT','TRIPLE','ANSWER','AUDIT')),
  ref_tier      SMALLINT CHECK (ref_tier IN (1, 2, 3)),
  ref_ordinal   INT CHECK (ref_ordinal >= 0),
  ref_quad      BIGINT[],
  ref_answer    UUID,
  ref_audit     BIGINT,
  review        TEXT NOT NULL DEFAULT 'PENDING' CHECK (review IN ('PENDING','INCLUDED','EXCLUDED')),
  reviewed_by   TEXT REFERENCES principals(principal_id),
  reviewed_at   TIMESTAMPTZ,
  found_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT dsar_hits_ref CHECK (COALESCE(CASE kind
    WHEN 'PASSAGE' THEN card_id IS NOT NULL AND ref_ordinal IS NOT NULL AND num_nonnulls(ref_tier, ref_quad, ref_answer, ref_audit) = 0
    WHEN 'MENTION' THEN card_id IS NOT NULL AND ref_tier IS NOT NULL AND ref_ordinal IS NOT NULL AND num_nonnulls(ref_quad, ref_answer, ref_audit) = 0
    WHEN 'FACT' THEN card_id IS NOT NULL AND ref_tier IS NOT NULL AND ref_ordinal IS NOT NULL AND num_nonnulls(ref_quad, ref_answer, ref_audit) = 0
    WHEN 'TRIPLE' THEN card_id IS NOT NULL AND array_ndims(ref_quad) = 1 AND cardinality(ref_quad) = 4 AND array_position(ref_quad, NULL) IS NULL
                       AND num_nonnulls(ref_tier, ref_ordinal, ref_answer, ref_audit) = 0
    WHEN 'ANSWER' THEN card_id IS NULL AND ref_answer IS NOT NULL AND num_nonnulls(ref_tier, ref_ordinal, ref_quad, ref_audit) = 0
    ELSE card_id IS NULL AND ref_audit IS NOT NULL AND num_nonnulls(ref_tier, ref_ordinal, ref_quad, ref_answer) = 0 END, FALSE)),
  CONSTRAINT dsar_hits_review CHECK ((review = 'PENDING') = (reviewed_by IS NULL) AND (reviewed_by IS NULL) = (reviewed_at IS NULL)));
CREATE UNIQUE INDEX dsar_hits_one ON dsar_hits (case_id, kind, card_id, ref_tier, ref_ordinal, ref_quad, ref_answer, ref_audit) NULLS NOT DISTINCT;
CREATE INDEX dsar_hits_card ON dsar_hits (card_id) WHERE card_id IS NOT NULL;
CREATE FUNCTION dsar_hits_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    IF OLD.card_id IS NULL OR NOT cards_shredded(ARRAY[OLD.card_id]) THEN
      RAISE EXCEPTION 'suci: a DSAR hit goes only with its shredded Edition' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN OLD;
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.card_id IS NOT NULL AND cards_shredded(ARRAY[NEW.card_id]) THEN
      RAISE EXCEPTION 'suci: a DSAR hit never refers to a shredded Edition' USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
  END IF;
  IF OLD.review <> 'PENDING' OR (to_jsonb(NEW) - 'review' - 'reviewed_by' - 'reviewed_at') <> (to_jsonb(OLD) - 'review' - 'reviewed_by' - 'reviewed_at') THEN
    RAISE EXCEPTION 'suci: a DSAR hit is only reviewed, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER dsar_hits_check BEFORE INSERT OR UPDATE OR DELETE ON dsar_hits FOR EACH ROW EXECUTE FUNCTION dsar_hits_check();
CREATE TRIGGER dsar_hits_no_truncate BEFORE TRUNCATE ON dsar_hits FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Erasure (F-PRIV-01 workflow, owner decision 6): per Edition, no per-subject keys. erasure.propose names Editions (usually a case's included
-- hits); a held Edition makes the request REFUSED_HOLD at once; a compliance officer approves (erasure.approve, change_id); a holder of
-- keys.manage who is neither destroys each Edition with key.shred, and each gets a certificate. Erasing part of a document is a successor
-- Edition without the personal data, published by its curator, then the older Editions erased.
CREATE TABLE erasure_requests (
  request_id    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  basis         TEXT NOT NULL CHECK (basis IN ('DSAR','RETENTION','ORDER')),
  case_id       UUID REFERENCES dsar_cases(case_id),
  state         TEXT NOT NULL DEFAULT 'PROPOSED' CHECK (state IN ('PROPOSED','APPROVED','REFUSED_HOLD','DONE')),
  proposed_by   TEXT NOT NULL REFERENCES principals(principal_id),
  proposed_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  approved_by   TEXT REFERENCES principals(principal_id),
  approved_at   TIMESTAMPTZ,
  change_id     UUID REFERENCES admin_changes(change_id),
  done_at       TIMESTAMPTZ,
  CONSTRAINT erasure_requests_case CHECK ((basis = 'DSAR') = (case_id IS NOT NULL)),
  CONSTRAINT erasure_requests_approval CHECK ((approved_by IS NULL) = (approved_at IS NULL) AND (approved_by IS NULL) = (change_id IS NULL)
                                              AND (state NOT IN ('APPROVED','DONE') OR approved_by IS NOT NULL)),
  CONSTRAINT erasure_requests_seats CHECK (approved_by IS NULL OR approved_by <> proposed_by),
  CONSTRAINT erasure_requests_done CHECK ((state = 'DONE') = (done_at IS NOT NULL)));
CREATE FUNCTION erasure_requests_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: erasure requests are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.state <> 'PROPOSED' OR num_nonnulls(NEW.approved_by, NEW.approved_at, NEW.change_id, NEW.done_at) > 0 THEN
      RAISE EXCEPTION 'suci: an erasure request starts PROPOSED' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.request_id, NEW.basis, NEW.case_id, NEW.proposed_by, NEW.proposed_at) IS DISTINCT FROM (OLD.request_id, OLD.basis, OLD.case_id, OLD.proposed_by, OLD.proposed_at)
     OR (OLD.approved_by IS NOT NULL AND (NEW.approved_by, NEW.approved_at, NEW.change_id) IS DISTINCT FROM (OLD.approved_by, OLD.approved_at, OLD.change_id))
     OR (NEW.state <> OLD.state AND NOT ((OLD.state, NEW.state) IN (('PROPOSED','APPROVED'), ('PROPOSED','REFUSED_HOLD'), ('APPROVED','REFUSED_HOLD'),
                                                                    ('APPROVED','DONE')))) THEN
    RAISE EXCEPTION 'suci: an erasure request only moves forward, once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NOT three_people(NEW.proposed_by, NEW.approved_by, NULL) THEN
    RAISE EXCEPTION 'suci: the proposer, the approver and the destroyer are three different people' USING ERRCODE = 'check_violation';
  END IF;
  IF NEW.approved_by IS NOT NULL AND OLD.approved_by IS NULL
     AND NOT EXISTS (SELECT 1 FROM admin_changes c WHERE c.change_id = NEW.change_id AND c.decided_by = NEW.approved_by) THEN
    RAISE EXCEPTION 'suci: the approver is the person who approved the change' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER erasure_requests_check BEFORE INSERT OR UPDATE OR DELETE ON erasure_requests FOR EACH ROW EXECUTE FUNCTION erasure_requests_check();
CREATE TRIGGER erasure_requests_no_truncate BEFORE TRUNCATE ON erasure_requests FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- The Editions a request erases, each destroyed once, with its certificate, by a third person, never under a hold.
CREATE TABLE erasure_request_cards (
  request_id      UUID NOT NULL REFERENCES erasure_requests(request_id),
  card_id         UUID NOT NULL REFERENCES catalog_cards(card_id),
  state           TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','DESTROYED','FAILED')),
  destroyed_by    TEXT REFERENCES principals(principal_id),
  destroyed_at    TIMESTAMPTZ,
  certificate_id  UUID REFERENCES destruction_certificates(certificate_id),
  failure         TEXT,
  PRIMARY KEY (request_id, card_id),
  CONSTRAINT erasure_request_cards_destroyed CHECK ((state = 'DESTROYED') = (destroyed_at IS NOT NULL) AND (destroyed_at IS NULL) = (destroyed_by IS NULL)
                                                    AND (state = 'DESTROYED') = (certificate_id IS NOT NULL)),
  CONSTRAINT erasure_request_cards_failure CHECK ((state <> 'FAILED' OR failure IS NOT NULL) AND (failure IS NULL OR failure ~ '^[a-z][a-z0-9.-]{0,63}$')));
CREATE INDEX erasure_request_cards_card ON erasure_request_cards (card_id);
CREATE FUNCTION erasure_request_cards_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE r erasure_requests;
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: an erasure''s Editions are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.state <> 'PENDING' THEN
      RAISE EXCEPTION 'suci: an erased Edition starts PENDING' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.request_id, NEW.card_id) IS DISTINCT FROM (OLD.request_id, OLD.card_id) OR OLD.state = 'DESTROYED'
     OR (NEW.state <> OLD.state AND NOT ((OLD.state, NEW.state) IN (('PENDING','DESTROYED'), ('PENDING','FAILED'), ('FAILED','DESTROYED')))) THEN
    RAISE EXCEPTION 'suci: an erased Edition is destroyed once' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF NEW.state = 'DESTROYED' THEN
    SELECT * INTO r FROM erasure_requests WHERE request_id = NEW.request_id;
    IF r.state <> 'APPROVED' THEN
      RAISE EXCEPTION 'suci: only an approved erasure destroys' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NOT three_people(r.proposed_by, r.approved_by, NEW.destroyed_by) THEN
      RAISE EXCEPTION 'suci: the proposer, the approver and the destroyer are three different people' USING ERRCODE = 'check_violation';
    END IF;
    IF NOT cards_shredded(ARRAY[NEW.card_id]) THEN
      IF card_held(NEW.card_id) THEN
        RAISE EXCEPTION 'suci: refused: under legal hold' USING ERRCODE = 'insufficient_privilege';
      END IF;
      RAISE EXCEPTION 'suci: an Edition is marked destroyed only after its key is destroyed' USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM destruction_certificates d WHERE d.certificate_id = NEW.certificate_id AND d.card_id = NEW.card_id) THEN
      RAISE EXCEPTION 'suci: the certificate is of this Edition' USING ERRCODE = 'check_violation';
    END IF;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER erasure_request_cards_check BEFORE INSERT OR UPDATE OR DELETE ON erasure_request_cards FOR EACH ROW EXECUTE FUNCTION erasure_request_cards_check();
CREATE TRIGGER erasure_request_cards_no_truncate BEFORE TRUNCATE ON erasure_request_cards FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Review workflows (F-WF-01, ruling 9): review rides the Hold Shelf. A definition is JSON of at most five steps, each a permission at the
-- node and a count of people; no script and no condition language. Versioned and hashed (sha256 of the steps as PostgreSQL prints them);
-- append-only; a run keeps the version it started on. The built-in one: review, then approve.
-- Whether a definition's steps are 1 to 5 objects of exactly {permission, people}, a permission's name and 1 to 5 people.
CREATE FUNCTION workflow_steps_ok(steps JSONB) RETURNS BOOLEAN LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
  SELECT jsonb_typeof(steps) = 'array' AND jsonb_array_length(CASE WHEN jsonb_typeof(steps) = 'array' THEN steps ELSE '[]' END) BETWEEN 1 AND 5
     AND NOT EXISTS (SELECT 1 FROM jsonb_array_elements(CASE WHEN jsonb_typeof(steps) = 'array' THEN steps ELSE '[]' END) s
                      WHERE jsonb_typeof(s) <> 'object'
                         OR (SELECT array_agg(k ORDER BY k) FROM jsonb_object_keys(CASE WHEN jsonb_typeof(s) = 'object' THEN s ELSE '{}' END) k)
                            IS DISTINCT FROM ARRAY['people','permission']
                         OR jsonb_typeof(s -> 'permission') IS DISTINCT FROM 'string' OR (s ->> 'permission') !~ '^[a-z]+(\.[a-z]+)+$'
                         OR jsonb_typeof(s -> 'people') IS DISTINCT FROM 'number' OR (s ->> 'people') !~ '^[1-5]$')
$$;
CREATE TABLE workflow_definitions (
  definition_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  code          TEXT NOT NULL CHECK (code ~ '^[a-z][a-z0-9-]{0,39}$'),
  version       INT NOT NULL CHECK (version > 0),
  steps         JSONB NOT NULL CONSTRAINT workflow_definitions_steps CHECK (workflow_steps_ok(steps)),
  sha256        TEXT NOT NULL,
  created_by    TEXT NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (code, version),
  CONSTRAINT workflow_definitions_sha CHECK (sha256 = encode(sha256(convert_to(steps::text, 'UTF8')), 'hex')));
CREATE FUNCTION workflow_definitions_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM jsonb_array_elements(NEW.steps) s WHERE NOT EXISTS (SELECT 1 FROM permissions p WHERE p.permission = s ->> 'permission')) THEN
    RAISE EXCEPTION 'suci: a workflow step names a permission of the schema' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER workflow_definitions_check BEFORE INSERT ON workflow_definitions FOR EACH ROW EXECUTE FUNCTION workflow_definitions_check();
CREATE TRIGGER workflow_definitions_append_only BEFORE UPDATE OR DELETE ON workflow_definitions FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER workflow_definitions_no_truncate BEFORE TRUNCATE ON workflow_definitions FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
INSERT INTO workflow_definitions (code, version, steps, sha256, created_by)
  SELECT 'review-approve', 1, s, encode(sha256(convert_to(s::text, 'UTF8')), 'hex'), 'suci'
    FROM (SELECT '[{"permission": "content.curate", "people": 1}, {"permission": "holdshelf.release", "people": 1}]'::jsonb AS s) x;

-- A workflow bound at a node (workflow.bind, maker-checker): an Edition acquired under it is held with reason REVIEW. Bitemporal, close-only.
CREATE TABLE workflow_bindings (
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  definition_id UUID NOT NULL REFERENCES workflow_definitions(definition_id),
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  set_by        TEXT NOT NULL REFERENCES principals(principal_id),
  change_id     UUID NOT NULL REFERENCES admin_changes(change_id),
  PRIMARY KEY (node_id, tx_from),
  CHECK (valid_to IS NULL OR valid_to > valid_from),
  CHECK (tx_to IS NULL OR tx_to > tx_from));
CREATE UNIQUE INDEX workflow_bindings_current ON workflow_bindings (node_id) WHERE tx_to IS NULL;
CREATE TRIGGER workflow_bindings_close_only BEFORE UPDATE OR DELETE ON workflow_bindings FOR EACH ROW EXECUTE FUNCTION only_close_in_tx_time();
CREATE TRIGGER workflow_bindings_no_truncate BEFORE TRUNCATE ON workflow_bindings FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- One run per held Edition, on the version it started with. step: the step waiting (0 first). Each step makes review.step tasks; the last
-- approval releases the Edition (RELEASED). A rejection takes one sealed sentence and leaves the Edition held. The author (its acquirer) is
-- neither reviewer nor approver, and nobody approves two steps of one run (same_person: an agent and its sponsor are one). A shred empties the
-- note; the row stays.
CREATE TABLE workflow_runs (
  run_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id       UUID UNIQUE NOT NULL REFERENCES catalog_cards(card_id),
  definition_id UUID NOT NULL REFERENCES workflow_definitions(definition_id),
  author        TEXT NOT NULL REFERENCES principals(principal_id),
  step          INT NOT NULL DEFAULT 0 CHECK (step >= 0 AND step < 5),
  state         TEXT NOT NULL DEFAULT 'OPEN' CHECK (state IN ('OPEN','APPROVED','REJECTED','WITHDRAWN')),
  started_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at   TIMESTAMPTZ,
  finished_by   TEXT REFERENCES principals(principal_id),
  note_enc      BYTEA,
  key_enc       BYTEA,
  shredded_at   TIMESTAMPTZ,
  CONSTRAINT workflow_runs_finished CHECK ((state = 'OPEN') = (finished_at IS NULL) AND (finished_at IS NULL) = (finished_by IS NULL)),
  CONSTRAINT workflow_runs_sealed CHECK ((note_enc IS NULL) = (key_enc IS NULL) AND (note_enc IS NULL OR state = 'REJECTED')),
  CONSTRAINT workflow_runs_note CHECK (state <> 'REJECTED' OR note_enc IS NOT NULL OR shredded_at IS NOT NULL),
  CONSTRAINT workflow_runs_shredded CHECK (shredded_at IS NULL OR note_enc IS NULL));
CREATE FUNCTION workflow_runs_check() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF TG_OP = 'DELETE' THEN
    RAISE EXCEPTION 'suci: workflow runs are never deleted' USING ERRCODE = 'insufficient_privilege';
  END IF;
  IF TG_OP = 'INSERT' THEN
    IF NEW.state <> 'OPEN' OR NEW.step <> 0 OR num_nonnulls(NEW.finished_at, NEW.finished_by, NEW.note_enc, NEW.shredded_at) > 0 THEN
      RAISE EXCEPTION 'suci: a workflow run starts OPEN at its first step' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
  END IF;
  IF (NEW.run_id, NEW.card_id, NEW.definition_id, NEW.author, NEW.started_at) IS DISTINCT FROM (OLD.run_id, OLD.card_id, OLD.definition_id, OLD.author, OLD.started_at)
     OR (OLD.state <> 'OPEN' AND (to_jsonb(NEW) - 'note_enc' - 'key_enc' - 'shredded_at') <> (to_jsonb(OLD) - 'note_enc' - 'key_enc' - 'shredded_at'))
     OR (NEW.step <> OLD.step AND NEW.step <> OLD.step + 1)
     OR (OLD.shredded_at IS NOT NULL AND NEW.shredded_at IS DISTINCT FROM OLD.shredded_at)
     OR (OLD.note_enc IS NOT NULL AND NEW.note_enc IS NOT NULL AND (NEW.note_enc, NEW.key_enc) IS DISTINCT FROM (OLD.note_enc, OLD.key_enc))
     OR (OLD.note_enc IS NOT NULL AND NEW.note_enc IS NULL AND NEW.shredded_at IS NULL) THEN
    RAISE EXCEPTION 'suci: a workflow run moves a step at a time, finishes once, and only a shred empties it' USING ERRCODE = 'insufficient_privilege';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER workflow_runs_check BEFORE INSERT OR UPDATE OR DELETE ON workflow_runs FOR EACH ROW EXECUTE FUNCTION workflow_runs_check();
CREATE TRIGGER workflow_runs_no_truncate BEFORE TRUNCATE ON workflow_runs FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- Who approved each step of a run. A person (never an agent or a service), not the author, and nobody twice in one run.
CREATE TABLE workflow_approvals (
  run_id        UUID NOT NULL REFERENCES workflow_runs(run_id),
  step          INT NOT NULL CHECK (step >= 0 AND step < 5),
  principal_id  TEXT NOT NULL REFERENCES principals(principal_id),
  at            TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (run_id, step, principal_id));
CREATE FUNCTION workflow_approvals_check() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE r workflow_runs;
BEGIN
  SELECT * INTO r FROM workflow_runs WHERE run_id = NEW.run_id FOR SHARE;
  IF r.state <> 'OPEN' OR r.step <> NEW.step THEN
    RAISE EXCEPTION 'suci: only the waiting step of an open run is approved' USING ERRCODE = 'check_violation';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM principals p WHERE p.principal_id = NEW.principal_id AND p.kind = 'USER') THEN
    RAISE EXCEPTION 'suci: a person approves a step' USING ERRCODE = 'check_violation';
  END IF;
  IF same_person(NEW.principal_id, r.author)
     OR EXISTS (SELECT 1 FROM workflow_approvals a WHERE a.run_id = NEW.run_id AND same_person(a.principal_id, NEW.principal_id)) THEN
    RAISE EXCEPTION 'suci: the author approves nothing, and nobody approves twice' USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER workflow_approvals_check BEFORE INSERT ON workflow_approvals FOR EACH ROW EXECUTE FUNCTION workflow_approvals_check();
CREATE TRIGGER workflow_approvals_append_only BEFORE UPDATE OR DELETE ON workflow_approvals FOR EACH ROW EXECUTE FUNCTION refuse_change();
CREATE TRIGGER workflow_approvals_no_truncate BEFORE TRUNCATE ON workflow_approvals FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- The shred rule (S17 §0): for these cards, deletes their DSAR hits, empties the notes of their disposition items and workflow runs, and
-- empties the S17 tasks about them (an open one is dismissed, closed_why SHREDDED). Their certificates, disposition items and the matters
-- stay: they are the proof. Returns how many rows it changed. Called by PgEditionKeys.eraseDerived, in the shred's own transaction, after the
-- key is destroyed or the SHREDDED event written (dsar_hits_check and disposition_items_check let the emptying through only then).
-- Every S17 row that carries a change carries an approved change of its own kind (L3 of the S17 review). dsar_cases checks its own, on
-- opening (its change is proposed with the case); disposition_items and erasure_requests also name the change's approver as theirs.
CREATE TRIGGER wall_states_change BEFORE INSERT OR UPDATE ON wall_states FOR EACH ROW EXECUTE FUNCTION records_change_check('wall.close');
CREATE TRIGGER wall_nodes_change BEFORE INSERT OR UPDATE ON wall_nodes FOR EACH ROW EXECUTE FUNCTION records_change_check('wall.node.remove');
CREATE TRIGGER wall_insiders_change BEFORE INSERT OR UPDATE ON wall_insiders FOR EACH ROW EXECUTE FUNCTION records_change_check('wall.insider.add', 'wall.open');
CREATE TRIGGER legal_matters_change BEFORE INSERT OR UPDATE ON legal_matters FOR EACH ROW EXECUTE FUNCTION records_change_check('matter.release');
CREATE TRIGGER retention_schedules_change BEFORE INSERT OR UPDATE ON retention_schedules FOR EACH ROW EXECUTE FUNCTION records_change_check('retention.schedule.set');
CREATE TRIGGER retention_bindings_change BEFORE INSERT OR UPDATE ON retention_bindings FOR EACH ROW EXECUTE FUNCTION records_change_check('retention.bind');
CREATE TRIGGER workflow_bindings_change BEFORE INSERT OR UPDATE ON workflow_bindings FOR EACH ROW EXECUTE FUNCTION records_change_check('workflow.bind');
CREATE TRIGGER disposition_items_change BEFORE INSERT OR UPDATE ON disposition_items FOR EACH ROW EXECUTE FUNCTION records_change_check('disposition.approve');
CREATE TRIGGER erasure_requests_change BEFORE INSERT OR UPDATE ON erasure_requests FOR EACH ROW EXECUTE FUNCTION records_change_check('erasure.approve');

CREATE FUNCTION records_forget(cards UUID[]) RETURNS INT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n INT; total INT := 0;
BEGIN
  DELETE FROM dsar_hits h WHERE h.card_id = ANY (cards);
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('dsar_hits', n);
  UPDATE disposition_items d SET note_enc = NULL, key_enc = NULL WHERE d.card_id = ANY (cards) AND d.note_enc IS NOT NULL;
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('disposition_items', n);
  UPDATE workflow_runs r SET note_enc = NULL, key_enc = NULL, shredded_at = now() WHERE r.card_id = ANY (cards) AND r.shredded_at IS NULL;
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('workflow_runs', n);
  UPDATE tasks t SET detail = NULL, note_enc = NULL, key_enc = NULL, shredded_at = now(),
         state = CASE WHEN t.state = 'OPEN' THEN 'DISMISSED' ELSE t.state END,
         closed_at = coalesce(t.closed_at, now()), closed_why = coalesce(t.closed_why, 'SHREDDED')
   WHERE t.shredded_at IS NULL AND t.card_id = ANY (cards);
  GET DIAGNOSTICS n = ROW_COUNT;
  total := total + n;
  PERFORM shred_vacuum_ask('tasks', n);
  RETURN total;
END $$;

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- The change feed (Sprint 12, F-EVT-01): what the feed needs beside publication_log. The scope rule, the cursor and the event ids are the
-- server's (app/feed); these tables hold no event text, no title and no hash of content.

-- Retention (35 days by default, configurable): the log's oldest rows are pruned through this one function and no other way; a DELETE that does
-- not come through it is refused (publication_log_only_prune). It removes a prefix of positions only, up to the first row still inside the
-- retention, so what remains has no new gap a cursor would have to wait out. It keeps at least a day whatever it is asked.
CREATE FUNCTION publication_log_prune(keep INTERVAL, most INT) RETURNS INT LANGUAGE plpgsql SECURITY DEFINER SET search_path = suci AS $$
DECLARE n INT; first_kept BIGINT;
BEGIN
  IF keep IS NULL OR keep < interval '1 day' THEN
    RAISE EXCEPTION 'suci: the change feed keeps at least one day' USING ERRCODE = 'invalid_parameter_value';
  END IF;
  SELECT min(position) INTO first_kept FROM publication_log WHERE at >= now() - keep;
  PERFORM set_config('suci.log_prune', pg_current_xact_id()::text, true);
  DELETE FROM publication_log WHERE position IN (SELECT position FROM publication_log
     WHERE at < now() - keep AND (first_kept IS NULL OR position < first_kept) ORDER BY position LIMIT greatest(most, 0));
  GET DIAGNOSTICS n = ROW_COUNT;
  PERFORM set_config('suci.log_prune', '', true);
  RETURN n;
END $$;
CREATE FUNCTION publication_log_only_prune() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF current_setting('suci.log_prune', true) = pg_current_xact_id()::text AND OLD.at < now() - interval '1 day' THEN
    RETURN OLD;
  END IF;
  RAISE EXCEPTION 'suci: the publication log is append-only; only publication_log_prune removes old rows' USING ERRCODE = 'insufficient_privilege';
END $$;
CREATE TRIGGER publication_log_only_prune BEFORE DELETE ON publication_log FOR EACH ROW EXECUTE FUNCTION publication_log_only_prune();

-- A subscription: whose it is (every call is still judged against what that principal may read now), where it looks (under_node_id, null:
-- everywhere they may read) and which kinds (null: all their audience's). key_enc is the subscription's own key, sealed by the server: event ids
-- are HMACs of positions under it, and cursors are sealed with it, so neither means anything outside this subscription. A webhook subscription
-- pushes to webhook_url; registering one is maker-checker (feed.webhook.create, change_id), for people and agents alike. delivered_position and
-- fencing_token are the webhook sender's progress, advanced only with a fencing token no older than the newest recorded.
CREATE TABLE feed_subscriptions (
  subscription_id    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  principal_id       TEXT NOT NULL REFERENCES principals(principal_id),
  under_node_id      UUID REFERENCES library_nodes(node_id),
  kinds              TEXT[],
  key_enc            BYTEA NOT NULL,
  mode               TEXT NOT NULL DEFAULT 'PULL' CHECK (mode IN ('PULL','WEBHOOK')),
  webhook_url        TEXT,
  webhook_secret_enc BYTEA,
  change_id          UUID REFERENCES admin_changes(change_id),
  state              TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE','PAUSED','CLOSED')),
  delivered_position BIGINT NOT NULL DEFAULT 0 CHECK (delivered_position >= 0),
  fencing_token      BIGINT NOT NULL DEFAULT 0,
  created_by         TEXT NOT NULL REFERENCES principals(principal_id),
  created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
  closed_at          TIMESTAMPTZ,
  CHECK (kinds IS NULL OR cardinality(kinds) > 0),
  CHECK ((mode = 'WEBHOOK') = (webhook_url IS NOT NULL)),
  CHECK ((mode = 'WEBHOOK') = (webhook_secret_enc IS NOT NULL)),
  CHECK ((mode = 'WEBHOOK') <= (change_id IS NOT NULL)),
  CHECK ((state = 'CLOSED') = (closed_at IS NOT NULL)));
CREATE INDEX feed_subscriptions_principal ON feed_subscriptions (principal_id) WHERE state <> 'CLOSED';
CREATE INDEX feed_subscriptions_webhooks ON feed_subscriptions (subscription_id) WHERE mode = 'WEBHOOK' AND state = 'ACTIVE';

-- Webhook deliveries in flight or dead, and nothing else: a delivered event leaves no row (the log and delivered_position say enough). A
-- delivery is retried for 24 hours, then DEAD until someone asks for it again.
CREATE TABLE feed_deliveries (
  subscription_id    UUID NOT NULL REFERENCES feed_subscriptions(subscription_id),
  position           BIGINT NOT NULL,
  state              TEXT NOT NULL DEFAULT 'IN_FLIGHT' CHECK (state IN ('IN_FLIGHT','DEAD')),
  attempts           INT NOT NULL DEFAULT 0 CHECK (attempts >= 0),
  first_attempt_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  next_attempt_at    TIMESTAMPTZ,
  last_status        INT,
  last_error         TEXT,
  PRIMARY KEY (subscription_id, position),
  CHECK ((state = 'IN_FLIGHT') = (next_attempt_at IS NOT NULL)));
CREATE INDEX feed_deliveries_due ON feed_deliveries (next_attempt_at) WHERE state = 'IN_FLIGHT';

-- The kinds that are not an Edition's or a window's, logged by the changing transaction (as publication_log_editions does): an ACL row, a
-- role assignment, a published ontology Edition, a model card approved, an exam run finished. One row per node, ontology, card or run a
-- statement touches.
CREATE FUNCTION publication_log_acl() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  INSERT INTO publication_log (kind, node_id) SELECT DISTINCT 'ACL_CHANGED', w.node_id FROM written w ORDER BY 2;
  RETURN NULL;
END $$;
CREATE TRIGGER library_acl_history_publication_log_ins AFTER INSERT ON library_acl_history REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_acl();
CREATE TRIGGER library_acl_history_publication_log_upd AFTER UPDATE ON library_acl_history REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_acl();

-- a role held at the empty path covers the whole installation: its row has no node
CREATE FUNCTION publication_log_roles() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  INSERT INTO publication_log (kind, node_id)
    SELECT DISTINCT 'ROLE_CHANGED', n.node_id FROM written w LEFT JOIN library_nodes n ON n.ltree_path = w.scope_path ORDER BY 2;
  RETURN NULL;
END $$;
CREATE TRIGGER role_assignments_publication_log_ins AFTER INSERT ON role_assignments REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_roles();
CREATE TRIGGER role_assignments_publication_log_upd AFTER UPDATE ON role_assignments REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_roles();

CREATE FUNCTION publication_log_ontologies() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  INSERT INTO publication_log (kind, subject) SELECT DISTINCT 'ONTOLOGY_PUBLISHED', w.ontology_iri FROM written w ORDER BY 2;
  RETURN NULL;
END $$;
CREATE TRIGGER ontology_editions_publication_log AFTER INSERT ON ontology_editions REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_ontologies();

CREATE FUNCTION publication_log_model_cards() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  INSERT INTO publication_log (kind, subject)
    SELECT 'MODEL_CARD_APPROVED', a.model_card_id::text FROM after_rows a JOIN before_rows b ON b.model_card_id = a.model_card_id
     WHERE a.state = 'APPROVED' AND b.state <> 'APPROVED' ORDER BY 2;
  RETURN NULL;
END $$;
CREATE TRIGGER model_cards_publication_log AFTER UPDATE ON model_cards REFERENCING OLD TABLE AS before_rows NEW TABLE AS after_rows
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_model_cards();

CREATE FUNCTION publication_log_exams() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    INSERT INTO publication_log (kind, subject) SELECT 'EXAM_COMPLETED', w.run_id::text FROM written w WHERE w.finished_at IS NOT NULL ORDER BY 2;
  ELSE
    INSERT INTO publication_log (kind, subject) SELECT 'EXAM_COMPLETED', w.run_id::text FROM written w JOIN before_rows b ON b.run_id = w.run_id
       WHERE w.finished_at IS NOT NULL AND b.finished_at IS NULL ORDER BY 2;
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER exam_runs_publication_log_ins AFTER INSERT ON exam_runs REFERENCING NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_exams();
CREATE TRIGGER exam_runs_publication_log_upd AFTER UPDATE ON exam_runs REFERENCING OLD TABLE AS before_rows NEW TABLE AS written
  FOR EACH STATEMENT EXECUTE FUNCTION publication_log_exams();

CREATE TRIGGER model_cards_no_truncate BEFORE TRUNCATE ON model_cards FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();
CREATE TRIGGER exam_runs_no_truncate BEFORE TRUNCATE ON exam_runs FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Cluster (F-OPS-04, §8.16): coordination through PostgreSQL alone

CREATE TABLE cluster_members (
  node_id        TEXT PRIMARY KEY,
  address        TEXT NOT NULL,
  version        TEXT NOT NULL,
  started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  heartbeat_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  ready          BOOLEAN NOT NULL DEFAULT FALSE);

-- Singleton jobs: one holder per lease; the fencing token only ever grows, so a stale holder's writes are refused
CREATE SEQUENCE fencing_token_seq AS BIGINT;
CREATE TABLE cluster_leases (
  lease_name     TEXT PRIMARY KEY,                   -- e.g. merkle-seal, retention-sweep, graph-writer, outbox-relay-3
  holder         TEXT REFERENCES cluster_members(node_id) ON DELETE SET NULL,
  fencing_token  BIGINT NOT NULL DEFAULT nextval('fencing_token_seq'),
  expires_at     TIMESTAMPTZ NOT NULL);

-- Shared work: claimed with SELECT ... FOR UPDATE SKIP LOCKED; a dead node's claims expire and return to the queue
CREATE TABLE work_queue (
  work_id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  kind           TEXT NOT NULL,                      -- e.g. dock.extract, graph.apply, reindex, exam.run, feed.sweep; S13: shelf.backfill,
                                                     -- shelf.expire, shelf.recompile, tier3.reextract; S14: librarian.expire;
                                                     -- S15: search.reembed (a model's vectors written beside the one in use);
                                                     -- S16: diff.compute (a pair of Editions), ripple.run (one published Edition);
                                                     -- S17: retention.sweep (under the lease retention-sweep), dsar.search (one case),
                                                     -- disposition.destroy (one approved item or erased Edition)
  partition_key  TEXT,                               -- work with the same key runs in order (e.g. a Stack, the graph)
  payload        JSONB NOT NULL,
  state          TEXT NOT NULL DEFAULT 'READY' CHECK (state IN ('READY','CLAIMED','DONE','FAILED')),
  attempts       INT NOT NULL DEFAULT 0,
  claimed_by     TEXT,
  claim_expires  TIMESTAMPTZ,
  available_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at    TIMESTAMPTZ,
  error          TEXT);
CREATE INDEX work_queue_ready ON work_queue (kind, available_at, work_id) WHERE state = 'READY';
CREATE INDEX work_queue_claimed ON work_queue (claim_expires) WHERE state = 'CLAIMED';
-- A claim takes the oldest open work by work_id. Without this, that walk passes every DONE row first: about 85 ms a claim at 110,000 rows,
-- which held the Dock to 7 Editions/s in the Sprint 10 ingest check (67/s with it).
CREATE INDEX work_queue_open ON work_queue (work_id) WHERE state IN ('READY','CLAIMED');
-- The re-index sweep asks whether an Edition has such work already.
CREATE INDEX work_queue_indexing ON work_queue (partition_key, kind) WHERE kind IN ('reindex','embed');

-- Retries on another node take effect once: the result of each mutating call, by idempotency key
CREATE TABLE idempotency_keys (
  principal      TEXT NOT NULL,
  idem_key       TEXT NOT NULL,
  request_hash   TEXT NOT NULL,                      -- the same key with another request is refused
  node_id        TEXT,                               -- the node running it while status is null; a retry takes over when it is gone
  status         INT,
  response       JSONB,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (principal, idem_key));

-- Cache epochs: a change bumps the epoch and NOTIFYs every node; a node checks the epoch on read
CREATE TABLE cache_epochs (
  cache_name     TEXT PRIMARY KEY,                   -- see Epochs.java: one map of every epoch and the tables it follows
  epoch          BIGINT NOT NULL DEFAULT 1);
INSERT INTO cache_epochs (cache_name) VALUES ('acl'), ('library-card-scope'), ('ontology'), ('graph-bulk'), ('llm-policy'), ('kg-routes'), ('models'), ('shelves'),
  ('embed-model'), ('embed-policy'), ('walls');

-- Bumps an epoch once per transaction (a SCIM bulk change of a thousand statements updates the row once) and announces it on suci_epoch at
-- commit. The row lock is held until the transaction ends, so changes that bump the same epoch commit one after another (LIMITS.md).
CREATE FUNCTION bump_epoch(name TEXT) RETURNS BIGINT LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE e BIGINT; mark TEXT := 'suci.epoch_' || replace(name, '-', '_'); tx TEXT := pg_current_xact_id()::text;
BEGIN
  IF current_setting(mark, true) = tx THEN
    SELECT epoch INTO e FROM cache_epochs WHERE cache_name = name;
    RETURN e;
  END IF;
  UPDATE cache_epochs SET epoch = epoch + 1 WHERE cache_name = name RETURNING epoch INTO e;
  IF e IS NULL THEN RAISE EXCEPTION 'suci: unknown cache %', name; END IF;
  PERFORM set_config(mark, tx, true);
  PERFORM pg_notify('suci_epoch', name || ':' || e);
  RETURN e;
END $$;

-- The epoch triggers (Sprint 10): whatever changes who may read what bumps its epochs in the same transaction, whoever writes it, so a cache
-- tagged with an older epoch is never used after the change commits. Statement-level: one bump per statement at most (and per transaction,
-- above). The epochs a trigger names are bumped in name order, so two transactions never wait for each other's epochs in a cycle.
-- library_nodes fires on a path change only, never on INSERT: a new node inherits by path and changes nobody's scope, and a bump per upload
-- would make every ingest wait on one row. A node move also rewrites rdf_graphs.ltree_path, which the Graph Lens's path cover reads, so it
-- bumps graph-bulk too. access_keys ignores last_used_at (written on every call), principals follow only active and sponsor.
-- The triggers' functions fix their own search_path: a trigger runs on the changing session's, and an operator's psql with qualified
-- names (suci.domain_kgs) would otherwise not find bump_epoch.
CREATE FUNCTION epochs_bump() RETURNS trigger LANGUAGE plpgsql SET search_path = suci AS $$
DECLARE n TEXT;
BEGIN
  FOR n IN SELECT a FROM unnest(TG_ARGV) a ORDER BY a COLLATE "C" LOOP
    PERFORM bump_epoch(n);
  END LOOP;
  RETURN NULL;
END $$;
DO $$
DECLARE t RECORD;
BEGIN
  FOR t IN SELECT * FROM (VALUES
      ('library_acl_history', 'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('role_assignments',    'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('role_permissions',    'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('roles',               'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('group_members',       'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('access_keys',         'INSERT OR UPDATE OF principal_id, expires_at, revoked_at, revoked_by OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('principals',          'UPDATE OF active, sponsor OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'''),
      ('library_nodes',       'UPDATE OF ltree_path', '''acl'', ''graph-bulk'', ''library-card-scope'''),
      ('domain_kgs',          'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''kg-routes'', ''library-card-scope'''),
      ('domain_routes',       'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''kg-routes'', ''library-card-scope'''),
      ('llm_policies',        'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'', ''llm-policy'''),
      ('ontology_bindings',   'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''ontology'''),
      ('ontology_editions',   'INSERT', '''ontology'''),
      ('model_cards',         'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''models'''),
      ('shelves',             'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''shelves'''),
      ('shelf_versions',      'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''shelves'''),
      ('shelf_members',       'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''shelves'''),
      ('shelf_shares',        'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''shelves'''),
      ('embed_models',        'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''embed-model'''),
      ('embed_model_in_use',  'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''embed-model'''),
      ('embed_policies',      'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''embed-policy'''),
      -- Sprint 17: a wall, its nodes, its insiders, a crossing and break-glass change the reader's scope. A crossing or a grant ending by its
      -- time changes no row, so a cached scope must also end by the earliest expires_at it read (WallScope.liveUntil); reviews bump nothing.
      ('wall_states',         'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'', ''walls'''),
      ('wall_nodes',          'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'', ''walls'''),
      ('wall_insiders',       'INSERT OR UPDATE OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'', ''walls'''),
      ('wall_crossings',      'INSERT OR UPDATE OF ended_at OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'', ''walls'''),
      ('break_glass_grants',  'INSERT OR UPDATE OF closed_at OR DELETE OR TRUNCATE', '''acl'', ''library-card-scope'', ''walls''')) AS x(tbl, events, epochs) LOOP
    EXECUTE format('CREATE TRIGGER %I AFTER %s ON %I FOR EACH STATEMENT EXECUTE FUNCTION epochs_bump(%s)',
                   t.tbl || '_epochs', t.events, t.tbl, t.epochs);
  END LOOP;
END $$;
-- A new Library is the one new node that changes someone's scope: a role held over the whole installation (the empty path) covers every
-- Library, so its holders reach the new one. A row trigger with a condition, because a statement trigger cannot see node_type and a
-- bump per new Wing, Stack or Volume would make every ingest wait on one row; bump_epoch still moves each epoch once per transaction.
CREATE TRIGGER library_nodes_library_epochs AFTER INSERT ON library_nodes FOR EACH ROW WHEN (NEW.node_type = 'LIBRARY')
  EXECUTE FUNCTION epochs_bump('acl', 'library-card-scope');

-- Progress streams (SSE): stored events, so a client resumes on any node from Last-Event-ID
CREATE TABLE progress_events (
  event_id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  stream         TEXT NOT NULL,                      -- e.g. dock:<acquisition id>
  at             TIMESTAMPTZ NOT NULL DEFAULT now(),
  body           JSONB NOT NULL);
CREATE INDEX progress_events_stream ON progress_events (stream, event_id);

-- Guard: the build fails (and rolls back) if anything was created in public
DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'public')
     OR EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace WHERE n.nspname = 'public')
     OR EXISTS (SELECT 1 FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace WHERE n.nspname = 'public') THEN
    RAISE EXCEPTION 'suci: objects were created in the public schema';
  END IF;
END $$;

COMMIT;
