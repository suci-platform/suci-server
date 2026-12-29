# Sūci limits

Every limit Sūci enforces, its value, whether you can change it, and why it is there. These figures are taken from the code; keep this
page in step with it when a limit changes. Where something has **no limit**, that is said too, so nobody has to guess.

Settings are named as in `application.yaml`, with the environment variable in brackets (see [CONFIGURATION.md](CONFIGURATION.md)).

## The Library and Call Numbers

| What | Limit | Change it? | Why |
|---|---|---|---|
| Levels in a Call Number (nested `ou=` Wings and Stacks) | **No limit** in Sūci (PostgreSQL allows 65,535) | n/a | The tree follows the bank. 3 to 6 levels is easier to grant and cite |
| Shape of the tree | Library → Wings (in Wings) → Stacks (in Stacks) → Volume. A Volume holds no nodes | No | Roles at a Wing or Stack cover what is under it; Volumes hold Editions |
| One part of a Call Number (`ou=Retail Banking`) | **1,000 characters once stored**: letters and digits count 1; every other ASCII character (space, hyphen, `&`) counts 3; an accented or non-Latin character counts 6 to 12 | No | PostgreSQL's limit for one ltree label. In practice: about 330 characters of ordinary English with spaces, about 110 of Chinese or Japanese |
| Display name of a node | 200 characters | No | Screens, citations, audit lines |
| Characters in a name | No control characters (NUL, tab, line breaks) and no bidirectional overrides (U+202A–U+202E, U+2066–U+2069) | No | NUL ends strings in other systems; a direction override makes one name display as another |
| Children per node | **No limit**; browsing returns 200 at a time (up to 1,000 with `limit`), paged with `after` | n/a | Large Stacks page rather than fail |
| Volumes, Editions in total | **No limit set.** The R1 gate measures 1 million Editions; the figures will be added here | n/a | See *Measured* below |
| Editions of one Volume | 2,147,483,647 (`@1` … `@2147483647`) | No | The version number's column type |

## Editions and uploads

