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

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Schema identity: every node checks it on start (ready only when its build expects this version).
CREATE TABLE schema_info (
  singleton    BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
  version      TEXT NOT NULL,
  built_at     TIMESTAMPTZ NOT NULL DEFAULT now());
INSERT INTO schema_info (version) VALUES ('0.18.0');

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
  changed_at    TIMESTAMPTZ NOT NULL DEFAULT now());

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
  kind              TEXT NOT NULL,                    -- role.assign, acl.change, wall.change, retention.change, key.shred, ...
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
  action        TEXT NOT NULL,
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

-- The Hold Shelf (Sprint 8): an Edition the Dock's validate step refused (SHACL violations, a class no bound ontology declares, front matter
-- that cannot be read) waits here, unseen by readers (reader_edition needs PUBLISHED or RELEASED), until a curator validates it again,
-- releases it or withdraws it. At most one open hold per card. A row is evidence: once written, only the resolution (resolved_at,
-- resolution, resolved_by, together, with the note in the same change) may be filled in, once; and shredding the Edition (a SHREDDED event
-- first) empties report_ttl (the report quotes its content), keeping report_sha256 as the proof. Never deleted.
CREATE TABLE hold_shelf (
  hold_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id        UUID NOT NULL REFERENCES catalog_cards(card_id),
  held_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
  reason         TEXT NOT NULL CHECK (reason IN ('SHACL','UNKNOWN_CLASS','UNPARSEABLE')),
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
  PRIMARY KEY (card_id, tier, ordinal));
CREATE INDEX extractions_find ON extractions (kind, label);
-- Sprint 9: Tier 2 finds ENTITY mentions (label: the entity label asked for; value: {text, score}).
ALTER TABLE extractions DROP CONSTRAINT extractions_kind_check, ADD CONSTRAINT extractions_kind_check
  CHECK (kind IN ('FRONTMATTER','TABLE','IDENTIFIER','TERM','AMOUNT','ENTITY'));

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

-- (No materialised "current Edition" view: what a reader sees depends on who, when and what they knew, so it is always
-- answered by reader_edition() / edition_readable() and never cached in a view that could drift from the publication rule.)

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Chunks and vectors: several embedding models side by side
CREATE TABLE catalog_chunks (
  chunk_id       TEXT PRIMARY KEY,
  card_id        UUID NOT NULL REFERENCES catalog_cards(card_id),
  ltree_path     ltree NOT NULL,                      -- denormalised for ACL pushdown
  edition_graph  TEXT NOT NULL,
  heading        TEXT,
  content        TEXT NOT NULL);
CREATE INDEX catalog_chunks_path_gist ON catalog_chunks USING GIST (ltree_path);

CREATE TABLE chunk_vectors (
  chunk_id   TEXT NOT NULL REFERENCES catalog_chunks(chunk_id),
  model_id   TEXT NOT NULL,                           -- e.g. emb-v4; per model card
  embedding  vector NOT NULL,                         -- dimension fixed per model by a partial index (added with the model)
  PRIMARY KEY (chunk_id, model_id));

-- Facts as data
CREATE TABLE facts (
  fact_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  card_id      UUID NOT NULL REFERENCES catalog_cards(card_id),
  subject_uri  TEXT,
  predicate    TEXT NOT NULL,
  op           TEXT,
  value        NUMERIC,
  unit         TEXT,
  currency     TEXT,
  scope        JSONB,
  span_ref     TEXT NOT NULL);
CREATE INDEX facts_predicate ON facts (predicate, subject_uri);

-- ---------------------------------------------------------------------------------------------------------------------------------------
-- Shelves, Shelf members, ontology bindings: bitemporal, for the Time Machine
CREATE TABLE shelves (
  shelf_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  name          TEXT NOT NULL,
  owner         TEXT NOT NULL,
  kind          TEXT NOT NULL CHECK (kind IN ('SHELF','READING_ROOM','STUDY_TABLE','EXAM_ROOM')),
  definition    JSONB NOT NULL DEFAULT '{}',          -- members by node, by rule or by ontology; the ontology lens (F-SHELF-02)
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ);

CREATE TABLE shelf_members (
  shelf_id      UUID NOT NULL REFERENCES shelves(shelf_id),
  node_id       UUID NOT NULL REFERENCES library_nodes(node_id),
  pinned_card   UUID REFERENCES catalog_cards(card_id), -- null: follow the current Edition
  valid_from    TIMESTAMPTZ NOT NULL DEFAULT now(), valid_to TIMESTAMPTZ,
  tx_from       TIMESTAMPTZ NOT NULL DEFAULT now(), tx_to TIMESTAMPTZ,
  PRIMARY KEY (shelf_id, node_id, tx_from));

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
  slug          TEXT UNIQUE NOT NULL CHECK (slug ~ '^[a-z0-9][a-z0-9-]{0,62}$' AND slug <> 'mentions'),   -- mentions: Tier 2's own slices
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
--   EDITION: a card, no KG.  SHELF: no card, no KG.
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

-- A DOMAIN graph's KG, card and place are derived here from its IRI, never taken from the writer: urn:kg:<slug> or urn:kg:<slug>/<x> is the
-- KG's (a current one); a final segment that is a card id makes it that Edition's slice, placed at the Edition's Volume; anything else is
-- reference data, placed at the KG's node. So no writer can put a slice where a reader of another subtree would see it.
CREATE FUNCTION rdf_graphs_domain_place() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE kg RECORD; tail TEXT; held TEXT;
BEGIN
  IF NEW.tier <> 'DOMAIN' THEN
    RETURN NEW;
  END IF;
  SELECT tier INTO held FROM rdf_graphs WHERE iri = NEW.iri;
  IF held IS NOT NULL AND held <> 'DOMAIN' THEN       -- checked here: the tier checks run before ON CONFLICT could see it
    RAISE EXCEPTION 'suci: the graph % is a % graph, not a DOMAIN one', NEW.iri, held USING ERRCODE = 'check_violation';
  END IF;
  IF starts_with(NEW.iri, 'urn:kg:mentions/') THEN
    NEW.kg_id := NULL;
    tail := substr(NEW.iri, length('urn:kg:mentions/') + 1);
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
    RAISE EXCEPTION 'suci: a mention slice is named urn:kg:mentions/<card id>, not %', NEW.iri USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER rdf_graphs_domain_place BEFORE INSERT ON rdf_graphs FOR EACH ROW EXECUTE FUNCTION rdf_graphs_domain_place();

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
  kind           TEXT NOT NULL,                      -- e.g. dock.extract, graph.apply, reindex, stale-answer-recall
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
  cache_name     TEXT PRIMARY KEY,                   -- acl, library-card-scope, ontology
  epoch          BIGINT NOT NULL DEFAULT 1);
INSERT INTO cache_epochs (cache_name) VALUES ('acl'), ('library-card-scope'), ('ontology');

CREATE FUNCTION bump_epoch(name TEXT) RETURNS BIGINT LANGUAGE plpgsql AS $$
DECLARE e BIGINT;
BEGIN
  UPDATE cache_epochs SET epoch = epoch + 1 WHERE cache_name = name RETURNING epoch INTO e;
  IF e IS NULL THEN RAISE EXCEPTION 'suci: unknown cache %', name; END IF;
  PERFORM pg_notify('suci_epoch', name || ':' || e);
  RETURN e;
END $$;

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
