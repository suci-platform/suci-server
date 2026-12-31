<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci. Proprietary: see LICENSE. -->
# Configuration

Sūci manages its settings exactly as Drishti does. There are two programs, and each has its own configuration:

| Program | Bundled file | Local override (git-ignored) | Environment form | Argument form |
|---|---|---|---|---|
| Server (Java, port 19490) | `java/suci-app/src/main/resources/application.yaml` (inside the jar) | `application.local.yaml` in the install folder (`suci.home`) | `SUCI_CLUSTER_HEARTBEATSECONDS=2` (relaxed) or a named placeholder (`SUCI_DB_URL`) | `--suci.cluster.heartbeat-seconds=2` |
| Console (Python, port 19480) | `suci-ui/config/application.yaml` | `suci-ui/config/application.local.yaml` | `SUCI_CONSOLE__AUTH__RECHECK_SECONDS=5` | `--auth.recheck_seconds=5` |

Sūci uses the 19xxx ports; Drishti keeps 17480 (console), 17580 (QA console) and 18480 (server), so both can run on one machine.


Every limit Sūci enforces (sizes, lengths, depths, lifetimes, page sizes), and which of them you can change: [LIMITS.md](LIMITS.md).

## Precedence

Lowest to highest; a later layer wins. Both programs use the same order:

```
application.yaml  <  application.local.yaml  <  Admin override rows  <  settings files  <  environment variables  <  --arguments
```

- **Placeholders.** `${NAME:default}` in `application.yaml`: the first of an argument, a system property (so a settings file entry) or an
  environment variable named `NAME`, else the default. `${db.catalog.url:${SUCI_DB_URL:...}}` reads a named resource first, then the variable.
- **Admin override rows** are settings an administrator changed in Admin > Configuration and a second administrator approved
  (`config_overrides`, through `admin_changes`, four eyes). They are never a file. They replace the files' value but never a launch
  setting: a settings file, a `-D`, a variable or an argument still wins. Server keys (`suci.*`) are read at the next start; console keys
  (`console.*`) reach every console at its next start. A reset ends the row and the file's value holds again; earlier values are kept.
  A row may never set where the node or its database is, who may sign in, the profile, or any secret.
- **Settings files.** `-Dsuci.settings.file=/etc/suci/base.ini,/etc/suci/secrets.ini` (server) and `--settings` with the same paths
  (console). Full absolute paths only, never searched for; a later file wins; an explicit `-D` beats every file. One `key=value` per line;
  `#` and `;` start comments. A section with a dot (`[db.catalog]`) prefixes its keys; one without (`[roots]`) is a label. The server takes
  the `suci.*`, `db.*` and `lake.*` keys; the console takes the `console.*` keys (without the prefix) and the shared `suci.profile`.
  Examples: `config/settings.examples/{base,dev,secrets}.ini`.
- **Named resources.** `[db.catalog]` (url, user, password) moves the database; `[lake.editions]` (root) moves the lake.
- **Secrets** live only in `secrets.ini` (given last), the environment, or a file twin: `password-file=/run/secrets/db` (server,
  `<key>-file`) or `auth.token_secret_file=...` (console, `<key>_file`), whose first line is the secret. A key naming a password, secret,
  token, credential or key is shown as `••••` in the start's log and in Admin.

## Seeing what is in effect

`GET /api/v1/admin/settings` (an administrator) lists every `suci.*` setting with its value and where it came from: `argument`,
`settings file /etc/suci/base.ini`, `system property (-D)`, `environment`, `Admin override row`, `application.local.yaml`,
`application.yaml via environment SUCI_DB_URL`, or `application.yaml`. Secrets show as `••••`. The start's log lists each settings file
and its keys, secrets masked.

## The profile

`suci.profile` (`SUCI_PROFILE`; the console reads the same name from a shared settings file). Blank is development. `production` refuses
to start when sign-in is off, the token secret is short, the console's cookie is not HTTPS-only, the console names no server, or the
development administrator still signs in with its published password.

**Temporary space.** At start the server reads `temp_file_limit` for its database role. When it is `-1` (no ceiling) it logs a warning,
and the production profile refuses to start. Set a ceiling at deployment, as a superuser:
`ALTER ROLE <suci_app_role> SET temp_file_limit = '2GB';` (see LIMITS). To run production without one on purpose, set
`suci.database.allow-unlimited-temp-files=true` (`SUCI_DATABASE_ALLOW_UNLIMITED_TEMP_FILES`; default false): the server then starts,
warns, and `GET /api/v1/health/ready` lists the missing ceiling under `warnings` (the node stays UP).

**Statement parameters are never logged.** The DSAR search binds a data subject's names as statement parameters, so it does not run while
PostgreSQL may write parameters to its log: each search reads `log_parameter_max_length` and `log_parameter_max_length_on_error` and refuses,
with one sentence and the case left OPEN, unless both are `0`. Set it at deployment, as a superuser:
`ALTER ROLE <suci_app_role> SET log_parameter_max_length = 0;` (`log_parameter_max_length_on_error` is `0` by default). The waiting search
is tried again every 5 minutes without spending an attempt.

## The development administrator