| What | Limit | Change it? | Why |
|---|---|---|---|
| Size of one Edition | **16 MiB** by default; at most 1 GiB | `suci.editions.max-bytes` (`SUCI_EDITIONS_MAX_BYTES`) | The whole document is hashed, signed, encrypted and extracted in memory |
| Upload through the console | The server's limit, and never more than **100 MB** | No (console) | Bigger files go through the API or `suci-admin`; the console reads each upload into memory |
| Idempotency-Key | 1 to 200 printable ASCII characters | No | |
| Body of a write sent with an Idempotency-Key | What the endpoint itself accepts: an Edition's size for uploads, **8 MiB** for any other write; refused (413) before more is read | No | The body is held to hash it; it is never held beyond the limit |
| How long a key protects a retry | **24 hours** after the request | No | Long enough for any client's retries |
| Editions in one lake commit (group commit) | Up to **200**, or about **64 MiB** of documents; alone when it is quiet | No | Uploads arriving together for one Library share a commit, so the lake's log grows with commits, not Editions |
| Delta checkpoints | Every **100** commits on a new table (Delta's default is 10) | No | Each checkpoint lists every file; frequent ones made the log grow quadratically |
| A key whose node died mid-request | Taken over after **3 heartbeats** (15 s by default) | Through `suci.cluster.heartbeat-seconds` | The console waits up to 30 s meanwhile |

## Ontologies

| What | Limit | Change it? | Why |
|---|---|---|---|
| Size of an ontology bundle (`bundle.json`) | **8 MiB**; refused (413) by its Content-Length, or as soon as one byte more arrives | No | The OWL and SHACL are parsed whole in memory to check them; real ontology bundles are tens to hundreds of KB |
| When a binding holds from | Now or a past date (`validFrom`); never a future date | No | A scheduled change would be in force before anyone previewed what it reaches |
| Ontologies bound at one node | **No limit**; each ontology once at a time per node | n/a | Several ontologies may apply at once (F-ONT-04) |
| An ontology IRI or version IRI | 2,000 characters | No | |

## The Receiving Dock

| What | Limit | Change it? | Why |
|---|---|---|---|
| Tries per step before an acquisition FAILS | **5** | `suci.dock.max-attempts` (`SUCI_DOCK_MAX_ATTEMPTS`) | |
| Wait between tries | Doubles from 4 s, at most **60 s** | No | |
| A step claimed by a node that stopped | Back in the queue after **3 heartbeats**; otherwise after the claim lease, **120 s** | `suci.dock.claim-seconds` (`SUCI_DOCK_CLAIM_SECONDS`) | |
| Live progress stream (`/acquisitions/{id}/events`) | **10 minutes** per connection | No | The console reconnects; events resume where they stopped |
| Uploads listed | 50 by default, at most **200** | No | |
| A failure's message | First **2,000 characters** kept | No | |

## People, groups, keys and sign-in

| What | Limit | Change it? | Why |
|---|---|---|---|
| Password | At least **12 characters**; PBKDF2 with 600,000 rounds | No | NIST SP 800-63B; OWASP's count for PBKDF2-SHA256 |
| Nested groups | **16 levels**; deeper membership is not followed | No | Stops loops and runaway queries; nobody needs more |
| Sign-in (console session and its token) | **10 hours** by default; 1 to 24 | `suci.auth.session-hours` (`SUCI_SESSION_HOURS`) | A working day |
| Sign-in through Entra ID or another identity provider | **10 minutes** from the redirect to the callback | `suci.auth.oidc.login-seconds` | |
| Deactivating someone | Takes effect on their **next request**, whatever their token's remaining life | n/a | Checked every request |
| An agent's key | 1 to **365 days** (90 by default) | No | Agents rotate keys at least yearly |
| A person's own key (for the CLI) | 1 to **90 days** (30 by default) | No | |
| A key's label | 100 characters | No | |
| People listed | 100 by default, at most **500** (search with `q` for more) | No | |
| What SCIM reaches | Only people and groups **SCIM itself made** (`provisioned_by` set). Someone created before SCIM was connected (by hand, the CLI or a first OpenID Connect sign-in) is not found by SCIM in Sprint 8: the identity provider cannot update them, and their leaving through SCIM does nothing; deactivate them in Admin > People | Sprint 9 links an existing person to their SCIM identity, through maker-checker | An IdP must never adopt or alter an administrator it did not make |
| An agent's reach | At every door (content, the catalog, the Stacks and their counts, the Hold Shelf, ontology bindings, the audit log, the configuration, the people list, approvals, proposals): no more than its own roles **and** every person behind it allow; nothing when anyone behind it is inactive or nobody is | No | An agent acts for people, never beyond them |
| Joining a group that holds a role | Proposed (`group.member.add`, 202) and applied only when a second person holding change.approve approves; the joiner and the proposer may not. A group that reaches no role takes a member at once. A group added to a group shows its current members (nested included) to the approver, and a join to it while the change waits makes the change STALE; a group waiting to join one is joined only through approval | No | A membership there is a grant; nobody gains a role alone |
| Agents suspended when their sponsor leaves | Agents with `sponsor` set to the leaver (recorded from 0.17.2, when an agent is made); for agents made earlier, those holding a key the leaver issued | No | |

## Search and MCP (agents)

| What | Limit | Change it? | Why |
|---|---|---|---|
| Words in a search | The first **8** words of **2 letters or more**; an Edition must match all of them | No | |
| Results per search | 10 by default, at most **50** | No | An agent reads a few Editions, not hundreds |
| Text of an Edition returned to an agent | **20,000 characters** by default, at most **200,000** (`maxChars`); a longer text is marked truncated | No | Fits a model's context; the full Edition is always on the API |
| Memory for search | About **30 GB of RAM per 10M passages** for the search tables and indexes, beyond PostgreSQL's own; with less, search reads from disk and the 200 ms p95 does not hold | Add RAM | Measured at 10M (S11): cold reads were 75 to 90% of search time; see [SIZING.md](SIZING.md) |

## Graph queries (S9)

| What | Limit | Change it? | Why |
|---|---|---|---|
| A query's request body, and its text | **64 KiB**, and **32 KiB** of SPARQL | No | |
| A query's plan | **48** triple patterns and **1,000** VALUES rows | No | Bounds the SQL one query compiles to |
| Rows, and time | 1,000 rows and 10 s by default; at most **10,000** rows and **30 s** (MCP: 100 rows by default, at most **500**) | Per query | A cut answer says so (`truncatedBy`) |
| Queries at once | **2** per caller (429 beyond); **16** per node, shared by everyone | `suci.graph.query.node-concurrency` | One caller cannot take a node's graph |
| An ASK answered no with a repeated path at its depth cap | `truncated: true`, `truncatedBy: DEPTH`: the pair may lie further than 8 steps away. A yes is never cut | No | A no that may be wrong says so, as a cut SELECT does |
| Routes in `GET /api/v1/graph/kgs` | Only ontologies bound (now) at a node the reader may read, or above one | No | A route bound only elsewhere would say what is bound where the reader cannot see |
| Domain KG slugs | One namespace for the installation; a slug in use anywhere is refused with one neutral sentence (that it is in use cannot be hidden from someone proposing it) | No | Slices carry the slug in their IRIs |
| Query forms | SELECT and ASK, with property paths (`/ | ^ * + ?`); GROUP BY, aggregates, MINUS, EXISTS and negated property sets are refused by name | No | |

## Audit and the lake

| What | Limit | Change it? | Why |
|---|---|---|---|
| Audit log window on one request | 7 days by default, at most **3,650 days** (10 years) | No | |
| Privileged reads listed | Last 30 days by default, **500** entries | No | |
| Lake audit | Checks **everything**; reports the first **200** problems | No | A broken lake shows the scale of the damage without flooding the report |
| How long the lake keeps an Edition (Object Lock) | Set per Library or Wing (`retainDays`); Object Lock cannot be shortened once written | Per node | WORM: SEC 17a-4, FINRA 4511 |
| Lake formats | **delta** or **iceberg** (`suci.lake.format`). An **aerospike** lake (the format, or an `aerospike://` root) is refused at start in one sentence | No | The Aerospike client is left out of the server's build: it brings gnu-crypto, whose pom says GPL. The build's enforcer fails if `com.aerospike:*`, `org.gnu:gnu-crypto` or `org.luaj:*` reaches any class path |
| Delta and Iceberg compared | The same 200 Editions, their facts and table rows, and the shred outcomes are equal in both (`LakeParityTest`); the audit, publish, shred and Object Lock tests run in both. The **number** of a table version is not comparable: Delta's is a log entry, Iceberg's a snapshot id (recorded in a card's `lake_snapshot_ref` `@<n>`, and read back at exactly that one). The Object Lock test needs a MinIO (it runs, for both formats, where `SUCI_TEST_S3_ENDPOINT` is set) | No | A JDBC or REST Iceberg catalog is not supported: the table is found by its folder (`version-hint.text`) |
| Lake files seen by the Dock's loads | **None**: the Dock's lake runtime is pinned to an empty lake folder of the node's own (`<work>/lake-handover/<node>/no-lake-files`, removed at start) and names no other lake source; nothing is read from `-D` properties or environment variables | No | Since Sūci Lake 0.2.0 each load that names a table's folder reads the runtime's lake files to refuse a folder inside an unmanaged lake; a stray lake file must not be able to stop the Dock's appends |
| A postgres lake (Sūci Lake 0.2.0, for other uses of the lake library) | Must set `database.tls.enabled: true` in a bank deployment; the library accepts a plain connection otherwise | n/a | The Dock itself uses delta or iceberg only |

## Logs and temporary files

| What | Limit | Change it? | Why |
|---|---|---|---|
| The lake's libraries (Parquet, Delta, Iceberg, Hadoop) | Log at **WARN** | Spring's `logging.level.*` | At INFO they wrote three lines per file read: 250 MB in 40,000 Editions |
| Temporary files | In the node's own folder (`SUCI_TEMP_DIR`, else `<SUCI_HOME>/tmp`), never `/tmp` | `SUCI_TEMP_DIR` | See [CONFIGURATION.md](CONFIGURATION.md#temporary-files) |

## Servers

| What | Limit | Change it? | Why |
|---|---|---|---|
| Database connections per node | 10 by default; 1 to 500 | `suci.database.pool-size` (`SUCI_DB_POOL_SIZE`) | Nodes × pool must stay under PostgreSQL's `max_connections` |
| Nodes in a cluster | **No limit set**; tested with 2 | n/a | All share one database, one lake, one keys folder or KMS |
| Heartbeat | 5 s by default; a node unheard for 3 beats is out of the cluster map | `suci.cluster.heartbeat-seconds` | |

## Measured

What has been run, rather than what the code allows. Every figure has a test or a run behind it.

| What | Result | How |
|---|---|---|
| Failover | 60 uploads from 4 threads, one node killed outright and restarted: 60 accepted, exactly 60 Editions, all done within seconds | Two nodes, two consoles (Sprint 6) |
| Leakage | 2,833 probes by 13 people and agents over REST and MCP: 0 disclosures, 0 misses | `SuciServerTest#theLeakageSuiteFindsNothing` on every build |
| Bulk graph load (rebuild mode) | **150k–210k quads/s** end to end for 10M quads (200 graphs, 4.6M distinct terms, 8 parse workers). Parsing and COPY run at about 1M quads/s; the 64 per-partition index builds and the term dictionary take the rest. The target is 500k/s | `--workers`, `--index-workers`; PostgreSQL `max_wal_size` and `shared_buffers` | Measured in Sprint 8 on the shared development machine (load 20–30), with PostgreSQL at 128 MB shared_buffers. Rerun with `SUCI_LOADER_QUADS=10000000` |
| Ingest, one node | **547,226 Editions** (of a planned million; stopped by the owner at 55%), 10 Libraries, 10,000 Volumes: every one through the Dock, 0 failed, 0 duplicated (one resumed run). 150–210 Editions/s on its own (upload p50 about 95 ms, p99 about 140 ms); 14/s while another project's build took 9 cores. Random sample of 50: all VERIFIED; lake audit of one Library (55,000 cards, 110,000 files): INTACT in 32 s. About 13 KB of lake and 24 KB of database per Edition | Sprint 6 scale run: small Markdown documents through the real API and Dock, 16 writers, one server at low priority |
| Ingest with the Sprint 10 triggers | **20,000 Editions** a run, 2,000 Volumes, 16 writers, 8 Dock workers, every one published, 0 errors. Triggers on: 91 uploads/s, all published at 59/s end to end. Triggers off: 75/s and 62/s. A first run with triggers on stalled twice on the machine's disk (p99 6–11 s), giving 37/s and 30/s. The target is 150/s, not reached here: the machine was at load 16–31 from other projects' builds. Before `work_queue_open` the Dock's claim walked every finished row (85 ms a claim at 110,000 rows), and the Dock published 7 Editions/s | Sprint 10 run on the shared development machine: S6's scale rig against the s10-foundation build, with the epoch, publication-log and notify triggers on, and disabled |

## Graph relay and long transactions (S8)
The graph outbox relay applies a change only once every older transaction has finished. PostgreSQL tracks this across the **whole server, every database included** (`pg_snapshot_xmin`). A long-running transaction anywhere on the same PostgreSQL server — another application, a forgotten `psql` session, a backup holding a snapshot — therefore delays graph updates until it ends. Nothing is exposed early; updates are only late. Give Sūci its own PostgreSQL server, or alert on transactions older than a few minutes (`pg_stat_activity.xact_start`).

## Term dictionary after crypto-shredding (S8, closed in S9)
Shredding an Edition drops every graph of its card (the Edition graph, Domain KG slices and Tier 2 mention slices), their outbox bodies, extractions, facts, chunks and vectors, and since Sprint 9 the dictionary terms (`rdf_terms`) that only those graphs used. WAL archives and database backups keep what they held until their own retention ends. Since the S10 gate, `FactsServerTest` plants a canary in a shredded Edition's title and a table cell and finds it in no text, varchar, JSON, array or bytea column of any table in schema `suci`, and in no byte of any file under the server's home (the lake included); the scan is shown to find a canary that is there.

## Tier 2 entity extraction (S9)
- **Throughput.** Measured with the real GLiNER worker (`gliner_medium-v2.1`, ONNX FP32, CPU only) on a heavily loaded shared host (24 cores; load average 22–31 from other builds):
  - 1 worker process: 0.79 windows/s (0.41 documents/s);
  - 4 worker processes: 0.89 windows/s (0.46 documents/s).
  Windows are at most 384 words, and documents averaged about 2 windows. The test corpus is dense in mentions (about 100 per document). These figures are lower bounds; the scaling across processes has to be re-measured on a quiet machine before it is quoted.
- **Determinism.** 200 documents give byte-identical rows, `resultSha256` and `sliceSha256` across a worker restart and a change of process count.
- **Window size.** A window is counted in words (the worker's own word pattern), not model tokens, because the protocol gives no token count. A paragraph longer than 384 words is cut after its 384th word.
- **Transport.** The worker is reached over plain gRPC on a local or private network. Mutual TLS between server and worker is planned. Until then, run the worker on the same host or on an isolated network segment. The production profile refuses to start with the worker off this host unless `suci.extract.tier2.allow-plaintext-remote=true` says that segment is trusted, and refuses Tier 2 with no pinned `model-sha256`. No Admin override row may set a `suci.extract.tier2.*` key.
- **When the worker is down.** With Tier 2 enabled for a subtree, an Edition there waits (it is not published) until the worker answers.

## Graph property paths (S9)
- **Depth and seed limits.** A repeated path (`*`, `+`) follows at most 8 steps. When stopping there leaves a further pair unreached, the answer is marked `truncated` with reason `DEPTH`; the flag is computed from rows in the reader's scope only. A path seeded from a join starts from at most 10,000 distinct nodes; beyond that the query is refused before it runs. A path that can match zero steps needs a constant, or a variable bound by the preceding patterns, at one end.
- **Temporary space.** A recursive path can need a lot of temporary space. Give the server's database role a ceiling at deployment, as a superuser: `ALTER ROLE <suci_app_role> SET temp_file_limit = '2GB';`. A query that reaches it is answered like one that ran out of time. The statement time limit is never unlimited. With no ceiling (`-1`) the server warns at start, and the production profile refuses to start unless `suci.database.allow-unlimited-temp-files=true`, in which case the readiness check lists it under `warnings`.
- **Timing of predicates used only in hidden graphs (closed in Sprint 10).** In Sprint 9 a term used in many statements, all in graphs the reader cannot see, made a query measurably slower than a term that does not exist (50,000 hidden uses against none: K-S p = 6.8e-147). Sprint 10 reads every pattern scope-first: graph by graph from the reader's scope, through the `(g, p, s, o)` and `(g, p, o, s)` indexes, with each constant hidden from the planner's statistics. Measured on the shared machine (load 7–9): hidden median 2,819 µs, nonexistent 2,900 µs, K-S p = 0.36 (`PgGraphTimingTest`, opt-in). Timing on a loaded machine is not proof.

## Scope-first graph reads and caches (S10)
- **Cost of scope-first reads.** Every pattern is read once per graph in the reader's scope: one index probe per in-scope graph. A pattern whose predicate is a variable reads all of each in-scope graph. A reader whose scope holds thousands of graphs pays for each one, even when only a few hold the term. The planner estimates each probe from the column's average, never from the constant, so it does not choose a cheaper plan for a rare term.
- **Index size.** The two scope-first indexes `(g, p, s, o)` and `(g, p, o, s)` cost about the same as the four that were there before, taken two at a time. Measured on 1.05M quads (200 graphs, written row by row): 66 MB and 69 MB, against 63–65 MB for each of the other four and 68 MB of table. Indexes go from 269 MB to 410 MB, about 130 bytes more per quad.
- **Cache epochs move in the changing transaction.** Triggers bump the cache epochs, once per epoch per transaction. `bump_epoch` updates that epoch's one row in `cache_epochs`, so two transactions that change, for example, role assignments queue on that row until the first one commits. Short writes see this as a few milliseconds of waiting. A long transaction that changes permissions holds every other permission change until it ends.
- **The triggers can be bypassed.** A superuser, or a session with `session_replication_role = replica`, can change the tables without the epoch, publication-log or notification triggers firing, and caches then serve stale answers until the next bump. Only the bulk loader bumps an epoch from Java (`graph-bulk`, once per load).
- **Every cached answer costs one read of the epochs.** Before a cache is used, `SELECT cache_name, epoch, now() FROM cache_epochs` runs on a pooled connection. A notification never replaces this read. A graph read takes one reading for the whole scope. Each `Authority.holds` takes one too.
- **Failing closed costs latency.** While a node's listener connection is down or reconnecting, every cache is bypassed and every answer is computed. Measured on the loaded shared machine (`EpochDifferentialTest`): a card-scope lookup has a median of 37–138 µs with the listener up and 1.2–5.2 ms while it is down (four runs). The listener reconnects with backoff from 100 ms up to 5 s.
- **One widening waits for the next bump.** No epoch moves when a principal is created. If an agent's key was issued by someone who was not a principal, and that principal is created later, the agent's rights widen only at the next `acl` bump: any grant, role or membership change, or a node move. This only delays a widening; it can never widen early. (A new Library bumps `acl` and `library-card-scope` through its own row trigger.)
- **VisibleNow waits for the snapshot horizon.** It reads `publication_log` with `OutboxCursor`, so a long transaction anywhere on the PostgreSQL server holds it back. While it is behind, the log head is past its applied position and its readers use SQL. It is never wrong, only slower. It holds card numbers up to 2^31−1; beyond that it reports itself not usable.
- **VisibleNow memory and refresh.** The bitmap is copied only when it changes. Each node recomputes everything every 10 minutes, and the documents a log row names after reading the row. A date boundary (effective, expiry, window) is queued, and until it is recomputed the view is not usable past it.
- **A shred during a bulk load.** Dropping a shredded Edition's graphs takes the term dictionary's lock exclusively, and a bulk load holds that lock shared for the whole load. A shred now waits at most 5 seconds for it. It then gives everything back (its key row, and its place in the lock's queue, so Dock graph writes no longer wait behind it) and tries again, up to 6 times with growing pauses (about a minute and a half in all). After that it fails in one sentence with the key untouched, and the custodian runs it again once the load ends.

## Graph Lens (S10)
- **Off by default.** `suci.graph.lens.enabled=false`. Turned on, it runs only over the built-in `postgres` graph provider; with any other provider it stays off.
- **What it answers.** Only the edge reads of `GET /api/v1/graph/neighbourhood` with `hops` of 2 or 3. Labels and types still come from SQL. Everything else goes to SQL: a 1-hop neighbourhood, `expand`, the node page, SPARQL text, `POST /graph/query`, MCP, and every as-of read. Anchored paths, shortest paths and LOD summaries are not on the Lens. The only door that takes an anchored path is SPARQL text, which goes to SQL. The Lens does not hold `rdf:type` or label statements.
- **Correctness does not depend on the Lens.** Every Lens answer is confirmed in one SQL statement at its `now()`. That statement checks each graph the answer used against the reader's scope and the publication rule. It also reads the `graph_outbox` and `publication_log` heads and the `graph-bulk` epoch. If any check fails, or a window boundary has passed, the whole neighbourhood is computed again in SQL. The head check also covers read-your-writes: an answer read before the caller's own write is behind the head and is not used. A confirmed Lens answer is the state at its confirm, a few milliseconds after the request began. The same request answered in SQL reads as of the request's start (the reader's scope is still taken at the start). Under concurrent writes, every edge the Lens answered was in SQL's answer from just before it or just after it (`LensDifferentialTest`, no lock: 678–764 answered per run, none outside). While ingest is running the Lens mostly falls back, and is then slower than SQL alone, because it does the work twice. A fallback has what is left of the explorer's 20 s budget, not a fresh one.
- **Explorer row cap.** The explorer's edge reads now fetch only the edges it draws: an IRI at both ends, and a predicate other than `rdf:type` or a label. The cap of 5,000 rows per read now counts drawn edges only. Before, literals and types counted too.
- **Cost of a read.** Each vertex's edges are kept in one run per graph, in graph order. A read opens only the runs of graphs the reader may read. Any stretch of graphs outside the reader's subtrees is skipped with one binary search and never read. So a read does not cost more for statements in hidden graphs. Measured with the Lens on (`LensHiddenEdgesTimingTest`, 600 a side), comparing a visible anchor with 1,000,000 statements in 4 hidden graphs against one with none: D = 0.04–0.05, p = 0.43–0.71 in two runs, and the two medians within 0.4 ms of each other in each run (18–27 ms). Three costs remain, each counted per graph, never per statement:
  - one binary search for each stretch of hidden graphs that lies between graphs the reader may read;
  - one step for each graph inside the reader's subtrees whose Edition the reader cannot see now (held, withdrawn, outside its window);
  - one step for each graph reloaded since the last build (the overlay).
  A read has a budget of 1,000,000 steps and the request's deadline; past either it goes to SQL. A read never waits for the lock: when the worker holds it, the read goes to SQL.
- **The confirm step reveals ingest activity.** A Lens answer that falls back takes longer than one that is confirmed. A fallback happens when anything at all was written since the Lens last caught up. So the timing can show that some write happened somewhere, but not what was written or where. A hidden anchor and a missing one both get their 404 before the Lens is asked. Measured with the Lens on (`LensServerTest`, 600 a side): D = 0.03–0.05, p = 0.39–0.92 in four runs.
- **Health.** The open `/api/v1/health/ready` says only `enabled`, `state`, `reason` (when it is not answering) and `maxMemoryMb`. Sizes, outbox position, lag and the answered and declined counters move with the data, so they are only at `GET /api/v1/admin/graph-lens`, for administrators. Anyone else gets 404.
- **Memory.** The snapshot is off-heap, in an explicit arena that is freed when the snapshot is retired, after readers have drained. Measured: 47 MB per million edges (200k edges, 40k IRIs and 400 graphs: 9.4 MB). Grouping by graph costs 12 bytes for each (vertex, graph) pair in each direction, on top of 16 bytes per edge. Graphs reloaded since the last build sit in an on-heap overlay until it passes 5% of the snapshot's edges, and are then folded into a new snapshot. Every allocation of a build or a fold is checked against `suci.graph.lens.max-memory-mb` (default 2048) before it is made. The peak is about twice the snapshot:
  - during a fold, the old snapshot and its overlay stay in use while the new one is built;
  - during a rebuild, the old snapshot is freed first (a rebuilding Lens answers nothing), and the copy of the statements plus the new snapshot are held together.
  The estimate before a build counts the object edges the Lens last held. At the first build there are none, and the copy stops as soon as it and the room the snapshot will need would pass the ceiling. When a build or fold would pass it, the Lens frees what it holds, answers nothing and reports `DISABLED_MEMORY` with the reason. It stays disabled until the node restarts.
- **Builds.** At start, and whenever `graph-bulk` moves (the bulk loader, a node move), the Lens rebuilds in full from one exported snapshot, copying the `rdf_quads` partitions over `build-threads` pooled connections. Until a rebuild finishes the Lens answers nothing. On this machine, 200k edges build in 0.2–0.45 s. The 10M-vertex figures are the benchmark's.
- **Lag.** The Lens answers only when it has caught up with the outbox within the last 2 s. Its outbox cursor, like VisibleNow's, waits for the server-wide snapshot horizon, so a long transaction anywhere on the PostgreSQL server holds it back, and SQL answers meanwhile.
- **Speed.** Measured on the loaded shared machine (load 20–45): 200k edges in 400 graphs, 24 two- and three-hop neighbourhoods with a limit of 500, all byte-equal to SQL. p50 was 1.6–3.4 s with the Lens against 3.1–6.6 s in SQL (1.5–3.1× over four runs), and p90 was 6.8–11.7 s against 11.8–19.5 s. The time left with the Lens on is the SQL reads of labels and types, which read scope-first, once per graph in the reader's scope, plus the confirm statement.
- **Placing a live graph by hand.** `PgTransactionalWriter.place` on a graph that already has statements rewrites its place without an outbox row. A graph moved out of a reader's scope this way is caught by the confirm step. A graph moved in is missed until the next rebuild. Only tests call it today.

## Tier 3 language-model gateway (S10)
- **Off by default, and no model shipped.** With no `suci.llm.providers`, or no policy turning it on for a subtree, nothing is sent anywhere. No model weights ship with Sūci. The local open-weight model to certify and record in `models.lock` is still for the owner to choose. Until then the tests use the stub provider only, and no test opens a connection off this host.
- **Residency.** A subtree's policy sets how far a passage may go (`local`, `bank-cloud`, `external`). ENVELOPE and personal-data Editions go to `local` providers only, whatever the policy says. The production profile refuses to start with the stub provider, or with an `external` provider unless `suci.llm.allow-external=true` carries the owner's Ed25519 signature over the exact provider list (`suci.llm.allow-external-signature`, `suci.llm.owner-public-key-file`). `suci.llm.*` are launch settings only: no Admin override row can set them. The residency class of a provider is what its configuration says; Sūci does not check where the endpoint really is.
- **Redaction** covers the Edition's Tier 1 identifiers and Tier 2 PERSON mentions, matched as exact text. A name written another way (initials, another spelling, a different case) is not redacted. An Edition with Tier 2 off has only its identifiers redacted.
- **Nearest policy wins.** Narrowing a parent does not narrow a child that has its own policy, except through `locked` (an MNPI Wing): a lock turns Tier 3 off for the whole subtree below it.
- **Budgets** count tokens and cost in the budget's own currency, with no conversion. A cost budget in another currency than the provider's prices refuses the call (`POLICY`). A reservation is the most a call can use: request bytes (a token is never less than a byte) plus the provider's `max-tokens`. Setting a budget again carries over what the old one used in the current period; a call already in flight settles against the old one. Periods are UTC days and months. A reservation whose node stops mid-call is given back by the sweeper after `suci.llm.reservation-seconds` (default 300).
- **Replay.** A re-run replays the recorded answer of the same Edition, model digest, template, schema, parameters and (redacted) passage, and writes nothing new. A cache miss writes a new generation of `extractions`, `facts` and slice rows beside the old ones. Tier 3 is outside the bit-identical claim; its claim is "replayable from the record". A provider that ignores the seed or changes its model behind the same digest answers differently on a miss.
- **Output checks.** An answer outside the JSON Schema is `INVALID_OUTPUT`, and none of it is used. An item whose span is not in the passage verbatim, or whose value is not in its span, is dropped. Grounding proves that the text is in the document, not that the model read it correctly: a value taken from the wrong span still passes.
- **Passages.** A document is cut into passages of at most `suci.llm.passage-chars` (6,000) characters at paragraph breaks, and at most `suci.llm.max-passages` (64) of them are read; the rest is reported as `truncated`. A fact that spans a cut is not found. Tier 3 reads text documents only.
- **Evidence and shredding.** `llm_calls` keeps the prompt as sent and the answer as received: sealed under the Edition key for ENVELOPE Editions, in plaintext for protection NONE (as the Edition itself is stored). Shredding deletes the Edition's calls with its extractions, facts and Tier 3 slice. The budget ledger keeps only call ids, token counts and costs. WAL archives and backups keep what they held until their own retention ends.
- **Caching.** The policy is read from the database on every call; the `llm-policy` epoch is bumped by a trigger, for the epoch caches (s10-epochs) to use.

## Facts and document tables (S10)
- **Tier 1 only, by rule.** Quantities are read by fixed patterns (`tier1/1+quantities/1`): money, percentages, basis points, ratios, durations, dates, counts, the comparison words before them, and table cells typed by their own text or their column's header. A value written in words ("five million"), a value split across lines, or a comparison phrased other than the listed words is not read. Tier 2 finds no facts.
- **Measured on a golden set we wrote ourselves.** 338 marked values in three Markdown documents: precision 0.997, recall 0.994. The same author wrote the patterns and the set, so these figures are an upper bound until a set written by someone else is scored.
- **Concepts.** A fact's concept is the nearest dictionary term in its sentence, or for a table cell the term in its row label or header; otherwise a cell names its column (`urn:suci:column:<slug>`) and a prose value has none.
- **Built-in slices are read only when named.** Each Edition's facts and Tier 2 mentions are graphs of their own (`urn:kg:facts/<card>`, `urn:kg:mentions/<card>`), left out of every query unless `kg` names `facts` or `mentions`. MCP `query_graph` takes `kg` too, under the agent's own Library Card.
- **Written before the gate.** Mentions (`extract2`) and facts (`facts`) are written before `validate`. A held, withdrawn or superseded Edition keeps them, and the publication rule keeps every reader, curator and its acquirer from reading them (`SliceLeakageServerTest`). A withdrawn Edition's slices stay in the database until it is shredded.
- **The lake copies.** After publication `lake-tables` writes `suci_facts` and `suci_tables` (one row per table row) in the Library's lake. Each Edition's rows go in one commit, and a commit is idempotent per batch for the UTC date it is written on; a retry looks for the Edition's rows first. Cells of an Edition with protection NONE are plaintext and readable by any engine given the lake path. All other cells are sealed under the Edition's key, beside its card id, Edition, Volume, protection, key id and row position only. Outside engines do not apply Sūci's scope: whoever can read the lake path sees those keys for every Edition. Shredding deletes the database rows and drops the slice; the sealed lake cells stay, unreadable.

## Search passages (S11)

- **Search comes back in the background.** After search is turned on again for a subtree, or a document is moved out of a switched-off one, its Editions are indexed again by jobs (`reindex`, then `embed`), newest first; until its job has run, a document is not found. The jobs have their own workers on each node (`suci.dock.background-workers`, 2), so new documents never wait for a free worker behind them, though they share the machine and the database. There is no progress report yet: open work is in `work_queue`.
- **A search ranks at most 1,000 passages a language** (5,000 until S11 search speed 2). When more of what the reader may see matches, the query's rarest terms choose which, and the answer says `truncated`. An as-of search covers at most 2,000 documents; wider is refused at once. The cap was set for p95 under 3 s at 1M; at 10M, 480 documents already pass the 10 s timeout ("Search at scale (S11)").
- **Which 1,000, when a common term is cut.** For a carved scope (the words "scope" route, and every as-of search), a cut keeps the rarest terms' passages first and, within a term, the lowest passage numbers. For the reader of every Library (the "stop" route through the GIN index), it keeps the rarest terms' passages first and, within the term that fills the 1,000, the first in storage order; that choice may differ after the table is rewritten (a `VACUUM FULL`, a reload, updated rows), so a cut answer can change while nothing the reader sees has. An answer that is not cut is the same by both routes. Either way the kept 1,000 of a common term are an arbitrary sample: that is a quality limit of ranking without a corpus-wide top-k, not of speed.
- **Scope keys (S11 search speed 2).** A search tests a passage's place by keys on its row (its Library, the node at depth 2 above its document, its document's parent, the document), read from the reader's rule and the nodes it reaches; a denied subtree is never opened. A Card whose carve-outs need more than 20,000 keys is refused, now and as of: "This search's scope is carved too finely to search: narrow it with under." (The old route for it tested each row's place in the tree, and its time followed the size of what it denied; it is gone.) The refusal depends only on the reader's own rule and the visible nodes the cover reads. A move rewrites the keys of the moved documents' passages in its transaction: moving a Stack to another Wing costs time in proportion to the passages under it.
- **How long a search takes reveals nothing hidden, by construction, and is padded to a 25 ms step (R2 routes).**
  - **Padding.** Each lane's database work (words, meaning, concepts) ends on a whole 25 ms step from its start (`Pad`).
  - **Routes.** The index routes (words "stop" through the GIN index, meaning by unfiltered HNSW) run only for a reader of every Library, whole, with nothing denied: nothing in the index is hidden from that reader. Every other reader takes the routes that read only their own documents, by the cover's keys: words "scope" and meaning "exact". A lane refuses an index route for any other scope.
  - **The gate** is the order-balanced paired shift between two copied databases that differ only in hidden plants, two-sided, within max(0.5 ms, 2%) (`SearchRoutesLeakageTest`, and `bench --leakage` at 1M). It passes for every route a carved reader can reach. The earlier residuals, measured on routes that no longer run for a carved reader, are kept as history in "Search at scale (S11)".
  - **What a reader can tell.** A reader missing one Library of several gets the carved routes and can tell from a search's time that another Library exists, and nothing more. The words-skipped answer (over 400,000 passages), the 2,000,000-passage refusal and the too-fine refusal reveal only the size of the reader's own scope: they are counted over `chunk_index_documents` by the reader's own cover keys, visible-now Editions only, against fixed thresholds, and the reader of every Library is never counted.
- **A lane past its budget is left out.** In a search of now, a lane whose statements take more than 500 ms (`suci.search.lane-budget-millis`, 50 to 10,000) is cut off by the database and the answer names it in `"late"` (for example `["vector"]`); the other lanes answer. Whether a lane is late can depend slightly on hidden rows, so the budget is a safety net, and the gate is fewer than 1 search in 1,000 with a late lane. As-of searches have no budget (10 s a statement).
- **Search by meaning is a little under exact for a carved scope, and approximate for the reader of every Library.** For every carved scope, whatever its size, the bits of the scope's documents are scanned exactly and the nearest 1,000 are ranked again by their full vectors (recall@10 at 1M: 0.975 to 1.0; at 10M: 0.96 to 1.0). The reader of every Library uses the HNSW index unfiltered, at `ef_search` 200, `relaxed_order`, at most 20,000 rows scanned (recall@10 at 1M: 0.96; at 10M, synthetic vectors, ties counted: 0.58 at 200, 0.93 at 800). The gate is recall@10 of at least 0.9 on the bench corpus; it is not met at 10M at the server's `ef_search`.
- **The terms of a passage are readable in the database**, for an encrypted Edition too: they have to be searched. Shredding deletes them; WAL archives and backups keep them until their own retention ends.
- **One keyword path.** Keywords are found through PostgreSQL's GIN index and ranked in Java with frozen statistics; pg_textsearch is installed but not used in R2.
- **One embedding model.** The model in use is fixed in `embed_model_used()`; a second model needs `search.model.set` first.
- **The shred vacuum needs `pg_read_all_stats`** to see other sessions' snapshots. The schema grants it where it can. Without it the vacuum may run while a snapshot still sees deleted passages; it then reports nothing as done and tries again, because PostgreSQL said it kept rows.
- **Search by meaning always finds something.** It gives the nearest passages in scope, however far they are: a query nothing answers still gets hits, ranked after any that match its words. For a carved scope they are found by bits re-ranked by full vectors; for the reader of every Library through the HNSW index: approximate either way (above).
- **A document is found by its title and its Volume's name as they were when it was indexed.** Renaming the Volume queues its documents to be indexed again. Changing `suci.search.default-language` does not: ask for it with `POST /api/v1/search/reindex`.
- **The re-index sweep** (`suci.search.reindex-sweep-seconds`, 60) finds published Editions never indexed, or indexed by another chunker, analyzer or reader version, at most 500 at a time. It looks only at Editions with an active key and, of those without a key, at the one a reader sees now: an older Edition with no key keeps its old passages, or none, so an as-of search may miss it. While nodes of two releases run, versions are not compared.
- **Headings are plain text.** An encrypted Edition's passage text is sealed under its key, but its headings are not. Shredding deletes both.
- **Vectors are plain, like the headings.** A vector says roughly what its passage is about, and searching needs it in the clear, so `chunk_vectors` and `chunk_index` are not sealed. A vector can give back the gist of its passage, so for a sealed Edition the database holds something close to its text until it is shredded; for MNPI, turn search off for the subtree (`search.index: off`). Shredding, or turning search off, deletes them in the same transaction.
- **What a shred leaves on disk.** Deleted passages, terms and vectors stay in dead rows and index entries until the `shred-vacuum` job vacuums `catalog_chunks`, `chunk_vectors` and the Library's `chunk_index` partition, one vacuum for all the deletions waiting (looked for every `suci.search.vacuum-seconds`, 30). It waits while any transaction or replication slot can still see the rows, so a long report or a stopped replica delays it. A vacuum frees the space but does not overwrite it: the bytes can stay in the data files, and in free disk blocks, until PostgreSQL or the disk uses them again; only disk encryption, or `VACUUM FULL` and a reindex, covers that. WAL archives, replicas' files and backups keep them until their own retention ends. The server's database role must own the tables, or the job fails and logs it. The other tables a shred deletes from (extractions, facts, Tier 3's calls) wait for PostgreSQL's own vacuum, and so do passages replaced by indexing again.
- **In mode `worker`, passages go to the embedding worker in the clear**, over plain gRPC, sealed Editions' too (in mode `in-server`, the default, they never leave the server). The production profile refuses a worker off this host unless `suci.search.embed.allow-plaintext-remote=true`.
- **Vectors are outside the bit-identical claim.** They are the same on the same model file, ONNX Runtime and kind of CPU, which the job records with `vectorsSha256`; they are stored once and never computed again for a passage that has one.
- **A passage longer than 512 tokens is cut** in its vector, not in the word search; the job's detail counts them (`truncated`). Dense tables and numbers reach that before the 320 words a passage may have.
- **An Edition can be without vectors for a while.** The job gives up after `suci.dock.max-attempts` tries (about a minute with the default 5); the sweep queues it again an hour later, and also Editions published before the worker was named. Until then they are found by their words. An Edition the worker always refuses is tried once an hour.
- **A document that takes longer to embed than `suci.dock.claim-seconds` is taken again**, and both runs work until the later one ends; what is stored is kept. Background work is taken newest first, so under a steady stream of new documents an old backlog waits.
- **Showing an Edition again adds its vectors to the HNSW index in that transaction**, so releasing a very long document takes longer than hiding it.
- **Speed.** In mode `in-server`, see "In-server embedding (S11)" below. One worker process embedded 8.5 passages/s of about 176 words (24 cores, load average about 6 from other work, so a floor). To be measured again on a quiet machine.

## In-server embedding (S11)

- **A model out of the box.** multilingual-e5-small (MIT) is kept in the `suci-models` repository, in `multilingual-e5-small/` (suci-server pins its `pieces.json`; a clone of suci-server alone has no model bytes, and its history keeps the ones committed before Sprint 12): `model.onnx` cut into ten pieces of at most 49,000,000 bytes, `pieces.json` with every file's and piece's size and SHA-256. With no embed setting, the server joins the pieces into `<suci.home>/cache/models/<model>/<sha256>/model.onnx` (471 MB free needed; about 3 s), checks the joined file against `embed_models.sha256`, and loads it with ONNX Runtime 1.32.0 (CPU only), on a background thread, so the start is not delayed. A later start hashes the joined file (1–2 s) and reuses it. Until it is loaded, and if it is not, search answers by words and concepts.
- **Missing or altered pieces.** A missing folder, manifest or piece, a size or SHA-256 that is not the manifest's, a manifest that does not pin the hash in `embed_models`, a joined file that does not hash to it, too little space, or a native library that will not load: the model is not loaded, nothing is embedded, and the server still starts. One sentence says why, in the log (ERROR), in `GET /api/v1/health/ready` (`embedder.problem`, never DOWN), and in the audit (`embed.model.load`, FAILED; ALLOWED when loaded). A damaged joined file is deleted and joined again from the pieces. The next start tries again; nothing is repaired or downloaded.
- **Identical to the worker's vectors on this machine.** The 60-text EN/FR/DE fixture gave equal token ids and bit-identical 16-bit vectors (cosine 1.0, 0 of 23,040 values differing), and 5,000 lines across 19 scripts gave equal token ids. Vectors from either path are stored under the same model. The claim stays the contract's: identical on the certified image and CPU kind (here AVX-512), not everywhere.
- **CPU sharing.** One model in memory (about 0.5–0.7 GB of native memory, outside the Java heap). Passages are embedded on `suci.search.embed.passage-threads` threads (a quarter of the cores, 1 to 16; 6 on a 24-core machine), each text run on its own with one ONNX thread. Readers' queries have their own `query-threads` (2) that passages never take; a query waits at most 3 s for one, then words alone answer. The model shares the machine with the server and PostgreSQL: on a small node, lower `passage-threads`.
- **Speed (measured, 24 cores, load average 11–14 from another job).** 6 passage threads: 57 passages/s of about 182 tokens (2,000 passages in 35 s), 324/s of about 25 tokens; one worker process gave 8.5/s. Queries while passages were being embedded: p50 11 ms, p95 15 ms (200 queries).
- **A node whose model failed** queues no embed job at publication. The re-index sweep may still queue Editions without vectors; their jobs give up after `suci.dock.max-attempts`, as with a worker that is down, and are found by their words.
- **Repository size.** The pieces add about 487 MB to the repository for good, and as much again for each model change. Lanes that do not need them can leave `models/` out with `git sparse-checkout`.
- **Platforms.** The ONNX Runtime jar carries native libraries for Linux x86-64 and arm64, macOS arm64 and Windows x64; the library is unpacked to `java.io.tmpdir` (`<suci.home>/tmp`). Paths, the join and the atomic move are portable, and POSIX permissions (`rwx------`, `r--------`) are set only where the file system has them. Tested on Linux x86-64 only; Windows is untested.
- **Native code in the server's process.** ONNX Runtime runs as native code inside the server's JVM, so a fault in it stops the node. Its only input is token ids from Sūci's own tokenizer and a model file pinned by SHA-256; the native library is unpacked to `<suci.home>/tmp` and its hash is not checked. Carried to R3: an option to embed in a child process, and a check of the native library's hash.

## Access Explorer (S11)

- **As-of answers use today's paths, sponsors and role definitions.** Node moves, an agent's sponsor (and whether the sponsor is active) and what a role permits are not replayed; enforcement does the same.
- **Only the last deactivation is known.** Someone who left and came back counts as active throughout. A person inactive at the time asked about is DENIED, and `principalActive` says so.
- **Hidden nodes are left out without a word.** The answer to someone asking about themselves may show a subtree as allowed without saying that a part of it they cannot see is denied.
- **Visibility is today's.** What an asker may see is decided as of now, also for an as-of question.
- **Only the Library Card permissions** (READ, WRITE, CURATE, ADMIN) are explained, not administrative ones such as `acl.manage`.
- **The decision is about rights.** With `edition`, whether readers are shown that Edition is given beside it as `state`.
- **`who` lists those a line names, and groups to open.** A person who has access only through a group appears when it is opened. One call looks at no more than 1,000 candidates and may return a short page with a `next`. At most 50 lines are shown per principal and node; past that the answer says `moreChains`.
- **Nothing is cached**, so a large `who` page costs a few statements per candidate.

## PDF text (S11)

| What | Limit | Setting |
|---|---|---|
| Pages | **2,000** | `suci.dock.pdf.max-pages` |
| Characters of text | **10,000,000** | `suci.dock.pdf.max-chars` |
| Heap of the process that reads one PDF | **256 MB** | `suci.dock.pdf.heap-mb` |
| Time for one read | **30 s** | `suci.dock.pdf.seconds` |
| PDFs read at the same time on a node | **2** | `suci.dock.pdf.at-once` |

- **A PDF over a limit, or one that cannot be parsed, is skipped with that reason.** The acquisition goes on and the Edition is published without extracts, facts or passages. The limits on heap and time depend on the machine: a file close to one may be read in one step and skipped in another.
- **Not read:** pages without a text layer (scans; no OCR yet), encrypted PDFs, even those that open without a password, attachments, scripts, form fields, comments, links, bookmarks and document properties. A page without text among others that have it is counted in the extract step's warnings.
- **Columns are read across, not down.** Text is ordered by its place on the page, so two columns side by side give lines that hold both. A table gives one line for each row, with spaces between its cells: Tier 1 finds no table in it.
- **Headings are ordinary lines.** Passages of a PDF have no heading path, and its language is `suci.search.default-language`.
- **Letters without a meaning are lost.** A font that does not say which characters its glyphs stand for gives no text, or the wrong text.
- **The same text needs the same reader.** The claim holds for one PDFBox version (named in the provenance and in each fact) and one Java version, whose Unicode tables order right-to-left text.
- **Every step reads the PDF again.** No decoded text is kept between steps, so none outlives a shredded Edition. A read of a 100-page PDF takes about 0.5 s (0.2 s of it is starting the process), and an acquisition makes up to four, Tier 3 and each MCP `get_edition` one more.
- **The process needs memory beside the server's.** Allow for `at-once` times the heap and about 150 MB more. When all are busy a step waits up to 50 s and is then tried again. A reader who asks MCP for many PDFs takes turns from the Dock.
- **The process is not a sandbox.** It has its own heap, time and an empty environment, but it runs as the server's user. Its jars are copied once to a folder only the server's user may write, under `<suci.home>/tmp`, and are not checked again before each start. OS-level confinement (a separate user, seccomp or a container) is carried to the R3 hardening, before the penetration test.

## Benchmark (S10)
- **What it is.** `suci-eval/bin/bench.sh` (the class is `com.ash.suci.eval.bench.Bench`; a small run is `BenchTest` in every build) makes a database of its own on the test PostgreSQL, builds a synthetic bank KG in it, measures, writes a JSON file and drops everything. It runs under `heavy.sh` and `nice`, with a disk guard that cleans up and stops the run when free space falls under 40 GB. Results of the runs below: `~/suci-bench-scratch/s10-out/bench-10m.json` and `bench-1m.json` (not kept in the repository).
- **The data.** 10,102,485 IRIs, 39.8M quads (35.9M of them edges between IRIs; the rest are `rdf:type`), 100,000 Editions each with a graph, a Domain KG slice of every third Edition (133,334 graphs), 1,000 Wings, 5,000 Stacks and 50,000 Volumes (two Editions each, so half the Edition graphs are the ones readers see). Each graph draws its statements from a window of 1,000 IRIs at a random place, so neighbourhoods cross graphs. A reader is one to a hundred Wings, or the whole Library, with one Stack denied for one in four. A probe starts at a subject in a Wing the reader holds. Readers hold few graphs, so most answers are small (2.9 nodes at one hop, 7 at two); the figures are for what this data gives, not for a dense KG.
- **Scale reached: the full target** (10M vertices, 40M quads, 100k Editions, 1,000 Wings). The size was estimated first from a 1M-vertex run (4M quads, 10k Editions, 100 Wings: 1.53 GB), which gave 15 GB for 10M; the real database was 15.1 GB (13.6 GB of it quads, 11.0 GB of those indexes; the dictionary 1.3 GB). Free disk was 144 GB and available memory 37 GB before the run; the other lane's server verify was not running.
- **Machine at the time (the run started 2026-12-20 05:39 UTC and took 75 minutes).** 24 cores, load average 21.7/34.4/34.5 at the start and 56/39/34 at the end, from other projects' builds. PostgreSQL in a container with `shared_buffers` 128 MB and no memory limit; the run's JVM had 16 GB of heap. Every figure below is a loaded-machine figure, and the tails especially are not a property of the design.

| What | 10M vertices, 40M quads | Notes |
|---|---|---|
| Load (rebuild mode, 8 workers) | **41k quads/s end to end** (968 s). Parse and COPY 302 s, dictionary 45 s, index builds 573 s, analyse 22 s | The Sprint 8 figure was 150–210k/s for 10M quads. Here 4× the data, 6 indexes (two are the scope-first ones), 128 MB `shared_buffers`, load 20–55. The target of 500k/s is not met |
| Directory and cards | 56,001 nodes in 258 s (217/s); 100,000 cards in 12 s (8,200/s); their PUBLISHED events in 6 s | |
| Lens build | **56.6 s**, 35.9M edges, **1,761 MB off-heap = 49 MB per million edges**; the process grew by 2.2 GB resident and 39 MB of heap | The 1M run: 4.0 s, 47.5 MB per million |
| 1-hop, narrow readers (under 25 Wings) | SQL p50 147 ms, p95 473 ms (n=17); Lens p50 2.9 ms, p95 17 ms | |
| 1-hop, all readers | SQL p50 1.5 s, p95 78 s, p99 84 s (n=38); Lens p50 3.8 ms, p95 55 ms, p99 68 ms | The whole-Library and 100-Wing readers hold up to 133k graphs; SQL reads each in-scope graph (see Scope-first reads) |
| 2-hop, all readers | SQL p50 2.7 s, p95 82 s (repeat run; n=22); Lens p50 2.2 ms, p95 5.2 ms | narrow: SQL p50 138 ms, Lens 2.1 ms (n=9) |
| 3-hop, all readers | SQL p50 4.8 s (repeat run; n=7); Lens p50 3.3 ms, p95 16 ms | narrow: SQL p50 124 ms, Lens 1.1 ms (n=2) |
| Anchored path over any of ten predicates, one to three steps, at most 1,000 rows | SQL p50 1.5 s, p95 67 s, p99 74 s (n=40). The Lens declines paths | |
| Publish to the Lens | publish transaction (card, 300-statement graph, event) p50 713 ms, p95 1.4 s. Commit to Lens applied and VisibleNow applied: **p50 70 ms, p95 132 ms, max 6.1 s** (n=30) | one outlier of 6 s |
| Epoch propagation, 3 nodes | commit to both other nodes' listeners: **p50 1.3 ms, p95 2.3 ms, p99 3.9 ms, max 7.8 ms** (200 bumps, none lost) | three in-process clocks on one database, not three servers; ports 19495–19499 were not needed. The run called `bump_epoch` itself; the committed bench fires the bump through a table trigger (`llm_policies`), as a real change does, because a test forbids Java from bumping an epoch |
| Tier 3 gateway against the local stub | whole call p50 119 ms, p95 679 ms, p99 1.1 s (n=200); time inside the stub 0.05 ms, so the overhead is the call. A replay from the cache: p50 77 ms, p95 532 ms | the overhead is the policy, budget and `llm_calls` reads and writes on a loaded database; no model is in it |
| Facts query (200,000 rows over 20,000 Editions) | by concept p50 714 ms, p95 1.8 s; by currency, kind and value range p50 88 ms, p95 3.6 s; the first 100 in scope p50 67 ms, p95 1.4 s (n=100 each) | readers from one Wing to the whole Library |

- **How to read the read figures.** SQL's first run and its repeat are both in the JSON; the table gives the repeat. A probe is one neighbourhood: at each hop one read of the edges out of the frontier and one into it (2,000 rows at most each, the explorer's plan), the new IRIs being the next frontier (2,000 at most). SQL and the Lens are asked the same plans, and their answers are compared (nodes, edges read, the cut flag). Each hop depth had a 10-minute budget, so slow SQL reads cost probes: **one-hop 38 of 40, two-hop 22, three-hop 7**. With n=7 the p95 is the slowest. Treat the 3-hop SQL figures as indications. SQL reads stop at 120 s and answer in part.
- **The Lens differed from SQL in 2 of 67 answers** (one two-hop, one three-hop), and in both SQL's answer was cut (the answers had too few nodes for the row cap, so it was the 120 s limit). That run did not record which limit stopped a read; the bench now counts SQL reads stopped at the time limit (`sqlStoppedAtTimeLimit`) and leaves them out of the comparison. This run is not the evidence for byte equality. What was run in S10: `PgPathConformanceTest`, 160 property-path cases against SQL only (it does not touch the Lens); and `LensDifferentialTest`, 600 random (scope, path) cases with the Lens and SQL compared byte for byte, plus a 75 s run with ingest, holds, shreds and windows going on beside the reads. The contract's 10,000 random cases were not run. Running them, byte-equal, is a condition for turning the Lens on (recorded for S11).
- **The Lens does not make a wide reader's cost go away on a miss.** A Lens answer that falls back (anything written since it last caught up) takes the SQL time above. At this scale that is tens of seconds, and sometimes minutes, for a reader of a hundred Wings. This matters during ingest (see "The confirm step reveals ingest activity").
- **Publish lag has a long tail.** One publish in 30 took 6.1 s from commit to applied. The run did not find the cause (the Lens, VisibleNow and the outbox cursor all wait for the server-wide snapshot horizon, and the other projects' transactions on this PostgreSQL were not controlled).
- **Not re-measured: ingest against the 150 Editions/s target** (the 20,000-Edition check in "Measured" above). It needs a running server and the Sprint 6 rig, and the machine was at load 35–55 throughout; the 59/s end to end recorded there stands, and is still not 150/s.
- **Not measured: the 10M-chunk search p95** (Sprint 11), and the figures for a second Library, a second Lens node, or a Lens under ingest (a Lens that is being fed answers nothing for reads that need the confirm step to fall back).
- **The benchmark's data are not production data.** Edition graphs and slices are written by the bulk loader as plain graphs and then given their cards and places by `UPDATE` (the loader refuses a slice's name, because only the Dock writes an Edition's slices, so slices are renamed after the load). Their dictionary keeps the plain names. The statements are random, so selectivity and degree (a mean of 3.6 edges per IRI) are not a bank's.
- **A bulk load that fails in a worker can hang.** Found while building this: if the N-Quads reader throws (here, a graph name the loader refuses), the failing worker closes its connection with the COPY still open, and the pool's reset waits for the connection's own lock for ever. The load never reports its error. The bench would hang the same way. The fault is in `BulkLoader`, not in the bench (not fixed here: `suci-graph-pg` is outside this lane).

## Search at scale (S11)
- **What it is.** `suci-eval/bin/bench.sh --search` runs `SearchBenchRun` (suci-app test sources, beside the package-private search code; the S10 `Guard` and `Stats` are reused). Every timed search runs the real `LexStats.of`, `KeywordSearch.rank` (GIN on `lex`, frozen BM25), `KeywordSearch.nearest`, `Fuser.fuse` and `KeywordSearch.confirm` over JDBC, then opens sealed passages and cuts the snippet, as `LibrarySearch` does. Left out of the timed path: the Card lookup (`forReader`; the scopes are given as `SubtreeScope`s), the concept lane (no Tier 1 terms in the corpus), the audit line, and the query embedding (no worker was used, below).
- **Machine.** 24 cores, 61 GB RAM, other projects' containers running; a dedicated container of `suci-platform/postgres:17` (pgvector 1.0.0), data on the local NVMe. Client: one JVM, 8 client threads. First bench 2026-12-21 (`shared_buffers` 12 GB, `maintenance_work_mem` 14 GB). R2 bench 2026-12-22, 05:31–06:55 UTC (`shared_buffers` 12 GB, `maintenance_work_mem` 8 GB). **The R2 run shared the machine:** at its end the load average was 16, from other jobs' builds (four JVMs at 230–330% CPU). The load during the run was not recorded. Its 10M times are therefore an upper bound.
- **Corpus.** 100,000 Editions of 80,000 documents (20,000 superseded) in 100 Wings × 10 Stacks, written by SQL as the S10 bench does (not through the publish API), published by `edition_events` so the real trigger and `reader_edition` decide what is current. Passages by COPY (text format) into `catalog_chunks`, `chunk_index` (current Editions only) and `chunk_vectors`: 80–160 seeded Zipfian pseudo-words of EN, FR or DE shape per passage, analysed by the real `Analyzer` (so `lex` holds real stems), 2,000 topic clusters correlated with Wing (70% of a passage's cluster is its Edition's, 20% another of its Wing's). Frozen statistics `bench-1` were built from the 1M passages and put in use. One Edition in ten has sealed passages (AES-GCM, `Envelope`).
- **Vectors are synthetic.** The worker embeds about 8.5 passages/s, so none were embedded: each passage has a unit vector near its cluster's random centroid (noise, and one in five mixed 0.3 with another cluster), stored as `halfvec(384)`; queries are a centroid of a cluster in the reader's scope plus noise. **The query embedding time is not in these figures** (add one worker call per search).
- **Size: 10M passages** (in `catalog_chunks`; `chunk_index` holds the current 80%, 8M rows). R2 run: database 67.4 GB (`catalog_chunks` 26.7 GB with 12.4 GB of passage text, `chunk_index` heap 8.0 GB, GIN 1.5 GB, HNSW 7.7 GB, `chunk_vectors` 9.2 GB, `chunk_bits` 1.6 GB). Load 1,227 s (8,152 passages/s), GIN 456 s, HNSW 2,328 s, VACUUM ANALYZE 172 s; whole stage 81 minutes.
- **Method.** Per scope class and mode, 120 searches by 8 clients after a warm-up; a cell whose first 40 had a median over 1 s stopped at 40 (n below). Words: `modes` lexical; meaning: vector; fused: both. "Over the timeout": a statement passed the 10 s `statement_timeout` the reader path sets, which the reader gets as an error. "cut": more than 5,000 matches, so the rarest terms chose the passages.

**10M passages, R2 routes (2026-12-22): "now", p50 / p95 / p99**

| Scope (passages in scope) | Routes, lane budget | Words lane | Meaning lane | Fused (search) | Late lanes (fused) |
|---|---|---|---|---|---|
| 0.1%: one Stack (8,000) | scope, exact; 0.5 s | 2.2 s / 2.8 s / 3.1 s | 704 ms / 985 ms / 1.4 s | 2.3 s / 2.9 s / 3.3 s (n=40) | 31 of 40 |
| 10%: ten Wings (800,000) | words skipped, exact; 3 s | skipped (120 of 120) | 440 / 559 / 594 ms | 483 / 608 / 634 ms | 0 |
| 90%: Library less ten Wings (7.2M) | refused | | | refused (120 of 120) | |
| Every Library (8M) | stop, unfiltered; 0.5 s | 253 / 333 / 388 ms | 114 / 267 / 327 ms | 293 / 375 / 422 ms | 1 of 120 |
| DENY-heavy: Library less 150 Stacks (6.8M) | refused | | | refused (120 of 120) | |
| Agent: five Wings less five Stacks (360,000) | scope, exact; 3 s | 7.8 s / 9.9 s / 9.9 s | 522 ms / 1.4 s / 1.4 s | 7.9 s / 10.0 s / 10.0 s (n=10) | 10 of 10 |

Lane columns are the lane's own statements in fused searches. Alone, by mode:
- 0.1%: words p95 8.9 s (97 of 119 late), meaning p95 1.2 s.
- 10%: meaning p95 6.3 s (n=40).
- Every Library: words p95 317 ms, meaning p95 285 ms.
- Agent: words p50 8.8 s (n=12, all late; 28 of 40 over the 10 s timeout), meaning p95 2.4 s.

The words-skipped class answers by meaning only, with `wordsSkipped` in the answer. The refused classes get the one-sentence `under` error.
- **Cover and count, p95:** one Stack 12 ms, agent 8 ms, 10% 99 ms, 90% 213 ms, DENY-heavy 374 ms (616 keys). The count runs to 2,000,001.
- **As of a past instant** (n=16): 80 documents, fused p95 1.1 s. 480 documents, fused p95 3.8 s (words: 8 of 16 over the timeout). 2,000 documents: meaning and fused all over the 10 s timeout, words p95 9.4 s. 10% (8,000 documents) is refused.
- **Recall@10 against exact search in scope** (8 queries a class): exact route 1.00 with re-rank 1,000 (0.925 to 1.0 with 400). Unfiltered HNSW for the reader of every Library: 0.475, 0.712 and 0.825 at `ef_search` 200, 400 and 800, under the 0.9 gate at every depth tried. At 1M it was 0.915 at 200.
- **Leakage gate at 10M: not run.** Two copies of the 67 GB database take about 40 minutes before any probe, which does not fit the 45 minutes allowed. DENY-heavy is refused at 10M, so its probes would have to be redefined. The gate stands at 1M (below).
- **Which R2 statements hold at 10M (on this shared machine).**
  - **Hold:**
    - Carved scopes over 2,000,000 passages are refused (90% and DENY-heavy).
    - Over 400,000 passages the answer is by meaning only (10%: 120 of 120). Its fused p95 is 608 ms, within the 3 s budget.
    - Re-ranked exact search keeps recall@10 at 1.0.
  - **Do not hold:**
    - **200 ms p95 for a carved reader up to about 30,000 passages:** one Stack (8,000) is 2.9 s fused p95.
    - **200 ms p95 for the reader of every Library:** 375 ms fused p95.
    - **"Words about 6 ms and meaning about 1 ms per 1,000 passages":** agent words took about 24 ms per 1,000 (8.8 s at 360,000). Meaning p50 is about 1.3 ms per 1,000, but p95 reaches 6.3 s at 800,000.
    - **Recall of unfiltered HNSW at 10M:** 0.48 at `ef_search` 200.
  - **Cause, not established.** The per-passage costs at 10M are 4 to 100 times the 1M ones, far beyond the size alone (8,000 passages of one Stack read in 2.2 s). That points to contention from the other jobs, or to cache misses on a database larger than the RAM. Repeating the run on a quiet machine with the plans recorded (`--profile`) is the next step.
  - **Cause, found (profiling at 10M, 2026-12-28; EXPLAIN ANALYZE BUFFERS through auto_explain; a Drishti drill shared the machine, 1-minute load 12 to 60, noted per run).**
    - **Most of the time is cold reads.** Database 67 GB, RAM 61 GB, about 33 GB of it free for the page cache. In every slow plan, shared reads take 75 to 90% of the time: 0.1% words 206 of 276 ms; agent words 14.3 of 16.4 s; every-Library meaning (HNSW) 682 of 744 ms; as-of 80 docs 678 of 790 ms. The same 0.1% words statement run again hot: 38 ms.
    - **The words "scope" route reads every passage's `lex` in scope.** The fenced lateral reads all rows of each document by key, then tests `lex @@` on each. `lex` averages 1.5 KB and lives in TOAST (12 GB for the one Library's partition, beside an 8 GB heap), so each passage costs about 4 buffers: 32,000 for 0.1% (8,000 passages), 1.48 million for agent (360,000). Hot cost grows with passages (1M: about 1,000 passages, 6 ms; 10M: 8,000, 38 ms); cold reads multiply that by 5 to 70.
    - **Rows of one document are scattered.** The load interleaves documents, so a document's 100 passages sit on about 23 heap pages (`chunk_bits`: 3). As-of reads `catalog_chunks` (26.7 GB) the same way: 8,000 rows over 4,391 pages, 7,457 then dropped by the words test.
    - **Low HNSW recall is not a cost problem.** At ef_search 200, recall@10 is 0.58 (0.79 at 400, 0.93 at 800) on synthetic vectors with about 4,000 near-ties per cluster; whole-Library meaning is cold HNSW pages (7.7 GB index).
    - **Short bench, n=40, 8 clients, load 20 to 26** (p50 / p95). 0.1%: words 281 / 581 ms, meaning 197 / 278 ms, fused 278 / 684 ms. Every Library: words 394 / 510 ms, meaning 498 ms / 1.1 s, fused 586 ms / 1.1 s. Agent: words 9.6 / 9.9 s, meaning 734 ms / 1.7 s, fused 6.1 / 9.1 s. As-of 80 docs: fused 2.8 / 3.9 s.
    - **Proposed fixes, not built.**
      1. Words for a carved scope through the Library's GIN first, then keep only rows whose document is in scope (a semi-join on the document key, no per-row `lex` read). Measured by hand on agent: 85 ms hot, 960 ms cold, against 16.4 s. Its cost follows the term's matches in the whole Library, never what is hidden, so the leakage gate should hold; it needs the paired-shift run.
      2. Keep `lex` small and inline for matching (a stripped `tsvector` without positions, `STORAGE MAIN`), and read the full `lex` only for the candidates being scored.
      3. Store a document's passages together: load in document order, or `CLUSTER` the partitions and `catalog_chunks` on the document key during upkeep.
      4. Size the host so the hot set fits in memory (search partitions, HNSW, `chunk_bits`: about 30 GB per 10M passages), and state that in the sizing guide.
      5. Measure HNSW recall by distance (within 1% of the true 10th distance) on synthetic vectors, or use real embeddings.
  - **Fable's ruling on the profile (2026-12-28): no route changes in S11.**
    - **The bench loader writes each document's passages together,** as the publish path does: a write never splits a document, and one loader at a time writes each search table, so concurrent loaders no longer share the pages the table grows by. Heap scatter is no longer a bench artefact.
    - **Recall@10 counts a neighbour as found when its distance ties the exact tenth** (or is nearer), within 1e-6. Synthetic vectors have about 4,000 near-ties per cluster, so the old id-match metric understated HNSW.
    - **RAM sizing is a stated limit:** about 30 GB of RAM per 10M passages for the search tables and indexes, beyond PostgreSQL's own (see [SIZING.md](SIZING.md)).
    - **Moved to S12:** words for a carved scope through the Library's GIN only as a bitmap AND with the scope's own rows, with its own leakage run; and an inline `lex` without positions for matching.

**Before: the first S11 bench at 10M** (2026-12-21, before the R2 routes, the filtered HNSW route in use; fused p50 / p95). 0.1%: 350 / 752 ms. 10%: 1.1 / 2.3 s. 90%: 2.6 / 3.6 s. Whole Library: 1.3 / 1.7 s. DENY-heavy: 40 of 40 over the timeout. Agent: 700 ms / 2.3 s. Meaning lane p95 171 to 507 ms. Recall@10 of filtered HNSW 0.54 to 0.86.
- **R2 search routes and stated limits (Fable's decision after the 1M leakage run; 10M above).**
  - **Routes.** The index routes (words "stop", unfiltered HNSW) run only when nothing in the index is hidden from the reader: every Library of the installation, whole, nothing denied. Every other scope is carved and takes only words "scope" and meaning "exact", which read the scope's own documents by key. The filtered HNSW route is gone.
  - **A reader missing one Library of several gets the carved routes.** Which routes ran shows in a search's time, so such a reader can tell that another Library exists, and nothing more: not its name, size or contents.
  - **Stated limits (Fable's rulings after the 1M figures and the 10M profile).** Search meets 200 ms p95 for a reader of every Library, and for carved scopes up to about 30,000 passages, when the search tables and indexes fit in memory: about 30 GB of RAM per 10M passages beyond PostgreSQL's own. Measured at 1M. At 10M on the 61 GB test machine, shared and cold: 0.7–1.1 s for one Stack and for the reader of every Library. Beyond 30,000 passages, words take about 6 ms and meaning about 1 ms per 1,000 passages (in memory); over 400,000 the answer is by meaning only; over 2M it is refused. Sizing: [SIZING.md](SIZING.md).
    - **At 10M, 200 ms p95 is not shown;** it is measured at 1M only. The 30 GB per 10M passages is the sum of the search tables' and indexes' sizes at 10M, not a run in which they fitted in memory.
    - **A carved scope between about 30,000 and 400,000 passages at 10M, cold:** words p95 9.9 s and late in every search; fused p95 6 to 10 s (agent, 360,000 passages).
    - **As of at 10M:** 80 documents, fused p95 3.9 s; 480 documents and more went past the 10 s timeout. The as-of cap of 2,000 documents was set for "p95 under 3 s", which does not hold at 10M.
    - **Unfiltered HNSW recall@10 at 10M** reached 0.9 only at `ef_search` 800 on synthetic vectors (0.93, ties counted); the server uses 200.
    - A carved scope over 20,000 passages has a 3 s lane budget.
    - Over 400,000 passages the words lane is not run, decided by the scope's own passage count and never by the clock. The answer carries `wordsSkipped`, one sentence telling the reader to narrow the search with `under`.
    - Over 2,000,000 passages the search is refused: "This search covers more than 2,000,000 passages you may read: narrow it with under."
    - A Card whose carve-outs need more than 20,000 cover keys is refused, now and as of: "This search's scope is carved too finely to search: narrow it with under."
    - The reader of every Library is not carved: 200 ms p95 through the index routes.
  - **Measured at 1M (2026-12-22, 8 clients, 100 searches a cell (40 for the slow cells), padding included, query embedding excluded).**

    These figures were taken before the ruling: lane budgets were then 3 s from 80,000 passages, and words ran at every size.

    | Scope (passages) | Routes | Lane budget | Words p95 | Meaning p95 | Fused p95 | Searches with a late lane |
    |---|---|---|---|---|---|---|
    | One Stack (800) | scope, exact | 0.5 s | 6 ms | 4 ms | 38 ms | 0 |
    | Agent (36,000) | scope, exact | 0.5 s | 182 ms | 44 ms | 214 ms | 0 |
    | 10% (80,000) | scope, exact | 0.5 s | 540 ms | 76 ms | 596 ms | 52 of 100 |
    | DENY-heavy (680,000) | scope, exact | 3 s | 4.0 s | 828 ms | 3.5 s | 19 of 40 |
    | 90% (720,000) | scope, exact | 3 s | 3.8 s | 798 ms | 4.5 s | 36 of 40 |
    | Every Library (800,000) | stop, unfiltered | 0.5 s | 100 ms | 14 ms | 139 ms | 0 |

    Lane times are the lane's statements alone; the p95 columns for words and meaning are the lane's.
  - **Why the limits are where they are.** Meaning "exact" costs about 1.1 µs a passage (80,000: 76 ms; 720,000: 0.8 s). Words "scope" costs about 5 to 7 µs a passage under 8 clients, because it reads every row of the scope's documents and tests `lex @@` on each (36,000: 182 ms; 80,000: 540 ms; 720,000: 3.8 s). Faster words in wide carved scopes would need an index keyed by document and term; that is not in R2.
  - **Other 1M figures.**
    - The cover and count (p95) take 25 ms for 90% and 40 ms for DENY-heavy (652 keys).
    - Recall@10 against exact search in scope: exact route with re-rank 1,000 gives 0.975 to 1.0; unfiltered HNSW for the reader of every Library gives 0.915 at `ef_search` 200 and 0.965 at 400.
    - As of 2,000 documents, fused p95 is 715 ms.
  - **Leakage gate at 1M** (`--leakage 120`, the 10,000-passage plants; the whole run took 26 minutes, including the load). Both worlds are fresh copies (FILE_COPY) of one database, and the plants go into one of them. The routes timed are every route a carved reader can reach: the cover, words "scope" and meaning "exact". Three readers were timed: 10% against a hidden Library in its partition; DENY-heavy and agent against a denied Stack with 10,000 passages and 10,000 documents.
    - All 9 probes gave identical, non-empty answers in both worlds.
    - The gate (Fable's ruling): the order-balanced paired shift, two-sided, within max(0.5 ms, 2%). All 9 probes passed. On the raw median, which is reported beside it, 8 of 9 were within the gate. The exception was 10% words: 424 against 409 ms, gate 8.5 ms, paired shift −5.9 ms, with the planted world the faster.
    - Largest shifts: DENY-heavy words 2,227 / 2,196 ms (gate 45 ms), DENY-heavy meaning 568 / 573 ms (gate 11 ms).
    - An earlier run in which world 0 was the original database (longer in the cache) showed it 3% slower than the copy on the same probe. That is why both worlds are now copies.
    - The bench reports both the median shift and the paired shift. The paired shift takes each sample's two worlds back to back, and averages the first-world-first and first-world-second halves so the order effect cancels.
  - **The reader of the whole Bank, with a hidden Library planted:** "stop and unfiltered" in the world without it, and "scope and exact" in the world with it. This is the stated limit above, measured.
- **Not done here.** The real-API Editions; the 3M stage; the query embedding time; the leakage gate at 10M; a 10M run on a quiet machine; binary COPY (text COPY was used); the Card lookup, concept lane and audit line in the timed path. The bench database, container and its data were removed at the end.

## Local language model speed (S11 measurement, for S12's Library Exam)
- **Measured 2026-12-28** with llama.cpp v1.2.0 (`llama-bench`, CPU only, 12 threads, Q4_K_M) on the 24-core test machine while other work kept the load average at 12–27, so these are floors. Phi-4-mini-instruct 3.8B (2.3 GB): reads 84 tokens/s, writes 18 tokens/s. Granite 3.3 2B (1.4 GB): reads 106 tokens/s, writes 20 tokens/s.
- **What it means for Tier 3:** a passage of about 250 tokens with about 100 tokens of JSON out takes about 8–9 s with Phi-4-mini and 7–8 s with Granite 2B, per process. Tier 3 therefore runs as a background batch, never while a reader waits. Quality is not measured yet: the S12 Library Exam decides it per language.

## Change feed (S12)
- **The global event rate shows through response time.** Each call scans a fixed window of log positions (`suci.feed.window`, 5,000) or up to the horizon, whatever the caller may read there, so its work follows the whole installation's volume, not what is hidden from the caller. A reply without a wait ends on a whole step of `suci.feed.pad-millis` (50 ms); a long poll that finds nothing answers at its wait boundary. What is left: a caller can estimate how busy the whole installation is from how many empty pages it reads and how long they take. The opt-in K-S probe for it belongs to the leakage suite (v6) and is not part of this build.
- **A little of a reader's own documents shows in time.** Rows of documents the caller may read now are judged one by one (the as-of half of the rule, and whether the Edition a reader sees changed). A burst of hidden changes in a document the reader can read (a held Edition, a legal hold, an Edition not yet effective) costs a few statements each inside the padded step. A burst larger than a step still shows.
- **A long transaction holds every subscriber back.** The feed serves only rows older than every running transaction on the PostgreSQL server, and waits out a gap in positions until it is proven a rollback's. A long transaction anywhere on the server (another database included) therefore delays every feed until it ends. Nothing is skipped or shown early; events are only late. As for the graph relay: give Sūci its own PostgreSQL server, or alert on old transactions.
- **At least once, with duplicates.** A consumer deduplicates on `eventId`. A snapshot's later pages show the state at the time each page is read; the feed from the snapshot's cursor may tell those changes again.
- **Completeness cannot be proved to a reader.** Events carry no signature and no chain: a per-subscriber hash chain would reveal hidden events (deferred, S12 contract).
- **Retention.** The log keeps 35 days by default (`suci.feed.retention-days`, at least 1). A cursor whose next rows were pruned answers 410; start again from a snapshot. A cursor standing exactly at the oldest kept row after a rollback gap may also answer 410: the check cannot tell a pruned row from one that never committed.
- **Window boundaries are logged by a sweeper**, every `suci.feed.sweep-seconds` (5 s), with the event's time set to the boundary. A boundary that passed before the feed's first sweep is not told. Boundaries are found by reading `catalog_cards` and `volume_windows` for effective and expiry times in the swept interval; without indexes on those times (asked of the schema owner) this reads the whole table each sweep, which is fine for thousands of Editions and not for millions.
- **One event per position and kind.** A curator who also reads hears both the curator's kind and `volume.edition.changed` for the same row; each has its own `eventId`.
- **A reader hears of a document once per transaction.** Several rows of one transaction (or one boundary instant) about one document give one `volume.edition.changed`, at the last of them. Two transactions that commit with the same timestamp to the microsecond may each report the combined change.
- **A page may hold one row's events past `limit`.** A row is never split across pages, so `limit=1` on a row that tells a curator both its own kind and `volume.edition.changed` returns two events.
- **Streams (SSE).** A stream is audited once, when it opens; its pages are not audited one by one. It sends its cursor at a fixed beat (`suci.feed.stream-beat-seconds`, 15) whether or not anything came, so `Last-Event-ID` resumes past what was scanned. Each node allows `suci.feed.streams-per-subscription` (2) streams per feed and `suci.feed.streams-per-principal` (8) per principal; past that, 429. A stream ends within a beat of its feed being closed, and after 5 minutes in any case.
- **Late boundaries.** Each sweep looks back `suci.feed.sweep-lookback-seconds` (900) past its progress, so a window whose Edition or window row committed after its boundary was swept is still logged. One that commits later than that is not told as a window event (its own PUBLISHED row still is).
- **Pull subscriptions.** A feed started without a cursor is a new subscription; past `suci.feed.pull-subscriptions` (20) open ones, a principal's oldest is closed and its cursors answer 410.
- **Not built in R2:** webhooks (below the S12 cut line; the tables exist), Kafka and RabbitMQ sinks, and `under`/`kinds` on the MCP `events` resource (agents use the REST door for those).