On the first start with no account that has a password, the server creates **`suci-dev-admin`** with the password
**`suci-dev-admin123`** (as Drishti's `drishti-dev-admin`). It holds system-admin over the whole installation: every right at every node. Several nodes starting at once create it once. Change its password before any shared use. It is never created
under the production profile (`suci.identity.seed-admin`, `SUCI_SEED_ADMIN=false` to turn it off; `SUCI_SEED_USERNAME` and
`SUCI_SEED_PASSWORD` choose your own first administrator instead).

**An approval needs a second person.** Every grant, and every change that widens access, waits for someone who holds `change.approve` over its scope and is neither its proposer nor the person it concerns. The lone administrator therefore cannot get a first grant approved, so the same first start also creates **`suci-dev-approver`** (password **`suci-dev-approver123`**), who holds `compliance-officer` over the whole installation: that role carries `change.approve` everywhere, and it conflicts with nothing the administrator holds. It has no right to propose grants of its own. Turn it off with `suci.identity.seed-approver` (`SUCI_SEED_APPROVER=false`); `suci.identity.seed-approver-username`, `-password`, `-display-name` and `-roles` choose another.

**Before production.** The production profile refuses to start while any account a first start created still signs in with either published password (`suci-dev-admin123` or `suci-dev-approver123`). It checks every name the seed used, whatever the configuration called it (the audit log records each as `user.seeded`), as well as the two built-in names: change the passwords, or disable the accounts and name your own people. It warns at start when fewer than two active people hold `change.approve` over the whole installation (system-admin and compliance-officer count), because with one, whoever proposes a grant leaves no one else to approve it.

## The demo mark (S18)

`suci.demo` (`SUCI_DEMO`; default false) marks an installation that holds demo data: the pilot kit's Bank of Example. With it on, the
console shows "Demo data" on every page and in every export, `GET /api/v1/health/live` and `/ready` carry `"demo": true`, the sitemap shows
the tour (`/tour`), and the passwords the kit made for its demo people sign in. **The production profile refuses to start with it on**, in one
sentence. An installation that signs in through an OpenID Connect provider (`suci.auth.oidc.enabled`) refuses the demo accounts.

- Demo passwords are made only by `POST /api/v1/admin/people/{id}/demo-password` (role.assign over the installation, active people only,
  under the mark): the server makes a random 24-character password, marks it demo (`principal_passwords.demo`, schema 0.30.0) and returns it
  once with `Cache-Control: no-store`. It is never logged and never in an audit line (`principal.demo-password` records who and for whom).
  Without the mark the door answers 404, and a demo password does not sign in at all: the same answer and the same work as an unknown name.
  Any later ordinary password change clears the mark.
- `GET /api/v1/auth/demo-people` (the console's service identity, under the mark) lists each demo person's id, name and roles for the
  sign-in page. It never lists a password.
- The kit starts the server for its first time with `SUCI_IDENTITY_SEED_PASSWORD` and `SUCI_IDENTITY_SEED_APPROVER_PASSWORD` set to random
  values, so no account of a pilot installation ever answers to a published password.

**Bootstrap order.**

1. Start once *outside* production on the new database, with your own names and passwords (`SUCI_SEED_USERNAME`, `SUCI_SEED_PASSWORD`, `suci.identity.seed-approver-username` and `-password`). The first administrator and the first approver are created together, in one transaction, or neither is.
2. Sign in as the administrator. Add the real people, and propose their grants: at least two system administrators and two people who hold `change.approve` over the whole installation. The first approver approves.
3. Disable the seeded accounts, or change their passwords, then restart under `suci.profile=production`.

A database first started *under production* seeds nobody, and the server starts with no account that has a password (it warns that there are no administrators and no approvers). Nobody can sign in with a password until step 1 has run. Stop the server, start it once outside production as in step 1 (the seed runs because still no account has a password), then carry on from step 2.

## Sign-in with Microsoft Entra ID (or any OpenID Connect provider)

Sūci Server does the whole check; the console only carries the person to the provider and back. The flow is the authorization code
flow with PKCE. The server makes the state, the nonce and the PKCE verifier and keeps them in the catalogue (`oidc_logins`, single use,
ten minutes), so any node may finish what another began. It exchanges the code itself and accepts the ID token only if:
- it is signed RS256, RS384 or RS512 by a key the provider publishes (keys are fetched again, at most once a minute, when a new key id appears);
- its issuer is the configured one and its audience is this application;
- it is current, and carries the nonce made for this sign-in;
- it reports multi-factor sign-in (`amr` includes `mfa`), unless `require-mfa` is false (the production profile refuses that).

The console ties the sign-in to the browser that started it (a signed cookie holding the state), so a link with someone else's code
cannot sign a person in. Every sign-in, refused or not, is in the audit log.

**Who may sign in.** A person is found by the provider's id for them (`subject-claim`) in `principals.external_id`. Someone the
installation does not know is refused with their provider id, which an administrator records against their account; with
`create-unknown: true` they get a new account with no role instead. **Groups:** the ids in the group claim are matched to group
principals' `external_id`; at each sign-in the person's claim-given memberships are made to match (joined and left, with history),
and memberships from SCIM or made by hand are never touched. Grant roles to the groups and people follow.

### Setting up Entra ID

1. In the Entra admin centre, **App registrations > New registration**: a name (Sūci), single tenant, and the **Web** redirect URI
   `https://<your console>/login/oidc/callback`.
2. **Certificates & secrets > New client secret**; keep its value for `client-secret` (in `secrets.ini`, or a mounted file).
3. **Token configuration > Add groups claim** (security groups, as Group ID) if groups should give access; **Add optional claim > ID >
   amr** so the token reports how the person signed in.
4. Enforce multi-factor sign-in with a **Conditional Access** policy for the application.
5. For each person (and group) in Sūci, set `external_id` to their Entra **Object ID** (the `oid` claim; SCIM provisioning will do this
   in Release 2).

```ini
# base.ini
[suci.auth.oidc]
enabled=true
label=Microsoft Entra ID
issuer=https://login.microsoftonline.com/<tenant id>/v2.0
client-id=<application (client) id>
redirect-uri=https://suci.bank.example/login/oidc/callback
subject-claim=oid

# secrets.ini
[suci.auth.oidc]
client-secret=<the client secret>
```

Okta, Ping and others work the same way with their issuer, client id and secret; keep `subject-claim=sub` unless they say otherwise.
The settings, all under `suci.auth.oidc.`: `enabled`, `label`, `issuer`, `client-id`, `client-secret` (or `client-secret-file`),
`redirect-uri`, `scopes` (`openid profile email`), `subject-claim` (`sub`), `username-claim` (`preferred_username`), `name-claim` (`name`),
`groups-claim` (`groups`), `require-mfa` (`true`), `create-unknown` (`false`), `login-seconds` (`600`). They can never be changed by an
Admin override row (sign-in is a launch setting).

## Editions: the lake, signing and keys

An Edition is published with `POST /api/v1/editions?volume=<Call Number>` (the request body is the document; its `Content-Type` is kept)
by anyone holding `content.write` at the Volume. Optional parameters: `fileName`, `effectiveAt` and `expiresAt` (ISO-8601 instants),
`classification` (`PUBLIC`, `INTERNAL`, `CONFIDENTIAL`, `RESTRICTED`; default `INTERNAL`), `encrypt` (counts only where the node's
policy is OPTIONAL), `personalData=true` with `subject=<data subject>` (always encrypted, with that person's key). The server:

1. decides the protection from the node's encryption policy (REQUIRED unless a node says otherwise);
2. hashes the document (SHA-256) and, under ENVELOPE, seals it with a new AES-256-GCM data key bound to the Edition's name;
3. signs a manifest (Call Number, version, both hashes, size, protection, key, window, classification, who acquired it) with this node's
   key: **ML-DSA-65 and Ed25519**, both required;
4. appends the Edition to its Library's `suci_editions` table in the lake (`<lake root>/library-<id>/suci_editions`, Delta or Iceberg) and
   records its card with the lake version, alone in the cluster for that Library (a PostgreSQL advisory lock), so versions never collide.

`GET /api/v1/editions?volume=` lists the cards (readers: the Edition in effect; curators: every one). `GET /api/v1/editions/{card}/content`
serves the document only after every check passes again (signature, card against manifest, lake row against card, stored and opened
hashes): a failure is refused (`SUC-5001`), a crypto-shredded Edition is `410 Gone`. `GET /api/v1/editions/{card}/verify` reports each
check; an auditor (`audit.read`) verifies without the document being opened.

| Setting | Default | Meaning |
|---|---|---|
| `suci.keys.dir` (`SUCI_KEYS_DIR`) | `<suci.home>/keys` | Development key files: LOCAL master keys (`<ref>.key`) and each node's signing key (`signing-<node>.key`). **Every node of a cluster must see the same folder.** Owner-only files. |
| `suci.keys.seed-ring` | `true` | Outside production, on first start, a LOCAL key ring `dev-local` over the whole installation |
| `suci.editions.max-bytes` | `16777216` | The largest Edition accepted (larger: `413`) |
| `suci.editions.work-dir` | `<suci.home>/work` | Local folder for files handed to the lake (each node uses its own subfolder, swept at start) |

**Production.** LOCAL master keys and key-file signing are the stand-ins for the bank's KMS or HSM: production starts with them but
warns. A ring whose provider is `KMS` or `HSM` is refused by name until the adapters (AWS KMS, Azure Key Vault, Google Cloud KMS,
PKCS#11) arrive; it is never silently treated as local. Keep `suci.keys.dir` on storage only the server's user can read, and back it up:
**losing a master key makes every Edition it wraps unreadable**.

## The Receiving Dock

Every Edition arrives through the Dock (`POST /api/v1/acquisitions`, the same as `POST /api/v1/editions`). The saga's steps are
**authorize, resolve, commit, extract, validate, graph, index, publish**. Authorize and commit happen on arrival (the lake commit is
the point of truth); extract and publish are work in the shared queue that any node takes; resolve (Sprint 7), validate and graph
(Sprint 8) and index (Sprint 11) are shown as planned. A step done is recorded once (`saga_steps`) with its results and the next step's
work, so a node that crashes mid-step loses nothing and nothing is done twice; a claimed step whose node stopped returns to the queue
after `claim-seconds`.

`GET /api/v1/acquisitions` (yours; `?volume=` for a Volume where you hold content.write), `GET /api/v1/acquisitions/{id}` (each step,
done, waiting or planned), `GET /api/v1/acquisitions/{id}/events` (JSON, or `text/event-stream` to follow it live; resume with
`Last-Event-ID` on any node), `GET /api/v1/editions/{card}/extracts` (what Tier 1 found, with the same reach as the content).

**Tier 1** reads text documents (Markdown, plain text, CSV, JSON, YAML, and the text layer of PDFs; other formats are skipped): front matter, Markdown tables,
identifiers whose check digits hold (LEI, ISIN, IBAN; BIC where the text names it; the bank's control ids), dictionary terms
(Aho-Corasick, longest match, whole words) and money amounts. The same document always gives the same result (its SHA-256 is in the
extract step's detail). Measured: about 3,700 pages a second on one thread and 34,000 on 24 cores.

| Setting | Default | Meaning |
|---|---|---|
| `suci.dock.workers` | `4` | Virtual threads on this node taking Dock steps (0: none) |
| `suci.dock.poll-millis` | `1000` | How often idle workers look for work queued by other nodes (work queued here wakes them at once) |
| `suci.dock.claim-seconds` | `120` | A claimed step not finished by then returns to the queue |
| `suci.dock.max-attempts` | `5` | Tries before an acquisition fails (an Edition failing its checks fails at once) |
| `suci.dock.control-ids` | `\b(?:CTRL\|CTL\|KC)-\d{2,6}\b` | The bank's control-id pattern |
| `suci.dock.terms-file` | | More Tier 1 terms: `term<TAB>concept` lines |
| `suci.dock.pdf.max-pages` | `2000` | A PDF with more pages is skipped |
| `suci.dock.pdf.max-chars` | `10000000` | A PDF with more characters of text is skipped |
| `suci.dock.pdf.heap-mb` | `256` | Heap of the process that reads one PDF (32 to 4096); one that needs more is skipped |
| `suci.dock.pdf.seconds` | `30` | Time for one read (1 to 60); one that needs more is skipped |
| `suci.dock.pdf.at-once` | `2` | PDFs this node reads at the same time, each in a process of its own |

### Tier 2: entity mentions (Sprint 9)

The Dock's `extract2` step reads entity mentions through the ML worker (GLiNER) over gRPC. It is off unless `enabled-under` names a
subtree. Every `suci.extract.tier2.*` key is a launch setting (a settings file, the environment or an argument): an Admin override row
may not set one, since they decide whose answers the Dock trusts.

| Setting | Default | Meaning |
|---|---|---|
| `suci.extract.tier2.enabled-under` | | Call Numbers, `;` between them; empty: off everywhere |
| `suci.extract.tier2.endpoint` | | `host:port` of the worker; required when on |
| `suci.extract.tier2.labels` | | `person,organisation,location`, in this order (part of the fingerprint); required when on |
| `suci.extract.tier2.threshold` | `0.5` | Score a mention needs, in (0, 1) |
| `suci.extract.tier2.model-sha256` | | The model the worker must run (64 lower-case hex); a worker running another fails the acquisition. The production profile refuses to start with Tier 2 on and this empty |
| `suci.extract.tier2.allow-plaintext-remote` | `false` | The connection is plaintext gRPC. The production profile refuses to start when the endpoint is not on this host (`localhost`, `127.x.x.x`, `::1`) unless this is `true`, which says the network between them is trusted |
| `suci.extract.tier2.window-words` | `384` | Words in one window (16 to 384) |
| `suci.extract.tier2.concurrency` | `2` | Calls in flight to the worker from this node (1 to 64) |
| `suci.extract.tier2.deadline-seconds` | `30` | Each call's deadline |
| `suci.extract.tier2.attempts` | `3` | Tries for a call (1 to 10) |
| `suci.extract.tier2.backoff-millis` | `200` | First wait between tries |
| `suci.extract.tier2.batch` | `8` | Windows in one call (1 to 64) |

### Embeddings (Sprint 11)

After an Edition is published, the `embed` job gives each of its passages a vector from the model that `embed_models` names, pinned by the
SHA-256 of its `model.onnx`; a query gets its vector the same way. By default the model runs inside the server (mode `in-server`): the
folder `multilingual-e5-small/` of the models folder holds the model in pieces of at most 49,000,000 bytes with `pieces.json`,
and the server checks that `pieces.json` is byte for byte the one it was built with, joins and verifies the pieces into its cache before it loads the model, in the background. Mode `worker` sends passages to an ML
worker over gRPC, as before; it is the default when `endpoint` is set, so an installation that names a worker does not change. Every
`suci.search.embed.*` key is a launch setting: an Admin override row may not set one.

| Setting | Default | Meaning |
|---|---|---|
| `suci.search.embed.mode` | `worker` if `endpoint` is set, else `in-server` | `in-server`, `worker` or `off` |
| `suci.models.dir` (`SUCI_MODELS_DIR`) | see below | The models folder (the `suci-models` checkout, or a copy of it), one folder per model. Read only: nothing is written there |
| `suci.search.embed.models-dir` | | Overrides `suci.models.dir` for the embedder |
| `suci.search.embed.cache-dir` | `<suci.home>/cache/models` | Where the joined `model.onnx` is kept (471 MB), in `<model>/<sha256>/`, made `rwx------` where the file system has POSIX permissions |
| `suci.search.embed.passage-threads` | a quarter of the cores (1 to 16) | Passages embedded at once on this node (in-server) |
| `suci.search.embed.query-threads` | `2` | Threads kept for readers' queries (1 to 8, in-server); passages never take them |
| `suci.search.embed.endpoint` | | `host:port` of the worker (mode `worker`) |
| `suci.search.embed.allow-plaintext-remote` | `false` | The connection is plaintext gRPC. The production profile refuses to start when the endpoint is not on this host unless this is `true` |
| `suci.search.embed.concurrency` | `2` | Calls in flight to the worker from this node (1 to 64) |
| `suci.search.embed.deadline-seconds` | `60` | Each call's deadline (1 to 600) |
| `suci.search.embed.attempts` | `3` | Tries for a call (1 to 10) |
| `suci.search.embed.backoff-millis` | `200` | First wait between tries |
| `suci.search.embed.batch` | `32` | Passages in one call to the embedder, either mode (1 to 256) |

The model bytes are not in the suci-server repository but in `suci-models`; suci-server keeps each model's `pieces.json`, card and LICENSE
(`models/`). The server uses, in this order: `suci.search.embed.models-dir`; `suci.models.dir`; `models` beside `suci-app.jar`; the
`suci-models` checkout beside the suci-server checkout, which `bin/suci-server` (and `.cmd`, `.ps1`) offer as `suci.models.checkout-dir`.
With none, or with no folder for the model, the server starts, says which path it looked in, and searches by words and concepts. `suci.models.*`
keys are launch settings. A Docker image takes the model from a second build context: `docker build --build-context models=../suci-models .`

If the model cannot be loaded (a missing or altered piece, too little space, a native library that will not load), the server still starts
and searches by words and concepts; the reason is one sentence in the log, in `GET /api/v1/health/ready` (`embedder`) and in the audit
(`embed.model.load`, FAILED). A model is changed with `bin/suci-model-cut <folder with the whole files> models/<model> --sha256 <hex>`
(`bin\suci-model-cut.cmd` on Windows), which cuts, writes `pieces.json` and checks the join; `bin/suci-model-cut --verify models/<model>`
checks a folder. The JVM needs `--enable-native-access=ALL-UNNAMED` (the launcher and the container give it), and ONNX Runtime unpacks its
native library into `java.io.tmpdir`; where that folder is `noexec`, `-Donnxruntime.native.path=<dir>` loads an unpacked copy.

### Model cards and the model gate (Sprint 12)

Under `suci.profile=production`, Tier 2, embedding and Tier 3 run only when the model's SHA-256 is that of an APPROVED model card (for Tier 3,
the provider's `model-digest`). Until then the run is held: it waits, the Dock shows why, and the wait does not count as an attempt. A card is
written with `POST /api/v1/models/cards` (the shipped one: `{"builtin":"multilingual-e5-small"}`), proposed with `/{id}/propose` and approved
on Admin > Approvals by a second person holding `model.approve`, after a passing Library Exam run on that card.

| Property | Default | Meaning |
|---|---|---|
| `suci.models.gate.enforce` | `false` | Turns the gate on outside production; production cannot turn it off |
| `suci.models.held-retry-seconds` | `60` | How long a held run waits before it looks again |

### The bundled language model (Sprint 13)

Sūci ships a small language model for Tier 3: **phi-4-mini-instruct Q4_K_M** (MIT, 2.5 GB, its pieces in `suci-models`), run by llama.cpp's
`llama-server` v1.2.0 as a child process of the server on `127.0.0.1`. When `suci.llm.providers` is **not set** and the node has the model folder
and a runtime folder for its platform in `suci.models.dir`, the gateway's one provider is `bundled`; otherwise Tier 3 stays off as before and the
start log says why in one sentence. A set value is never changed: `none` (or empty) keeps the gateway off, and an install that names providers
keeps them. "Default" means the provider exists: `llm_policies` and an APPROVED card (production) still decide whether Tier 3 runs, and the card's
`languages` hold every passage in another language (or in no stated language) before any call. The bundled model's card lists `en` only.

| Property | Default | Meaning |
|---|---|---|
| `suci.llm.provider.bundled.model` | `phi-4-mini-instruct-q4km` | The model folder under `suci.models.dir` |
| `suci.llm.bundled.runtime` | `llama-server-v1.2.0` | The folder under `<suci.models.dir>/runtime/`; the platform folder (`linux-x64`, `linux-aarch64`, `win-x64`) is chosen by the server |
| `suci.llm.bundled.runtime-dir` | empty | An unpacked runtime (a `noexec` cache, an allow-listed program folder); its files are checked against `runtime.json` all the same |
| `suci.llm.bundled.start` | `on-demand` | Or `at-boot`: started in the background once the server is up (the start never waits for it) |
| `suci.llm.bundled.idle-minutes` | `30` | The child is stopped after this long without a call, giving its memory back; `0`: never |
| `suci.llm.bundled.threads` | half the cores, 2–12 | Threads of the child, for reading and writing alike |
| `suci.llm.bundled.context-tokens` | `8192` | Fixed for the child's life |
| `suci.llm.bundled.min-ram-gb` | `8` | A machine (or container) with less total memory never starts the model |
| `suci.llm.bundled.start-seconds` | `120` | Patience for loading the model and its warm-up |

These are launch settings; an Admin override row cannot set them. The provider is always `local` (fixed in code) and answers one request at a time.

**What happens at the first call.** Memory is checked first, against the pinned model size: the start is refused, with one sentence in the log,
the status and the audit, when total memory is under `min-ram-gb` or available memory is under the model's size × 1.3 + 1 GB (about 4.2 GB), before
any piece is read. The pieces are joined into `<suci.home>/cache/models/<model>/<sha256>/model.gguf` (pinned `pieces.json` checked first, every
piece checked, the joined file hashed; reused afterwards after hashing it again; 2.5 GB of free disk). The runtime zip is checked and unpacked into
`<suci.home>/cache/runtime/<sha256>/` (`rwx------`), every file checked against `runtime.json`. A fresh 256-bit key is written to
`<suci.home>/run/llm-bundled-<node id>.key` (owner-only), the child is started in a clean environment (no `LLAMA_ARG_*`, no proxies), its process id
and command go to `<suci.home>/run/llm-bundled-<node id>.pid` (the node id in both names, so nodes that share a home never touch each other's
child), and its output to `<suci.home>/logs/llm-bundled.log` (rotated at 16 MB, three kept; prompts are never logged). The provider is ready once
`/health` answers, one fixed warm-up completion returns the JSON asked for, and the child is still running a moment later. A refused start is not
tried again for 60 s; calls meanwhile get the same sentence and when to try again. A child that dies is started again on a later call after 1, 2 and 4 s; after a fourth failure
in 10 minutes the model is unavailable until the server restarts. A child left by a killed JVM is ended at the next start, only if its process is
still running the command written in the pid file. Each start, stop and failure writes one `llm.model.load` audit record (actor `node:<id>`).

**The child's flags** (each checked against llama-server v1.2.0's `--help`): `--model <joined file> --alias <model> --host 127.0.0.1 --port <free
port> --api-key-file <run/llm-bundled-<node id>.key> --parallel 1 --threads N --threads-batch N --ctx-size N --no-webui --no-slots --no-cache-prompt
--offline --log-colors off`. Metrics and `POST /props` are off by default in that version.

`/api/v1/health/ready` reports it under `llm`: `off`, `idle`, `starting`, `ready`, or `unavailable` with the sentence. It never makes the node DOWN.

**A document that states no language.** `suci.llm.language.detect` (default `true`): a document with no front matter `lang` is held by a card
that lists languages, unless the built-in language check finds every passage English (see LIMITS, "The language check releases, it never names");
`false` keeps every such document held. A stated `lang` always wins. Launch setting.

**Tier 3 again.** `suci-admin tier3 reextract [--under DN]` (`POST /api/v1/llm/reextract`, llm.manage) queues `tier3.reextract` for Editions
with no Tier 3 run under the model and prompt now in use: those published before the card was approved or the policy turned on, and those held
by a model or language hold that has cleared. The background workers run them newest first, under the same policy, card and language checks.

### Hosted models (Sprint 15)

Off unless an endpoint is named: with none, no connection leaves the host. Everything here is a **launch setting**; an Admin override row may not
set any of it. A model's own facts (name, revision, dimensions) are not settings: they are its identity, approved by two people.

Nothing is sent to a hosted embedder until three separate acts: the operator names the endpoint below; two administrators approve the model
(`search.model.add`, then `search.model.set`, on Admin > Search models and Approvals); two administrators widen a policy (Admin > Embedding
policies). Without a policy passages stay `local`. Sealed and personal-data passages only ever go to a `local` embedder. Once a hosted model is
in use every query's text is sent to it, unredacted, like passage text, and text already sent cannot be recalled.

#### The connection (both kinds of endpoint)

Under `suci.search.embed.hosted.` for the embedder, and `suci.llm.provider.<name>.` for a language model.

| Key | Default | Meaning |
|---|---|---|
| `base-url` | none (off) | `https`, or plain `http` to a loopback address only; no user, query or fragment. Redirects are never followed |
| `path` | `/v1/embeddings`; `/chat/completions`; `anthropic`: `/v1/messages` | Added to `base-url` (Azure: `/openai/deployments/<name>/...?api-version=...`) |
| `residency` | embedder: required; llm: `local` | `local`, `bank-cloud` or `external`: what you say, Sūci does not check where the endpoint is |
| `api-key` | none | A secret: `secrets.ini` or the environment only |
| `api-key-file` | none | A file whose first line is the key; wins over `api-key`. An empty one stops the start (embedder) |
| `auth-header` | `Authorization`; `anthropic`: `x-api-key` | `Authorization` sends `Bearer <key>`; `api-key` or `x-api-key` send the key itself (the embedder accepts any header name of its own) |
| `ca-file` | none | PEM CA certificates trusted beside the JDK's |
| `client-cert-file`, `client-key-file` | none | Mutual TLS: PEM, the key PKCS#8 (`BEGIN PRIVATE KEY`); set together |
| `proxy` | none | `host:port` |

A provider's error body is never stored or shown: Sūci keeps the HTTP status and its own sentence.

#### Keys

Put a key in `secrets.ini` (given last) or mount it as a file, never in `base.ini`:

```ini
# secrets.ini
[suci.search.embed.hosted]
api-key=<the embedding key>

[suci.llm.provider.claude]
api-key=<the language model key>
```

Or `SUCI_SEARCH_EMBED_HOSTED_API_KEY` in the environment, or `api-key-file=/run/secrets/embed-key` under the prefix.

#### The hosted embedder: `suci.search.embed.*`

| Property | Default | Meaning |
|---|---|---|
| `suci.search.embed.hosted.requests-per-minute` | `300` | This node's cap on requests (1 to 100,000) |
| `suci.search.embed.hosted.tokens-per-minute` | `1000000` | This node's cap on estimated tokens |
| `suci.search.embed.hosted.tokens-per-day` | `0` | Cap for a UTC day; `0`: none |
| `suci.search.embed.hosted.batch-chars` | `100000` | Most characters in one request (1,000 to 10,000,000) |
| `suci.search.embed.allow-external` | `false` | Needed in production for an `external` endpoint, with the signature |
| `suci.search.embed.allow-external-signature` | none | The owner's base64 Ed25519 signature over the host, residency and model identity; several, separated by commas, during a switch |
| `suci.search.embed.owner-public-key-file` | none | The owner's Ed25519 public key (X.509, PEM or base64) |

`batch`, `attempts`, `backoff-millis` and `deadline-seconds` above apply to the hosted embedder too. The signed text is
`suci-embed/allow-external/1`, a line break, `<host> <residency> <identity SHA-256>` and a line break, so a new host or model needs a new signature.
`/api/v1/health/ready` shows only the hosted `path` and `residency`.

To switch: add the model, re-embed with `suci-admin search reindex --model <id>`, propose the switch (refused under 99% coverage of what policy
lets go there). The old vectors stay, so switching back sends nothing again, until `suci-admin search model drop-vectors <id>`.

#### Hosted language models: `suci.llm.*`

```ini
suci.llm.providers=claude
suci.llm.provider.claude.kind=anthropic
suci.llm.provider.claude.residency=bank-cloud
suci.llm.provider.claude.base-url=https://gateway.bank.example
suci.llm.provider.claude.model=<a pinned model id>
```

| Property | Default | Meaning |
|---|---|---|
| `suci.llm.providers` | `bundled` when its files are there | Names in order of preference; `none`: Tier 3 off |
| `suci.llm.provider.<name>.kind` | `openai` | `openai` (vLLM, llama.cpp, Ollama, Azure OpenAI), `anthropic` (Messages API; never `local`) or `bundled` |
| `suci.llm.provider.<name>.model` | required | The model asked for. `anthropic`: pinned, an alias is refused at start |
| `suci.llm.provider.<name>.model-digest` | none | The digest or version the model card names; leave unset for `anthropic`, whose identity Sūci computes |
| `suci.llm.provider.<name>.max-tokens`, `.concurrency`, `.seed` | `2048`, `4`, `true` | Longest answer, calls in flight from this node, whether the provider honours a seed |
| `suci.llm.provider.<name>.cost-in-per-1k`, `.cost-out-per-1k`, `.currency` | `0`, `0`, none | Prices for budgets |
| `suci.llm.allow-external` | `false` | Production refuses an `external` provider without this and the signature |
| `suci.llm.allow-external-signature`, `suci.llm.owner-public-key-file` | none | The owner's signature over every external provider's name, URL and model |

A provider that is not `local` serves Tier 3 extraction only, never answers, and ENVELOPE and personal-data Editions use `local` only. An
`anthropic` endpoint off this host needs a key. Production runs a hosted model only with an APPROVED model card and a Library Exam run on the
pinned version.

### Library Exam (Sprint 12)

An exam is YAML packaged from `java/suci-eval/exams/` (`t1-rules`, `t2-entities`, `t3-quantities`, `search-scenarios`, `leakage-blind`), with
its corpus pinned by `exam-corpus.lock`. `POST /api/v1/exams/{id}/runs` with `{"cardId": "<uuid>"}` (needs `exam.run`) queues a run (work kind
`exam.run`); a node runs one exam at a time and signs the report with its Edition signer. `GET /api/v1/exams/runs/{id}` shows the state;
`/report` shows the signed report only to a caller who reads the whole exam Library. `bin/suci-eval exam run --server ...` does the same over
HTTP and writes `report.json`, `report.md` and `report.sig.json`; `bin/suci-eval exam verify` checks them. `bin/suci-exam-llm <gguf> <name>
<out>` runs the Tier 3 exam on a local model through llama.cpp's `llama-server` (about 25 to 40 minutes a model on 12 CPU threads).

| Property | Default | Meaning |
|---|---|---|
| `suci.exam.library` | `o=Library Exam` | The exam Library: the corpus is acquired here, a Volume per document |
| `suci.exam.principal` | `suci-exam` | The SERVICE principal the exam reads as; made on first use with READ on the exam Library, and nothing else allowed |
| `suci.exam.blind-principal` | `suci-exam-blind` | Asks every question again and must see nothing; READ in the exam Library stops the exam |
| `suci.exam.workers` | `4` | The second worker count of the Tier 1 and Tier 2 determinism runs (the first is 1) |
| `suci.exam.poll-seconds` | `5` | How often a node looks for queued runs |
| `suci.exam.prepare-minutes` | `15` | How long acquiring the corpus into the exam Library may take |

The exam Library's root node is made by the server when a run is queued, for every exam kind (S18), so the Library a signed report is read
through exists before the first report. **Who reads reports is the bank's own maker-checker decision:** a read on the exam Library, granted
and approved as any other; the pilot kit gives it to its model validator.

## Shelves: background work (Sprint 13)
A dynamic or hybrid Shelf's rule is built by a backfill (`shelf.backfill` work, at most two at once in the installation, one per node) and
then switched on in one step; new Editions are matched after publication by the matcher, which one node runs at a time under the
`shelf-matcher` lease; Study Tables that fall due are closed by the `shelf.expire` work and a sweep. See LIMITS for freshness.

| Property | Default | Meaning |
|---|---|---|
| `suci.shelves.matcher-millis` | `1000` | How often the matcher reads the publication log |
| `suci.shelves.backfill-millis` | `2000` | How often a node looks for a backfill to run |
| `suci.shelves.expire-seconds` | `30` | How often a node runs the Study Table expiries that are due |
| `suci.shelves.expire-sweep-seconds` | `300` | How often a node expires every due Study Table, queued or not |
| `suci.shelves.recompile-seconds` | `30` | How often a node tries again the rule recompiles that failed when an ontology Edition was matched (`shelf.recompile` rows; 10 attempts, a minute apart) |

## The Semantic Diff: background work (Sprint 16)
Each published or released Edition is compared with the one before it after publication: the follower, which one node runs at a time under
the `diff-follower` lease, queues the pair as `diff.compute` work, and every node works those jobs one at a time. The diff's budgets are
constants of the algorithm, not settings (see LIMITS).

| Property | Default | Meaning |
|---|---|---|
| `suci.diff.follow-millis` | `1000` | How often the follower reads the publication log |
| `suci.diff.compute-millis` | `1000` | How often a node looks for `diff.compute` work |

## Impact Ripple: background work (Sprint 16)
After publication, the ripple matcher, which one node runs at a time under the `ripple-matcher` lease, writes one run for each published or
released Edition that has a previous one (the same pair as the diff, `DiffPairs`: the newest earlier Edition readable now; a release also pairs the released Edition with the one after it),
and queues it as `ripple.run` work. Every node works those runs one at a time; a run waits for its diff and its passages, and is tried again
a while later. The cap of 5,000 counted edges a run is a constant, not a setting (see LIMITS).

| Property | Default | Meaning |
|---|---|---|
| `suci.ripple.match-millis` | `1000` | How often the matcher reads the publication log |
| `suci.ripple.run-millis` | `1000` | How often a node looks for `ripple.run` work |

## Records, privacy and barriers (Sprint 17)
Information walls, break-glass, legal holds, retention and DSAR. `RecordsSettings` checks every value when the server starts; a value outside
its range stops the start with one sentence. The schema holds the hard ceilings too (a crossing at most 90 days, break-glass at most 24 hours).

| Property | Default | Meaning |
|---|---|---|
| `suci.walls.crossing-max-days` | `30` | The longest crossing of a wall a person may be given (1 to 90) |
| `suci.break-glass.hours` | `4` | How long an approved break-glass read lasts (1 to 24) |
| `suci.break-glass.emergency` | `false` | The emergency mode: a break-glass read opens at once and is reviewed afterwards. Off until the owner decides |
| `suci.dsar.case-days` | `30` | How long an approved DSAR case stays open (1 to 90) |
| `suci.retention.sweep-minutes` | `60` | How often the retention sweep looks for due Editions (1 to 1440); it makes items and tasks and destroys nothing |
| `suci.retention.zone` | `UTC` | The bank's stated time zone: due dates are whole days there |
| `suci.retention.sweep-first-seconds` | `60` | How long after start the first retention sweep waits; later sweeps follow `suci.retention.sweep-minutes` |
| `suci.dsar.search-seconds` | `15` | How often this node looks for queued DSAR searches (each run takes up to 20, then closes the cases whose time ran out) |
| `suci.dsar.search-first-seconds` | `30` | How long after start the first DSAR search run waits |

**Review workflows have no settings.** A workflow is defined at `POST /api/v1/workflows` (`workflow.manage`) and bound to a node at
`POST /api/v1/workflows/bindings`, which a second person approves (`workflow.bind`).

## The Shelves API (Sprint 13)

A Shelf selects Volumes and grants nothing: every answer is cut to the caller's own Library Card. A Shelf or node the caller cannot see is 404,
never 403. Pages are `{members, cursor}` or `{shelves, cursor}`, with no totals.

| Request | What it does |
|---|---|
| `POST /api/v1/shelves` `{kind, home, name, description, mode, rule, days}` | A Shelf (`shelf.create` and `content.curate` at its home) or a Study Table; 201 with an ETag |
| `GET /api/v1/shelves?kind=&under=&cursor=&limit=` | The Shelves you see |
| `GET`, `DELETE /api/v1/shelves/{id}` | Read (with an ETag), or retire; rule and node list are for editors |
| `PATCH /api/v1/shelves/{id}` with `If-Match` | `{name, description, expiresAt}`, or `{mode, rule}`, not both |
| `GET /api/v1/shelves/{id}/members?validAt=&knownAt=&cursor=&limit=` | Members you see (limit at most 200), with `via` STATIC, RULE or PIN |
| `POST`, `DELETE /api/v1/shelves/{id}/members` | Add `{members: [{node, effect, pinnedEditionNo}]}`; remove `?node=&effect=` |
| `POST /api/v1/shelves/{id}/shares` `{principal, role, reason}` | 200 when applied at once, 202 with a `changeId` when a second person must approve |
| `DELETE /api/v1/shelves/{id}/shares/{principal}` | End a share at once |
| `POST /api/v1/shelves/{id}/proposals` `{action: rehome or publish, home, reason}` | 202 with a `changeId`; on approval a new Shelf replaces the old one, whose shares end |
| `POST /api/v1/shelves/rules/validate`, `/rules/preview` `{rule, limit}` | Check a rule, or see the first page it would select for you |

The changes `shelf.share`, `shelf.rehome` and `shelf.publish` wait on Admin > Approvals for a second person holding `shelf.share` over the
Shelf's home (the new home for a move; the installation for a personal Study Table). A rule moved with its Shelf is built again, so its
members by rule appear when the backfill ends.

## Write protection of the lake

Every Edition is published with one of two protections, decided by its nodes and recorded (and signed) with it:

- **OBJECT_LOCK**: the Edition's lake files (its data file and the table format's commit files) are locked in the object store in
  **compliance mode** until a date: nobody, not the bucket's owner nor the cloud's root account, can delete or overwrite them before
  then (SEC 17a-4(f) WORM). Needs an S3 store whose bucket was made with Object Lock on; a default COMPLIANCE retention on the bucket
  is advised, so every file the lake writes is covered too. Tested against MinIO; AWS S3, Ceph, NetApp StorageGRID and Dell ECS work alike.
- **AUDIT_TRAIL** (the default; SEC 17a-4's alternative): every change shows. The catalogue's cards form one hash chain per Library
  (set by the database, recomputed by the audit outside it), each card keeps its lake files' sizes and SHA-256, and on a folder the
  files are made read-only.

The strictest requirement on a Volume's path applies: Object Lock set on a Wing holds for every Stack and Volume in it, for the longest
retention set above. A requirement is never loosened where Editions already are, and the catalogue itself refuses an Edition with less
protection than its nodes require.

`GET /api/v1/lake/protection?at=<node>`; `PUT /api/v1/lake/protection` `{"at", "mode": "OBJECT_LOCK"|"AUDIT_TRAIL"|"INHERIT", "retainDays"}`
(retention.manage at the node). `GET /api/v1/lake/audit?library=<Library>` (audit.read): the chain recomputed (changed cards, gaps), every
lake file re-hashed (`files=false` to skip), Object Lock dates checked; it returns a head signed by the node (ML-DSA-65 + Ed25519). Keep
it elsewhere, and give it back later (`seq`, `hash`) to show nothing was cut from the end.

| Setting | Default | Meaning |
|---|---|---|
| `suci.lake.s3.endpoint` | (AWS) | The S3 store's address |
| `suci.lake.s3.region` | | Its region |
| `suci.lake.s3.path-style` | true with an endpoint | Path-style addressing |
| `suci.lake.s3.access-key`, `secret-key` | (AWS default chain) | In the secrets file; otherwise the environment, profile or machine role |

Azure Blob immutability and Google Cloud Storage retention locks come with those stores' support; a lake on them is refused at start.

## Agents: the MCP server

`/api/v1/mcp` speaks the Model Context Protocol (Streamable HTTP, built on the official MCP Java SDK) without sessions, so any node
answers any call. Every call carries a Library Card (`Authorization: Bearer <token>`); the agent sees exactly what that card may see,
as the REST API does, and every call is in the audit log under the card's principal. An Edition outside the card is "not found".
An agent does no more than the people answerable for it, at every door (REST, MCP, the graph): it holds a permission at a node only if it
does and so does its sponsor (for an agent made before sponsors were recorded, everyone who issued it a key). An agent with nobody behind
it, or with anyone behind it inactive, reads nothing.

| Tool | What it does |
|---|---|
| `search_catalog` (`query`, `under`, `limit`) | Editions in effect whose Volume name or extracted facts (front matter, identifiers, terms, amounts, tables) hold every word of the query |
| `get_edition` (`edition`, `maxChars`) | An Edition by name (`<Volume>@<n>`), by Volume (the one in effect), or by card id: checked (signature, card, lake, hashes) before it is served, with its text and extracts |
| `query_graph` (`sparql`, `validAt`, `under`, `limit` ≤ 500, default 100) | A SPARQL SELECT or ASK over the graphs the card may read (Sprint 9), as `POST /api/v1/graph/query` answers it, as JSON text; cut to at most 64,000 characters (rows dropped from the end, marked truncated by rows) |
| `list_shelves` (`kind`, `under`, `cursor`, `limit` ≤ 50), `get_shelf` (`shelf`, `cursor`, `limit`, `validAt`) | The Shelves the card sees, and one with a page of its members (Sprint 13) |
| `study_table_add` (`members`, `shelf` or `name`) | Adds to the agent's own Study Table, making one when none is named; agents get no rule, share or publish tools |

The search and graph tools only read; `study_table_add` is the one that writes. Full-text and semantic search arrive with the index (Sprint 11); `ask_reading_room`, `compare_editions` and the governed
write tools follow (R2–R4). Example, from an MCP client that takes HTTP servers:

    claude mcp add --transport http suci http://<node>:19490/api/v1/mcp --header "Authorization: Bearer <the agent's card>"

## The graph API (Sprint 9)

Every call goes through one door (`GraphQueries`), so REST, MCP and the explorer read the same scope: the caller's Library Card for content
READ, now (the Time Machine moves the Editions and statements read, never the caller's rights), met for an agent with the card of every
person behind it, as above. A node the caller (or a person behind an agent) cannot see answers 404, as one that does not exist, and takes
as long to; a caller who may read nothing gets 200 and no rows. `graphs` left out reads every tier, or only the Domain tier when `kg`
names Domain KGs.

| Call | What it does |
|---|---|
| `POST /api/v1/graph/query` `{query, validAt?, knownAt?, under?, graphs?: editions\|domain\|all, kg?: [slug], limit? (1–10000, default 1000), timeoutMs? (1–30000, default 10000)}` | W3C SPARQL JSON results (`head.vars`, `results.bindings`; ASK gives `boolean`), with `truncated`, `truncatedBy` (`ROWS`, `TIME`, or `DEPTH` when a repeated property path stopped at its 8-step cap with pairs still unreached), `validAt`, `knownAt` and `queryId`. Never the time it took. A query stopped by its time limit (or a PostgreSQL resource limit) is an answer cut by `TIME`, an ASK so cut answering `false` |
| `GET /api/v1/graph/node?iri=&dir=out\|in\|both&validAt=&under=&limit=(1–100, default 50)&cursor=` | `{node:{iri, labels, types}, edges:[{dir, predicate, other, graph}], next, truncated, truncatedBy}`: out-edges first, then in-edges |
| `GET /api/v1/graph/kgs` | `{kgs:[{slug, iri, displayName, node, routes}], truncated, truncatedBy}`: only the Domain KGs with a slice the caller may read (at most 1,000) |

Errors use the API's envelope (`code`, `detail`): a parse error gives its position only, an unsupported operator is named, a bound broken
is a 400 with one sentence, more than two queries at once from one caller is 429 (`SUC-1029`), and any other failure is one fixed
sentence with a `queryId` (500, `SUC-5000`), the detail going to the server log only. `validAt` and `knownAt` may not be later than now
(a 400, audited DENIED).
Every call is audited as `graph.query` with the SHA-256 of the query (never its text), the times asked as of, the rows and whether the
answer was cut; an agent's human is in `on_behalf_of`. `suci.graph.query.node-concurrency` (default 16) caps the queries one node runs at once.

## An external graph store: the `sparql` plugin (Sprint 12)

The graph lives in Sūci's own PostgreSQL unless `graph.provider` names another. The `sparql` plugin keeps it in any store that speaks the
SPARQL 1.1 protocol (certified on Apache Jena Fuseki). It is a plugin, never on the server's class path: copy
`suci-graph-sparql/target/plugins/sparql/` into the plugins folder and pin it (`sha256sum *.jar | sha256sum` in that folder, `LC_ALL=C`).

```yaml
graph:
  provider: sparql
  plugins-dir: /opt/suci/plugins
  plugin-sha256: <64 hex digits>
  options:
    query-endpoint: https://store.bank.example:3030/suci/query
    update-endpoint: https://store.bank.example:3030/suci/update
    username: suci                      # or bearer-token; credentials go only over https, or to this machine
    password: ${SUCI_GRAPH_PASSWORD}
    log-retention-days: 7               # required, at most 30: how long the store keeps its own logs (they may hold shredded text)
```

| Option | Default | |
|---|---|---|
| `query-endpoint`, `update-endpoint` | (required) | The store's SPARQL query and update URLs |
| `username` + `password`, or `bearer-token` | none | Sent in the `Authorization` header; secrets, never logged |
| `connect-timeout-ms` | 5000 | |
| `query-timeout-ms` | 30000 | The longest a query runs, whatever the caller asks; enforced by the client |
| `write-timeout-ms` | 60000 | The longest one batch of changes may take |
| `max-scope-graphs` | 2000 | The most graphs one query may read; more is refused ("narrow it with under") |
| `max-request-bytes` | 1048576 | The largest query text sent; larger is refused the same way |
| `max-response-bytes` | 67108864 | The largest answer read; larger is refused |
| `timeout-hint` | fuseki | `fuseki` also tells the store the limit (`timeout`, seconds); `none` leaves it to the store's own setting |
| `truststore`, `truststore-password` | the JVM's | A PKCS#12 trust store for the store's certificate |
| `log-retention-days` | (required) | 0 to 30 |
| `allow-plain-http` | false | Plain http to another machine, never with credentials (LIMITS) |

The Dock writes the graph outbox only; the relay (lease `graph-writer`) applies it to the store, one update request per batch, fenced by the
lease's token inside the store. Reads go through the server's scoped reader. The endpoints are https unless they are on this machine, or
`allow-plain-http` is true. Before the first read and at every health check the plugin checks that the store keeps to the graphs a query
names, and refuses every read if it does not. A shred is confirmed only when the store's own position reaches its DropGraphs (`graphStore`
in an Edition's `verify`); after that, compact the store's data files (Fuseki: `tdb2.tdbcompact --deleteOld`).

Clearing the store (`clear`, confirmation `sparql`) is for an offline rebuild only: it is not fenced. Stop every node, clear, delete the
`sparql` row of `graph_positions`, then start: the relay sends the whole outbox again. The limits are in [LIMITS.md](LIMITS.md).

## The Stacks API

| Call | Needs | What it does |
|---|---|---|
| `GET /api/v1/stacks[?under=<node>&after=&limit=]` | a role at, above or below the node | The node (with its protections and what you may do there) and its children; none given: the Libraries. A branch where you hold no role does not exist for you |
| `POST /api/v1/stacks` `{parent, rdn, type, name}` | directory.manage at the parent | A new Wing, Stack or Volume (a Library: over the installation) |
| `POST /api/v1/stacks/move` `{node, newParent[, rdn]}` | directory.manage at both parents | Moves a subtree within its Library; roles, key rings and index entries follow it |
| `PATCH /api/v1/stacks` `{node, name}` | directory.manage at the node | Renames its display name |

Documents go into a Volume through the Receiving Dock (`POST /api/v1/acquisitions?volume=`). A move keeps every node's id and is kept
in `node_moves`. An Edition keeps the name it was published under, and a Call Number once used by an Edition is never given to another
node, so a citation always means one document. A move never loosens encryption or write protection over Editions already published.

## Ontologies API

| Call | Needs | What it does |
|---|---|---|
| `POST /api/v1/ontologies` (body: the compiler's `bundle.json`) | ontology.publish anywhere | Publishes an ontology Edition: 201; the same bundle again, byte for byte: 200 with the one kept; the same `versionIri` with other bytes: 409; a bundle that fails a check: 400; over 8 MiB: 413 |
| `GET /api/v1/ontologies` | any user | Every ontology and its Editions, newest first; `you.publish` |
| `GET /api/v1/ontologies/edition?versionIri=` | any user | One Edition with its OWL, SHACL and LinkML texts and `signature.verified` |
| `GET /api/v1/stacks/ontologies?at=<node>[&validAt=&knownAt=]` | sees the node | The node's `direct`, `inherited` (from the nearest ancestor) and `effective` bindings; now, or as of a past date as known then; `you.bind` |
| `POST /api/v1/stacks/ontologies/preview` `{at, ontologyIri, versionIri?, action}` | ontology.publish at the node | What `BIND` or `UNBIND` would change, changing nothing: the binding replaced, the nodes, Volumes and Editions reached, and the nodes below that keep their own (`shadowedBelow`) |
| `PUT /api/v1/stacks/ontologies` `{at, ontologyIri, versionIri[, validFrom]}` | ontology.publish at the node | Binds a published Edition at the node, closing the node's binding for that ontology. `validFrom` may be in the past, not in the future |
| `DELETE /api/v1/stacks/ontologies?at=&ontologyIri=` | ontology.publish at the node | Ends the node's binding: 204 |

A bundle is accepted when its `format` is `suci-ontology-bundle/1`, each text has the SHA-256 the bundle gives, the OWL and SHACL parse as
Turtle (Apache Jena), and the OWL declares `<ontologyIri> a owl:Ontology ; owl:versionIRI <versionIri>`. Each Edition's manifest is signed
with the node's Edition key (ML-DSA-65 and Ed25519), and the Edition is never changed. Bindings add up down the tree; for one ontology the
nearest binding wins, so a Stack can pin another version than its Library. A node you cannot see answers 404, and the preview never
counts or names a node you cannot see.

## Retries and read-your-writes

- **`Idempotency-Key`** on any API write (`POST`, `PUT`, `PATCH`, `DELETE`): sent again with the same key, to any node, the write takes
  effect once and the retry gets the first answer (`Idempotent-Replayed: true`). The same key with another request: 422. A retry while
  the first is still running: 409 with `Retry-After`. A key belongs to its principal and is kept a day; a server-side failure (5xx)
  frees it. Clients should send a fresh random key per intended write, and the same key on its retries.
- **`Suci-Catalog-Position`** is on every successful write. Send it back as **`Suci-Min-Position`** on a read: the node answers once its
  database has reached that position (up to two seconds; else 503 with `Retry-After`), so a person always sees what they just wrote,
  even from a read replica.

## People, agents and access keys

`/api/v1/admin/people` manages principals: list and find (`?q=`, `?kind=`), one principal with its groups, current roles and keys,
add (`USER`, `GROUP`, `AGENT`; optionally in one Library, whose administrators then manage it), deactivate and reactivate (ending its
sessions and stopping its keys at once), and group membership. Managing a principal needs `role.assign` over the installation or over
its Library; seeing the list needs `role.assign` somewhere, or `audit.read`. Nobody deactivates themselves. Roles are still granted
through `/api/v1/admin/roles` (with four eyes for platform roles).

**Access keys** (`POST /api/v1/admin/people/{id}/keys`, table `access_keys`):

- An administrator issues one to an **agent**: its Library Card for the API and MCP, up to 365 days (default 90).
- A **person** issues their own, for `suci-admin` or scripts, up to 90 days (default 30). Nobody issues a key for another person.
- The key (`suci_ak_<id>_<secret>`) is shown once; only a SHA-256 of the secret is kept. Send it as `Authorization: Bearer <key>`.
- A key carries no rights of its own: its principal's roles decide. It stops at expiry, at revocation, or when its principal is
  deactivated. Issue and revoke are audited; `lastUsedAt` shows use (to the minute).

**Group membership is a grant when the group holds a role.** Adding a member to a group that holds a role, itself or through a group
it is in, is proposed as a `group.member.add` change (`202` with its `changeId`) that a second person holding `change.approve` approves
(over the group's Library when every role the group reaches is inside it, otherwise over the installation). The member may not approve
it, nor the proposer. Into a group that reaches no role, a member is added at once (`200`).

### Maker-checker

`suci.admin.maker-checker.enabled` (`SUCI_ADMIN_MAKER_CHECKER_ENABLED`, default `true`): whatever grants or widens access (roles, Admin
setting rows, SCIM membership of a group with a platform role, membership of a group holding a role, Domain KGs) waits for a second person
who holds `change.approve` over its scope (Admin > Approvals, `/api/v1/admin/changes`). `false` is for development only: a grant to
someone else then applies at once, and `change.approve` held anywhere approves. The production profile refuses to start with `false`, and
no Admin override row may set it. At every start the server writes an audit line `admin.maker-checker` saying whether it is on.

## suci-admin

A command-line client of the REST API, so it obeys the same roles, four eyes and audit as the console. Build it with
`./mvnw -pl suci-admin package` and run `bin/suci-admin help`. It signs in with an access key (`--key`, `SUCI_KEY`, or `key=` in
`~/.suci/admin.properties`) against `SUCI_SERVER` (default `http://localhost:19490`). Every write carries an Idempotency-Key and is
retried when the answer is lost. Exit codes: 0 done, 1 refused or failed (or a lake audit not INTACT), 2 misused.

```
suci-admin add-person ledger-bot --kind AGENT --name "Ledger assistant" --library o=Bank
suci-admin grant ledger-bot reader --scope "ou=Ledgers,o=Bank"
suci-admin issue-key ledger-bot --label "ledger assistant, production" --days 90
suci-admin lake-audit o=Bank
```

## Running several nodes

Every node uses the same database, the same lake and the same master keys; anything else is per node (`suci.node.id`, its port, its
signing key). `suci.node.address` defaults to `http://127.0.0.1:<server.port>`; set `SUCI_NODE_ADDRESS` to the address the console and
the other nodes reach this one at.

- **Master keys.** A LOCAL key ring's master key is a file in the keys folder (`SUCI_KEYS_DIR`, default `<suci.home>/keys`). Every node
  must see the same file: share the folder, or use a KMS. The ring records a fingerprint of its key on first use (`key_rings.check_value`,
  an HMAC that reveals nothing of the key). A node without the file never makes a new one, and a node with another key is refused; either
  way it reports `DOWN` on `/api/v1/health/ready` with the reason, stays out of the cluster map (so no console sends it work), and joins by
  itself within a heartbeat once the right file is in place.
- **A node dies mid-request.** The console sends the same write to another node with the same Idempotency-Key. The key's claim belongs to
  the node that took it; once that node is unheard for three heartbeats, or has restarted, another node takes the claim over (the console
  waits up to 30 s meanwhile, on `409` with `Retry-After`). An upload carries its key into its own transaction, so a retry after a crash
  at the worst moment returns the Edition already made instead of making a second.
- **Its Dock work** is taken back the same way, at once, rather than after the claim's lease (`SUCI_DOCK_CLAIM_SECONDS`, 120).

Tested: two nodes and two consoles, 60 uploads from four threads, one node killed (`SIGKILL`) mid-run and restarted: 60 accepted, exactly
60 Editions, every acquisition done within seconds, lake audit `INTACT`.

## Temporary files

Sūci never writes to the system's `/tmp`. Start a node with `bin/suci-server` (or the container image): it gives the JVM its own temp
folder, `SUCI_TEMP_DIR` if set, else `<SUCI_HOME>/tmp`, which it empties first (what a killed run left; a folder named by
`SUCI_TEMP_DIR` is never emptied, as it may be shared). The JVM reads this once, when it starts, so it cannot be changed later: started
any other way, Tomcat's files still go to `<suci.home>/tmp` and the log warns that libraries may use the system's folder. One home per
node. The console does the same (`SUCI_TEMP_DIR`, else `tmp/` in its folder). Builds keep test files in each module's `target/`
(Java) or `.pytest_tmp/` (Python), which the tests empty themselves.
