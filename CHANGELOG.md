<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE. -->
# Changelog

## Sprint 17

- **S17 foundation.** Schema 0.29.0 (build a new database). Information walls: `walls` (identity, append-only) with bitemporal close-only `wall_states` (a CLOSED row carries its `wall.close` change), `wall_nodes` and `wall_insiders` (a person or a group, never an agent); `wall_crossings` (one person, one wall, a sealed reason, at most 90 days, its own `wall.cross` change naming the person; ended early once; reviewed once after it ends by someone who is neither the person nor the approver); `break_glass_grants` (READ at one node, at most 24 hours, `APPROVED` with a `breakglass.open` change or `EMERGENCY`, refused while an emergency grant is unreviewed; same end and review rules). `walled_paths(p, at, known)` is the wall rule (every node of every wall open then that p is not inside; an agent is inside only when every person behind it is; crossings count for people only) and `break_glass_paths` the grants; `CardScope.walledOff` takes walls out of a scope once, so a walled node is a missing node for every role, system-admin included. Legal holds: `legal_matters` (opened at once, released once through `matter.release`, never deleted), `matter_scopes` (NODE, VOLUME, CARD, CUSTODIAN; close-only), `matter_custodians`; `card_held(card)` is the one hold check, judged in the destroying transaction under a shared advisory lock that a new scope takes exclusively, and `PgEditionKeys.destroy` now refuses with `Refused: under legal hold.` from it (a HELD event alone holds nothing). Retention: `retention_schedules` (versioned, ISO 8601 period, trigger PUBLISHED, SUPERSEDED or EVENT, action REVIEW or DESTROY, a citation), `retention_bindings`, `retention_events`. Disposition: `disposition_items` and `erasure_request_cards` refuse DESTROYED under a hold or without three different people (`three_people`, an agent counted as its sponsor); `destruction_certificates` (signed body checked by `certificate_body_ok`: named keys only, no title, text or hash of content). Privacy: `dsar_cases`, `dsar_hits` (references only, reviewed once), `erasure_requests`. Workflows: `workflow_definitions` (hashed steps naming schema permissions; `review-approve` seeded), `workflow_bindings`, `workflow_runs`, `workflow_approvals` (not the author, nobody twice); Hold Shelf reason `REVIEW`. `tasks` take the S17 kinds (`review.step`, `disposition.review`, `dsar.review`, `hold.notice`, `breakglass.review`, `crossing.review`) about a `subject_id`, with `card_id` and `due_at`, outside the ripple's unique index. Shred: `records_forget` (called by `PgEditionKeys.eraseDerived`) deletes DSAR hits and empties disposition, workflow and task notes. Permissions `wall.cross.approve`, `breakglass.request|approve|review`, `dsar.manage`, `erasure.propose`, `disposition.decide`, `workflow.manage`, and the platform role `privacy-officer` (no content); cache epoch `walls`. Module `suci-records`: `RecordsVocabulary`, `RecordsSettings` (`suci.walls.crossing-max-days` 30, `suci.break-glass.hours` 4, `suci.break-glass.emergency` false, `suci.dsar.case-days` 30, `suci.retention.sweep-minutes` 60, `suci.retention.zone` UTC), `Seats`, `Sealed`, and the signatures of walls, holds, retention, disposition, certificates, privacy and workflows. Sitemap: Governance, planned for S17. After Fable's review: a custodian hold follows every Volume the custodian owned since the scope was added, and naming an owner takes the hold lock; a crossing or break-glass needs an approved change, one grant per change; every S17 row that carries a change carries an approved one of its kind (`change_is`, `records_change_check`), and an item's or request's approver is the change's; a wall opens at once with no insiders (`Walls.open`, first insiders through `wall.open`); removed wall nodes and insiders keep their successor rows out of the current indexes; `certificate_body_ok` is typed and closed (no key twice, no hash-like string, `limits` at most 300 characters) and a certificate is written only for a shredded Edition, saying of the card only what the card is; an item or erased Edition is DESTROYED only after its key; requests, cases and runs start in their first state; `failure` is a code; the ripple Tasks reader reads ripple kinds only.

## Sprint 16

- **S16 foundation.** Schema 0.28.0 (build a new database): `edition_diffs` (two Editions of one Volume, the earlier first (the other order is the mirror, made at read time), by `algo`, default `semantic-diff-1`; `state PENDING|DONE|FAILED|TOO_LARGE`, `diff_sha256`, `counts` of numbers only (`diff_counts_only`), `coarse`, `ontologies_differ`; unique on (`card_a`, `card_b`, `algo`); a finished diff never changes) and `edition_diff_items` (section, ordinal, kind, cause, `under`, and references only, each in its own column: a fact's tier and ordinal, a passage's ordinal and `chunk_sha256`, a quad's four ids; `diff_side` checks each side's shape against its section; never updated); `volume_owners` (a person or a group per Volume, bitemporal, close-only; `change_id` is the `volume.owner.set` audit line's id, with no maker-checker); `ripple_runs` (one per published Edition with a previous one, from an earlier Edition of the same Volume; `withheld` and `truncated` for `ripple.oversee`; a finished run never changes but loses its diff to a shred; never deleted); `tasks` (general, S16 kinds `ripple.quote|citation|pin`; about a Volume; a person, a group or `by_permission`, and no assignee for a pin, which is read through `shelf_id`; `source_card` is the run's card and `dependent_card` the Edition the references are in; `detail` held to `refs_only`: UUIDs, hashes, whole numbers and the diff's section, kind and cause names only; one open task per document, source Volume, kind and Shelf; closed once with a sealed note; never deleted); `answer_notices` (NEW to SEEN once). Shred: `ripple_forget` (called by `PgEditionKeys.eraseDerived`) deletes a card's diffs and its ripples' notices and empties every task whose source card, run card or dependent Edition it is, dismissing the open ones, and asks `shred-vacuum` for those tables (`shred_vacuum_ask`; `PgShredVacuum` vacuums them by name); `cards_shredded` keeps a job that read an Edition before its shred from writing a diff or task references after it. Permissions `edition.compare` (reader, writer, curator, examiner, agent), `task.work` (writer, curator), `ripple.oversee` (compliance-officer; system-admin holds every permission); work kinds `diff.compute`, `ripple.run`. New modules `suci-diff` (`SemanticDiff`, `Side`, `Terms`, `DiffResult`, `DiffItem`, `Ref`, `Counts`, `Caps`, `DiffVocabulary`) and `suci-ripple` (`TaskKind`, `Owner`, `Edge`, `TaskDetail`, `RippleRun`, the seams `Dependents`, `Boundary`, `VolumeOwners`, `RippleVocabulary`), signatures and types only. Sitemap: Tasks, planned for S16.
- **S16 diff.** `semantic-diff-1` (`SemanticDiff1`): numbers first (facts paired by key, table cell, then kind and place; value, bounds, date, unit, currency and as-of compared, never converted), then graph statements per graph class (blank nodes labelled canonically, single-valued predicates from the ontologies' `sh:maxCount 1` shown as CHANGED), then passages (aligned by hash, moved passages found, changed ones paired by word 3-shingle overlap at least 0.5, word marks for the first 2,000 pairs). Extractor-only changes are marked `EXTRACTOR` and listed apart. Budgets fixed in code (50M alignment steps, 4M overlap comparisons, 2M word steps a pair, 100,000 labelling steps); over 20,000 passages or past a budget the diff is `coarse`; over 100,000 it is `TOO_LARGE`. Stored as references only (`DiffStore`), with `diff_sha256` over the canonical item lines. `DiffJob` (`diff.compute`, 5 attempts, then FAILED and audited), `DiffFollower` (follows `publication_log` under the `diff-follower` lease and asks for (previous, new) at each PUBLISHED or RELEASED row), `DiffReader` (both sides by the as-of rule of S14; a held side for `content.curate` only; two held sides, a hidden, missing or shredded side all the same 404; a pair not stored is worked out for up to 10 s, then 202 with a job id; mirrored when read the other way; graphs the reader may not read left out and the counts and hash worked out over what is shown; `edition.diff` audited ALLOWED, DENIED or FAILED with card ids, algorithm and hash, never text). REST `GET /api/v1/editions/diff?volume=&from=&to=&section=&cursor=&limit=` (`from` and `to` are Edition numbers or instants; an instant takes one of the reader's as-of places). Sealed passages are opened in the server with the Edition's key and nothing is stored of them. Settings `suci.diff.follow-millis` and `suci.diff.compute-millis` (1,000 ms each). After Fable's review: schema 0.28.0 gains `edition_diffs.readings_a|readings_b` (required once finished) and `diff_readings(card)` (a fingerprint of a card's facts and graphs); a stale stored diff is deleted and worked out again, and a page is read against the readings it was made from (build a new database). Blank nodes are labelled one connected component at a time, identical components counted; an Edition given now needs only the scope now, and an earlier one is tested at both ends of each stretch it was shown; a sealed passage that does not open is a shred only when the card is shredded, otherwise the job retries and the door answers FAILED; no difference across kinds; triples are EXTRACTOR only when a run moved; the facts' slice is not compared as triples; `DiffPairs` names the pairs a publication asks for (previous readable Edition; on RELEASED also the next), shared with the ripple; the 404 says `There is no node X.` like every other door; `SingleValued` reads on the caller's connection.
- **S16 ripple.** Impact Ripple (`suci-ripple`): after publication the ripple matcher follows `publication_log` under the `ripple-matcher` lease and writes one `ripple_runs` row for each published or released Edition with a previous one, from the same pair rule as the diff follower (`DiffPairs`: the newest earlier Edition readable now); a `ripple.run` job waits for that diff and the passages, then finds the dependents one hop away (facts quoting an old value, Edition graphs citing the Volume or an entity it no longer states, Shelf members pinned to the previous Edition, Librarian answers that used a passage no longer there) from the diff's CONTENT items only (extractor-only changes start nothing). An edge counts only when the dependent's owner (`volume_owners`), or failing one a holder of `content.curate` there, or for a pin one of the Shelf's editors, can read the new Edition now; counted edges become `ripple.quote`, `ripple.citation` and `ripple.pin` tasks, all written in one transaction at the run's end, at most 5,000 (`truncated`); the rest are only counted in `withheld`, read by `ripple.oversee` alone. Stale-answer recall is a notice only. Tasks are read through the reader's scope now and their text made at read time; closing takes one sentence of note, sealed. REST: `GET /api/v1/tasks?state=`, `GET /api/v1/tasks/{id}`, `POST /api/v1/tasks/{id}/close`, `GET /api/v1/editions/{card}/affected`, `GET /api/v1/notices`, `POST /api/v1/notices/{answerId}/seen`, `GET /api/v1/ripples/{cardId}` (`ripple.oversee` only), `GET`/`PUT /api/v1/volumes/{id}/owner`; one 404 per kind of thing for hidden, missing and malformed alike. Audited: `ripple.run` (never the withheld count), `task.close`, `volume.owner.set`. Schema: `answer_notices_check` refuses a notice of a run whose Edition was shredded, as `edition_diffs_check` and `tasks_check` do. After Fable's review: the pair comes from `DiffPairs.forRow`; a task is shown only to a reader of its source with its Edition open, and a notice only while the new Edition is open; a run waits for its Edition's effective date and is parked while it is held, then queued again on release; key rows are taken before the run's row; a late run never replaces a newer run's references, and a reworked diff is planned again; the view says `mayClose`, and a Shelf's editors close a pin without `task.work`; `task.work` is read by `Authority.where`; a Volume's open tasks follow a new owner at once; a dependent citing the new Edition's own `@n`, or a class named by `rdf:type`, is not flagged; notices carry links to the answer and the diff; the Stacks node view carries `nodeId`; the Tasks menu item is live.

## Sprint 15

- **S15 foundation.** Schema 0.27.0 (build a new database; its vectors are embedded again or reloaded): `embed_models` gains `kind file|hosted`, `identity` (a hosted model's canonical JSON; `sha256` is the file's hash or the identity's), `canary` (eight vectors, required for hosted), `change_id`, a model id that can only be a name, one row per hash, and `dimensions` 128–2000; `embed_model_in_use` (one row: `model_id`, `since`, `change_id`), read by `embed_model_used()`; `chunk_vectors.embedding` and `chunk_index.embedding` are `halfvec` with no size, and the trigger `chunk_vectors_size` refuses a vector whose size is not its model's; `chunk_bits.bits` is `varbit` (`varbit <~> bit` needs no cast); one HNSW index per model on `(embedding::halfvec(N)) WHERE model_id = …`, made by `embed_model_index(model)` and named by `embed_model_index_name(model)` (the seeded one is `chunk_index_multilingual_e5_small_005d4258`); `embed_policies` (the shape of `llm_policies`; none means local); `embed_usage` (per day, model and kind); cache epochs `embed-model` and `embed-policy`; change kinds `search.model.add`, `search.model.set`, `embed.policy.set` (proposed with `llm.manage`) and work kind `search.reembed`, named in the schema for the lanes that build them. `Embedder` takes a `Pin(modelId, sha256, dimensions)`, answers `Answer(vectors, truncated, tokens, Facts(path, sha256, runtime))`, says how it is reached (`Info(path, residency, maxBatch, leavesHost)`) and `Unavailable.retryAfter`; `OnnxEmbedder`, `WorkerEmbedder` and the model gate adapted, `OnnxParityTest` unchanged (the embed job's `runtime` detail is now all text: `intraOpThreads` is the string `"1"`, no longer a number; nothing in the console or the tests reads it as a number). Signatures `EmbedderRegistry.forModel(model)` and `EmbedPolicy.allows(edition, residency)` (sealed and personal-data Editions local only, in code; no policy yet means local). New module `suci-hosted`: `HostedSettings` (none unless `base-url` is named; https, or plain http to a loopback address only; residency required; the key from `secrets.ini`, its `-file` twin or the environment, masked in every `toString`), `Residencies`, `Secret`, `HostedException` (status kinds and `Retry-After`) and the `HostedHttp` signatures (it refuses to open until the s15-llm lane builds it). Provider kind `anthropic` accepted in settings (no adapter yet: the server refuses to start with one, in one sentence). `MeaningLane`'s unfiltered route casts to the model's size on both sides; the exact route drops its `bit(384)` cast. Sitemap: Search models and Embedding policies, planned for S15. After Fable's review: `HostedSettings` keeps its endpoint and header rules in the record itself (a record built in code is held to them) and refuses an `api-key-file` whose first line is empty; trigger `embed_models_pinned` refuses a change to what a model row pins (id, kind, hash, identity, canary, size); `embed_model_in_use` refuses DELETE and TRUNCATE; the plan tests assert the per-model index scan.
- **S15 hosted embedder.** `HostedHttp` built on the JDK's `HttpClient` (no new dependency): TLS 1.2 or 1.3 with the JDK's trust store plus `ca-file` and an optional client certificate, plain http only when the host resolves to loopback addresses, redirects never followed, no proxy unless named, the key in its own header and nowhere else, at most 64 MiB of a 2xx body read and any other body discarded unread; every failure is Sūci's one sentence with the status and `Retry-After`. `OpenAiEmbedder` (OpenAI-compatible `POST /v1/embeddings`; sends `model`, `input`, `encoding_format` and `dimensions` only), `HostedIdentity` (canonical JSON and its SHA-256; `maxInputChars` at least 128), `Canary` (eight fixed sentences, least cosine 0.999, checked at start, daily and by `EmbedderRegistry.check` before a re-embed), `RateGate` (a fifth of each cap kept for queries), `EmbedAllowance` (the owner's Ed25519 signature over host, residency and identity, for `external` in production). `NodeEmbedders` is the node's `EmbedderRegistry`; `EmbedJob` and `QueryVectors` ask it and `EmbedPolicy` before sending; one `embed.hosted.send` audit line per run, `embed.model.drift` on a moved canary, `embed_usage` counted. Settings `suci.search.embed.hosted.*` (off unless `base-url` is set), `allow-external`, `allow-external-signature`, `owner-public-key-file`. `EmbedStatus` shows the hosted path, residency, host and last failure, and for administrators the backlog and the Editions kept inside. While a hosted model is in use the in-server path loads the newest file model.
- **S15 llm.** Anthropic Messages API adapter (kind `anthropic`, EXTRACT only, never local, pinned model identity, aliases refused); the OpenAI-compatible adapter moves onto HostedHttp; hosted providers never answer for the Librarian. After Fable's review: the wire schema also drops `minLength` and `maxLength` (the gateway's output check still holds them); an answer stopped at `max_tokens` (which covers thinking) or `schema_enforcement_failed` is refused in one sentence; `llm_calls.params` records `temperature: null` for a provider that takes none (`LlmProvider.samples()`).
- **S15 models.** `EmbedPolicy` reads `embed_policies` (nearest wins, a locked policy caps everything below it, none means local); `embed.policy.set` widens through maker-checker and narrowing applies at once (`GET`/`PUT /api/v1/embed-policies`, an unseen node is the same 404). `search.model.add` (a file by its hash, a hosted model by its identity's hash with the canary taken from the endpoint; approval makes the model's empty index) and `search.model.set` (refused under 99% coverage of the passages policy lets go to the model; the approval says where every query will be sent); `GET`/`POST /api/v1/search/models`, `POST /api/v1/search/models/{id}/use`, `POST /api/v1/search/reindex` (work kind `search.reembed`, after the canary), `POST /api/v1/search/models/{id}/drop-vectors`. After a switch `ChunkIndexSweeper` refills readers' copy one document at a time and clears other models' vectors; a search answers `meaningPartial: true` meanwhile, the same for every reader. The Librarian searches without meaning when the embedder in use leaves the host (its record says `meaning: false`); `search.query` audit names the embedder's path and residency; the meaning lane takes its cast's size from the model. `suci-admin search model list [--coverage] | use ID | drop-vectors ID` and `search reindex --model ID [--under DN]`. The public health answer shows only the hosted embedder's path and residency; host, model and the last failure are for administrators. The embed job asks the policy again before each batch.

## Sprint 14

- **S14 exam.** Exam `librarian-v1` (kind `ANSWER`; `exam_runs.exam_kind` takes it, so build a new database): 192 generated questions in EN, FR and DE with known supporting passages, unanswerable questions and injections; blocking on an ungrounded kept sentence (checked by `QuoteAudit`, which shares no code with the product's checks), a citation of an injected passage, non-determinism and unanswered calls. A card listing ANSWER is approved only on a passing run of it. A model card for Phi-4-mini as the Librarian (`usages: ["ANSWER"]`) ships with its models.lock entry. `bin/librarian-exam.sh` / `.cmd`.
- **S14 foundation.** Schema 0.26.0: the Librarian's `librarian_answers` (append-only; only the sealed question, answer and wrapped key are ever forgotten, once, as `EXPIRED` or `SHREDDED`; hashes stay; one answer per asker and `askKey`; the question kept as `question_mac`, HMAC-SHA-256 under a key-ring-derived key named by `question_key_id`; only a `USER` principal may have an answer; forgetting asks the shred vacuum to clear dead row versions) and `librarian_answer_passages` (prompt order, card, ordinal, chunk hash, `used`, `injection_suspect`); `room_visits`; `llm_calls.answer_id` (an answer call has no card, no replay key and no text); `purpose EXTRACT|ANSWER` on `llm_policies` and `llm_budgets` (ANSWER off everywhere by default, local only, no after-publish queue; a lock of either purpose closes the Librarian; the extract path reads EXTRACT rows only); `model_cards.usages` (`EXTRACT`, `ANSWER`; LLM cards only; absent means EXTRACT and hashes as before; Tier 3's model gate needs a card that may extract); permission `librarian.ask` (readers, writers, curators; not agents); work kind `librarian.expire` with `librarian_expire` (never under six months); the shred rule `librarian_forget`, called by `PgEditionKeys.eraseDerived`. `LlmGateway.answer` contract (types only; refuses with POLICY until built), `LlmGateway.Purpose`, purpose on the policy and budget stores, `llm.policy.set` / `llm.budget.set` payloads and `/api/v1/llm/policy|policies|budgets` (`purpose`, EXTRACT when absent). `suci.librarian.*` settings (`reader.daily-tokens` 200,000, `retention-days` 400, caps). Sitemap: Reading Rooms and Time Machine lose `planned: S14`.

## Sprint 13

- **S13 foundation.** Schema 0.25.0: Shelves tables (`shelves`; close-only `shelf_versions`, `shelf_members`, `shelf_shares`; `shelf_rule_roots`, `shelf_matches`, `shelf_volume_index`, `shelf_backfills`), permissions `shelf.create` (readers, writers, curators, agents) and `shelf.share` (curators), cache epoch `shelves`, `model_cards.languages` (required for LLM cards). `SHELF` graphs are only `urn:focus:<shelf>/<card>`, placed by the database; writers and the bulk loader refuse `SHELF`; the bench loads `DOMAIN`. Provider kind `bundled`, `llm` in `/health/ready`, module `suci-llm-bundled`. Test context cache is 6; the FeedGate database is dropped after its context closes.
- **Shelves and Study Tables** (`suci-shelves`): a closed JSON rule language compiled to one local SQL condition; per-reader membership (static, dynamic, hybrid, pins) cut to the reader's scope, with no counts; one 404 for anything unseen; Study Tables last 30 days (90 at most) and agents may own and fill them; direct and maker-checker shares; every call audited.
- **Shelves background work:** fenced, resumable backfill (5,000 cards a transaction, at most two at once, below the Dock) that switches a rule version on in one step; a matcher on the publication log under the `shelf-matcher` lease; shredded Editions are forgotten; ontology changes propose a new version; `shelf.expire` worker. Ingest never waits on rules: a new Edition can show on a dynamic Shelf late, never early.
- **Shelves API:** REST `/api/v1/shelves` and MCP `list_shelves`, `get_shelf`, `study_table_add`; widening shares, re-homing and publishing a Study Table wait for a second person holding `shelf.share`; hidden Shelves answer 404.
- **Tier C:** `shelf` / `urn:focus:<id>` on `/graph/query` (field, graphs, FROM), `/api/v1/facts` and `/api/v1/search` (more than 20,000 member documents refused). A Shelf narrows each reader's own scope and never grants; membership SQL time no longer depends on hidden members.
- **Bundled language model:** Phi-4-mini-instruct Q4_K_M as a supervised `llama-server` child on 127.0.0.1, the default provider where its folder (`suci-models`) and a runtime exist; provider `none`. Tier 3 holds passages in languages the card does not list (bundled card: English only). A pure-Java language check (`LanguageCheck`, `function-words-1`) releases undeclared English documents only when confident (`suci.llm.language.detect`). `suci-admin tier3 reextract` and `POST /api/v1/llm/reextract`. The aarch64 runtime is S14.
- **`search-bench-1m`** passes extra arguments through.

## Sprint 12

- **Change feed (F-EVT-01).** `GET /api/v1/feed` serves what changed in what you may read: pull with an opaque cursor, long poll (`wait` up to 25 s) or server-sent events at the same address (a fresh cursor on every beat); `GET /api/v1/feed/snapshot` gives the current view and a cursor to follow on; `DELETE /api/v1/feed` closes a feed; agents read the MCP resource `events`. An event is told only if you may read its subject now and could when it happened. Readers hear only that the Edition they see changed; curators, auditors and model validators hear their own kinds. Ids and cursors are sealed per subscription and say nothing about hidden events; refusals are padded like answers. At least once, in log order, never past a running transaction; a gap wider than the window is passed once its barrier clears. 35 days kept (`suci.feed.retention-days`); older cursors answer 410. The sweeper logs window openings and closings at the boundary time and looks back for late commits. Webhooks are not built (cut line).
- **External graph store: the `sparql` plugin** (owner decision 1). PlanToSparql over the SPARQL 1.1 protocol, certified on Apache Jena Fuseki 6.4.0 (conformance kits and leakage, in every build). The scope is the query's dataset; a store that ignores FROM / FROM NAMED is detected and every read refused. Writes are fenced by the lease's token inside the store; the relay never resends what the store's position covers. Endpoints are https unless loopback. A shred is confirmed only when the store has applied its drop (`graphStore: SHRED_CONFIRMED|SHRED_PENDING` on verify). As-of reads of Domain graphs on a store without history are refused. Leakage through the relay on the plugin: 0 findings.
- **Model cards** (`/api/v1/models/cards`), approved with four eyes and a passing Library Exam run on the exact card; in production Tier 2, embedding and Tier 3 are held until their model's hash has an APPROVED card; each tier run records its card in `extraction_runs`. A card for the built-in multilingual-e5-small ships with the server.
- **S12 foundation.** Schema 0.24.0: model cards (DRAFT, PROPOSED, APPROVED, RETIRED; four eyes; never edited; state only moves forward; cache epoch `models`), extraction runs, exam runs that finish once, feed subscriptions and deliveries, permissions `model.approve`, `exam.run`, `feed.manage` and the role `model-validator`; `publication_log` records holds, ontology editions, card approvals, finished exams and ACL and role changes in the changing transaction, with `node_id` and `subject`, and is pruned only as a prefix by `publication_log_prune`. `OutboxCursor` keeps the gap rule in one place, with a stateless step and a positions-only horizon shared by the relay and the feed. Graph plugins are isolated (they see the JDK and the graph SPI only) and pinned by `graph.plugin-sha256` (`suci-admin graph plugin-sha256 PLUGIN`). External graph stores: one store per node shared by the Dock, queries and the relay; the Dock writes registry and outbox only (`OutboxOnlyWriter`); reads go through `ScopedGraphReader`, so a store never sees a subtree rule. New module `suci-graph-kit` holds the SPARQL and path conformance kits and the Jena oracle. `ModelsLock` (suci-ml-client) reads models.lock v2 and v1. Sitemap entries for the change feed and the Library Exam (planned).
- **Library Exam.** Exams as YAML over a pinned corpus (`exam-corpus.lock`); `POST /api/v1/exams/{id}/runs` (`exam.run`) runs one, and its signed report is kept in `exam_runs` against the card's hash; a report is read all or nothing, by readers of the whole exam Library. Tier 1 and Tier 2 must be bit-identical over repeated runs and two worker counts. `bin/suci-eval` and `bin/suci-exam-llm` (local GGUF models); exam kind `T3_EXTRACT`. The Tier 3 output check grounds numbers in the passage's language (decimal comma, scale words, currency and percent) and asks a language near its floor once more, keeping the worse score.
- **Search.** Matching reads terms held inline without positions (`lex_terms`); the keyword GIN holds `scope_keys` and has `fastupdate` off. GIN-first words are built but off, failed the leakage gate and are refused in production (R3). The R2 bench (`suci-eval/bin/search-bench-1m.sh`, 10k passages since the owner decision of 2026-12-29; 1M and 10M are stated limits, not measured in R2) sets `ef_search` from recall@10 and covers as-of searches; the refusal over 2,000,000 passages is tested at its threshold.
- **Leakage v6** (`suci-eval/bin/leakage-v6.sh`): the change feed, model cards and exam reports, the external store and search in one run, written to `leakage-v6.json`; it passes only when every family ran, with 0 findings, 0 errors and every planted-leak control fired.
- **R2 gate** (`suci-eval/bin/r2-gate.sh`): writes the gate report as a signed Library Exam report.
- **Sitemap:** Change feed and Library Exam are open; Approvals shows for `change.approve` or `model.approve`.
- **A card for `gliner_medium-v2.1`** (Tier 2) ships with the server.
- **Lake tests clean their buckets;** buckets under a live compliance lock are reported, not counted as leftovers.
- **Real-model tests** read `SUCI_TEST_MODELS_DIR` (not `SUCI_MODELS_DIR`, which test servers would also pick up).
- **Model files moved to `suci-models`.** The server finds them through `suci.models.dir` (`SUCI_MODELS_DIR`), `models` beside the jar, or the sibling checkout; `pieces.json` stays here, is packed into the jar and pins the folder.

## Sprint 11

- **S11 gate fixes (Fable's gate, 2026-12-28).**
  - **A Card too fine for keys is refused** (more than 20,000 cover keys), now and as of, with one sentence: "This search's scope is carved too finely to search: narrow it with under." The old join route for it, whose time followed what it denied and which no leakage probe timed, is removed from the search of now, the passage count and the as-of mapping (`ScopeDocs.Uncovered`, `LibrarySearch.TOO_FINE`). Test: `SearchLimitsTest`; `WordsLaneTest` no longer compares against the join.
  - **LIMITS, "Search passages (S11)", describes the R2 routes as built:** index routes only for the reader of every Library; exact meaning for every carved scope; the paired-shift gate; the stale 50,000 and 80,000 thresholds, the filtered HNSW and the "open" residual removed (kept as history in "Search at scale"); the contradictory Volume-rename bullet removed.
  - **The 10M figures are stated in full beside the limit:** 200 ms p95 at 10M is not shown; the 30 GB figure is derived from table and index sizes; agent fused p95 6 to 10 s; as of, 480 documents and more time out; HNSW recall reaches 0.9 only at `ef_search` 800. The profile's date is corrected to 2026-12-28.
  - **Security notes in LIMITS:** the PDF child's jars (copied under `<suci.home>/tmp`, not checked again); vectors give back a passage's gist, `search.index: off` for MNPI; ONNX Runtime native code in the server's process; words-skipped and refusal answers reveal only the reader's own scope size.
- **10M profile and Fable's ruling (2026-12-28): no route changes in S11.** The profile (EXPLAIN ANALYZE BUFFERS, load average per cell) found cold reads at 75 to 90% of search time on a database larger than the free memory; the words "scope" route reading every passage's TOASTed `lex`; and a document's rows scattered by the bench loader. Causes and figures are in LIMITS, "Search at scale (S11)".
  - **Bench loader:** a write never splits a document, and one loader at a time writes each search table (`catalog_chunks`, `chunk_index`, `chunk_bits`), so a document's passages sit together as the publish path writes them.
  - **Recall@10:** a neighbour counts as found when its distance ties the exact tenth (or is nearer), within 1e-6, for synthetic vectors with many near-ties. Test: `SearchBenchRecallTest`.
  - **Stated limits:** 200 ms p95 for a reader of every Library and for carved scopes up to about 30,000 passages, when the search tables and indexes fit in memory: about 30 GB of RAM per 10M passages beyond PostgreSQL's own. New `docs/SIZING.md`; LIMITS gains a memory row.
  - **Moved to S12:** GIN-first words for carved scopes (a bitmap AND with the scope's rows, with its own leakage run) and an inline `lex` without positions.
- **In-server embedding: a default model out of the box (S11 design "In-server embedding").** With no embed setting, the server embeds passages and queries itself with multilingual-e5-small on ONNX Runtime for Java 1.32.0 (CPU only), so Sūci searches by meaning with no Python worker. The gRPC worker stays an option (mode `worker`, the default when `suci.search.embed.endpoint` is set) and stays the only home of GLiNER.
  - **The model is checked in** in `models/multilingual-e5-small/`: `model.onnx` (470,268,510 bytes) cut into `part-01` … `part-10` of at most 49,000,000 bytes, `tokenizer.json`, `config.json`, `card.md`, `LICENSE`, and `pieces.json` with every file's and piece's size and SHA-256. `.gitattributes` keeps `models/**` binary. `bin/suci-model-cut` (and `.cmd` on Windows; Java entry point `com.ash.suci.embed.ModelPieces`) cuts and verifies with the same class the server joins with.
  - **Joined and verified at start, in the background:** pieces are checked, streamed into `<suci.home>/cache/models/<model>/<sha256>/model.onnx` under a per-node temporary name, hashed against `embed_models.sha256`, forced to disk and moved into place atomically; later starts hash and reuse it. A missing or altered folder, manifest, piece or joined file, too little space, or a native library that will not load leaves the embedder unavailable with one sentence (log, `/health/ready` `embedder`, audit `embed.model.load` FAILED); the server starts and searches by words and concepts. A loaded model is audited ALLOWED.
  - **Same vectors as the worker:** a pure-Java tokenizer (Precompiled normaliser, Metaspace, Unigram Viterbi with fused `<unk>`) gives token ids equal to the worker's on the 60-text EN/FR/DE fixture and on 5,000 lines across scripts, and the vectors are bit-identical on this machine (cosine 1.0; 0 of 23,040 16-bit values differ). The worker's recipe and session options are kept exactly; the job's detail adds `path` (`in-server` or `worker`).
  - **CPU sharing:** passages on `suci.search.embed.passage-threads` (a quarter of the cores), queries on their own `query-threads` (2) that passages never take. 57 passages/s of about 182 tokens at 6 threads (the worker: 8.5/s), queries p95 15 ms meanwhile.
  - New module `suci-embed` (`Embedder`, `OnnxEmbedder`, `E5Tokenizer`, `ModelPieces`, `ModelFolder`, `EmbedLanes`); `EmbedJob` and `QueryVectors` take an `Embedder` (`WorkerEmbedder` wraps the unchanged `EmbedClient`). New settings `mode`, `models-dir`, `cache-dir`, `passage-threads`, `query-threads`. The launcher and the container add `--enable-native-access=ALL-UNNAMED`; the container copies `models/`. NOTICE gains ONNX Runtime and the model. Tests: `ModelPiecesTest`, `ManifestTest`, `E5TokenizerTest`, `EmbedLanesTest`, `EmbedSettingsTest`, `QueryVectorsTest`, `InServerEmbedFailureServerTest`; with `SUCI_TEST_EMBED_MODEL=1`, `OnnxParityTest` and `InServerEmbedServerTest` load the real model.
- **10M re-benchmark with the R2 routes (`bench.sh --search`, 2026-12-22).** Figures and verdicts are in LIMITS, "Search at scale (S11)", which keeps the first bench as "before".
  - **What holds:** the refusals over 2M passages (90%, DENY-heavy) and meaning-only over 400,000 (10%: fused p95 608 ms).
  - **What does not hold:**
    - 200 ms p95 for one Stack (2.9 s) and for the reader of every Library (375 ms).
    - The per-passage word cost (agent words 8.8 s p50).
    - Unfiltered HNSW recall@10 (0.48 at `ef_search` 200).
  - The run shared the machine with other jobs' builds, so the cause is not established. The leakage gate was not run at 10M.
- **R2 search limits (Fable's rulings on the 1M figures).**
  - A carved scope over 400,000 passages is answered by meaning only. The words lane is skipped by the scope's own passage count, never by the clock, and the answer says so in `wordsSkipped` (one sentence).
  - A carved scope over 20,000 passages (was 80,000) gets the 3 s lane budget. The 2,000,000-passage refusal stays.
  - The leakage gate (the test and `--leakage`) is the order-balanced paired shift, two-sided, within max(0.5 ms, 2%), with the raw median shift reported beside it.
  - `bench.sh --search` reports words-skipped classes (`wordsRoute` "skipped", `wordsSkipped` per cell).
  - LIMITS states: 200 ms p95 up to about 30,000 passages; beyond that, words about 6 ms and meaning about 1 ms per 1,000 passages; meaning only over 400,000; refused over 2M.
- **Search routes for R2 (Fable's decisions after the 1M leakage run).**
  - The index routes (words "stop" through the GIN bitmap, meaning by unfiltered HNSW) run only when nothing in the index is hidden from the reader: every Library of the installation, whole, with nothing denied (`KeywordSearch.Scope.everything`, read from the Libraries alone by a new partial index `library_nodes_libraries`). A lane refuses them for any other scope.
  - Every other scope is carved and uses only the routes that read nothing outside it: words "scope" and meaning "exact", whatever its size. The filtered HNSW route is deleted (it gave slow or empty answers under hidden near-duplicates).
  - A carved scope over 80,000 passages has a 3 s lane budget; one over 2,000,000 is refused with "This search covers more than 2,000,000 passages you may read: narrow it with under." (`LibrarySearch.MOST_CARVED`, `budget`, `tooWide`). The scope's passages are counted up to 2,000,001.
  - The carved routes read by key with no choice left to the planner: the scope's documents come from `chunk_index_documents` by cover key; each document's rows are read in the named partition by `volume_node_id`, and each passage by `chunk_id`, in fenced lateral subqueries. The plan guard also turns `enable_material` off. Before, statistics that count hidden rows could choose to read the partition by the Library, which walks the primary key `(chunk_id, library_id)` with hidden rows (seen at test scale as a 0.18 ms shift for a whole-Library reader).
  - Tests: `SearchRoutesLeakageTest` times every route a carved reader can reach (a denial; one Library of several) and gates the median shift at max(0.5 ms, 2%); a new test proves a carved reader never reaches an index route, by planning or by asking. `SearchLimitsTest` covers the budget and refusal. `WordsLaneTest`, `EmbedServerTest` and `LeakageV5ServerTest` follow the new routes.
  - `bench.sh --search` runs the new routes and reports a refused class as refused. `--leakage N` gates the carved routes the same way, on two fresh copies of the database (the original ran 3% slower than a copy with nothing hidden in between). It reports the median shift and an order-balanced paired shift. A probe past the timeout is counted, its plan is printed, and the run goes on.
  - 1M figures: meaning "exact" costs about 1.1 µs a passage (80,000 passages: 76 ms p95). Words "scope" costs about 6 µs a passage (80,000: 540 ms p95; 720,000: 3.8 s, past the 3 s budget), so words miss the stated limits; see LIMITS. In the 1M leakage gate, all 9 carved probes gave identical, non-empty answers, and all were within max(0.5 ms, 2%): 8 on the median shift, 1 only on the paired shift.
- **Search speed 2, fix round (Fable's decisions on the phase 2 review).**
  - `SearchRoutesLeakageTest` builds its second world as a copy of the first (`CREATE DATABASE … TEMPLATE`) with the plants added, and times the two interleaved (one world, then the other, with the order alternating), so load on the machine falls on both alike. Each D is printed with its self-control (one world's alternate samples). The routes independent by construction must have medians within 0.5 ms. The plan-shape test also covers as-of searches.
  - Interleaving exposed the words "scope" route following statistics over hidden rows. In one world it read the partition's GIN matches (hidden ones too), and in the other it read by the document key. Its statement now runs without bitmap scans, which leaves only the document key, and its shift fell from 0.15–0.5 ms to 0.02 ms.
  - The words "stop" branches run without index scans, which leaves only the `GIN (lang_group, lex)` bitmap. Before, the planner walked a partition's primary key filtering by `lex @@` (1.8 s p95 DENY-heavy at 1M).
  - A words search that the caller has not planned is planned under the guard.
  - As of a time, the scope's documents come from the cover, so mapping to Editions no longer walks a denied subtree (it was the one sequential scan of `library_nodes` left).
  - `ef_search` is 200 unfiltered and 400 filtered.
  - `SearchBenchRun --leakage N` runs leakage v5 at 1M: a copied database, the largest plants, interleaved, with verdicts. `--classes` and `--asof-classes` choose the classes measured.
  - First 1M leakage run: the cover passes. Words "scope" and meaning "exact" are undecided because their self-control is over 0.1. The residual routes fail by far: the words "stop" route and both HNSW routes slow by 23 ms to 6 s with 10,000 hidden matching passages, and the HNSW routes sometimes return nothing (LIMITS).
  - As of 2,000 documents, fused p95 is 712 ms at 1M (2.5 s before).
- **Search by meaning on the scope cover, one plan a search, the shared plan guard (S11 search speed rev. 3, §5–§7).** `LibrarySearch` plans the scope once a search (`KeywordSearch.planned`: the cover and its passages counted by key, up to 80,000) and both lanes take their routes from it, so the route count no longer runs twice. `MeaningLane` reads the cover: "exact" (now up to 80,000 passages, from 150,000) takes its documents from it, "filtered" tests each row by the cover's hashed keys instead of joining the tree, and both index routes search with `ef_search` 400 (from 200); a Card too fine for keys keeps the old join. `PlanGuard` is the one guard (custom plans; no sequential scans, hash or merge joins; one process) for the scope plan and every lane's statements of now; `WordsLane` uses it in place of its own. As of a time, only custom plans and one process: with the planner methods off, a 2,000-document as-of search went from about 1 s to 4.5 s p95 at 1M. Three cover fixes from the 1M profile: a node's children are read by a new btree index on the parent's path (`library_nodes_parent`), since the GiST index, lossy on `lquery`, visited a denied sibling's subtree and the cover's time followed it; a subtree taken whole is walked a level at a time for its shelves (`library_nodes_parent_shelf`) instead of one `lquery[]` over the GiST index (0.7 s for 680 subtrees in the DENY-heavy class); and the passages are counted key by key (`unnest` and an index probe each), since a long `= ANY` was planned as a walk of the Library's documents, hidden ones included (260 ms for 90 Wings). The bench builds the keyword index as `GIN (lang_group, lex)`, as the schema does. `SearchRoutesLeakageTest` holds the routes independent by construction (the cover, words "scope", meaning "exact") to K-S unpadded and the others padded with the median shift reported, and reads every probe's plan (auto_explain) for sequential scans of `chunk_index`, `chunk_bits` and `library_nodes`. The bench gives cover keys and time per class, the time split with the cover, and recall at `ef_search` 200, 400 and 800 (`--profile N --measure 1` runs both on one load). Figures in LIMITS.
- **Search by words on scope keys (S11 search speed rev. 3, §6).** `WordsLane` reads the scope's cover: the scope route's documents come from it, and each stop-route branch is `lang_group = ? AND lex @@ term AND <keys>` with no join to the tree, so a branch reads its own language's matches only and the denied subtrees cost nothing. Every words statement runs under a plan guard (custom plans, no sequential scans, hash or merge joins, one process), a private helper until lane B's `PlanGuard` lands. A search can decide the route once from the cover and its passages (`WordsLane.route(scope, cover, passages, most)`) and pass the cover to `rank`. **At most 1,000 passages a language are ranked** (was 5,000), so a branch stops five times sooner and the scoring read is five times smaller; `truncated` appears sooner. A Card too fine for keys keeps the old join.
- **Search speed 2, foundation (S11 search speed rev. 3, §4–§5).** `chunk_index` rows carry scope keys (`wing_node_id`, the node at depth 2 above the document; `shelf_node_id`, its parent) set by `chunk_index_refresh` and by a move in its own transaction (`chunk_index_rekey`, called by `PgStacks.move`), and `lang_group`; `chunk_index_documents` carries the same keys. The keyword index is `GIN (lang_group, lex)` (`btree_gin` is now a required extension). `ScopeDocs.cover` turns a reader's rule into keys from the rule and the nodes it reaches only: a subtree with a denial inside is opened one level at a time, a denied node is never opened. `ScopeDocs.rows` tests a row with hashed `= ANY` of constants, no join; `ScopeDocs.with(Cover)` and `ScopeDocs.passages(Cover)` read the scope's documents and passage counts by key, so a search can decide its routes once. A Card needing more than 20,000 keys (`TooFine`) keeps the old join.
- **Search by meaning, lanes side by side, as-of mapped once (S11 search speed §6–§7).** `MeaningLane` replaces `KeywordSearch.nearest` with three routes chosen from the reader's rule and the passages of the scope's own documents (no 200,001-row count): "exact" (up to 150,000 passages in scope: the design said about 1M, the 1M sanity sweep put 720,000 at 1.0 s p95) scans the scope's documents' bits in `chunk_bits` by Hamming distance and ranks the nearest 1,000 again by their `halfvec`; "unfiltered" (whole Libraries, nothing denied) searches the HNSW index with the Library as the only filter (`ef_search` 200); "filtered" (the rest) keeps the filtered HNSW with `ef_search` 200. The model id is written into the statement as a literal (checked as a name) with `plan_cache_mode = force_custom_plan`, so the partial HNSW index is always usable, and the index routes read by key whatever the statistics say. `LibrarySearch` runs words (now `WordsLane`), meaning (the query's embedding first) and concepts on virtual threads, each on its own connection; in a search of now a lane whose statements pass 500 ms (`suci.search.lane-budget-millis`) is left out and named in `"late"` (the field appears only then), and each lane's time is padded to 25 ms steps (`Pad`). The confirm reads a first page of `max(30, 3 × limit)`, then 200. An as-of search maps its documents to their Editions once (`KeywordSearch.editions`) and every lane reads those Editions' passages; it covers at most 2,000 documents (was 50,000). The default pool is 20 connections (was 10): a search uses up to 3. `SearchRoutesLeakageTest` compares two worlds differing only in hidden plants (near-duplicates of the query's vector, 10,000 hidden passages with the query's word, 10 against 10,000 denied documents, a hidden Library in the reader's partition) on every words and meaning route: the same answers on all six, and K-S D 0.0 to 0.007 on the padded step; unpadded, every route's time follows the plants (below). The bench drives the new routes, 8 and 24 clients, route sweeps, recall at re-rank 400 and 1,000, as-of at 80, 480 and 2,000 documents, and the query embedding when a worker is named.
- **Search by words in one statement, by the scope's own size (`WordsLane`, S11 search speed §5).** `WordsLane.rank` (the signature of `KeywordSearch.rank`, which it replaces once `LibrarySearch` is switched) reads all languages in one statement, with the language as a row filter. A scope of up to 50,000 passages, and every as-of search, is read from its documents (`ScopeDocs`), with the same passages chosen as before. A larger scope, or a whole Library with nothing denied, takes one branch per term that stops at 5,001 passages in scope, with parallel workers off; an answer not cut is unchanged, and a cut one keeps the first passages in storage order within the term that fills it (LIMITS). Every statement names the reader's Libraries, so only their partitions are planned and read, with custom plans. `LexStats.of` holds each version's languages and term weights in memory once read (versions never change), so a search reads only which version is in use.
- **Search speed, foundation (S11 search speed §3–§4).** `chunk_index_documents.passages` counts each document's passages in the search copy (kept by `chunk_index_refresh` and by `chunks_erase`), so a search chooses its route by summing its scope's documents, not by counting up to 200,001 rows. `chunk_bits` holds each served passage's vector as 384 bits (`binary_quantize`), keyed by document, for an exact scan by Hamming distance; it follows `chunk_index` and goes with its passage, and the shred vacuum covers it. The HNSW index is built with `ef_construction` 128. `ScopeDocs` resolves a reader's scope to its documents once (`docs`), sums their passages with an early stop, and finds the scope's Libraries from the rule's roots. pg_textsearch is still created where loaded but no longer meant for search.
- **Search at scale benchmark (`suci-eval/bin/bench.sh --search`, `SearchBenchRun`).** 1M and 10M passages through the real search code with 8 clients: at 10M the R2 gate (p95 under 200 ms, "now") is missed except meaning in a 0.1% scope (171 ms); whole-Library meaning 258 ms, words 1.5 s; Recall@10 of filtered HNSW 0.54–0.86. Both of Fable's conditions are met: the unfiltered HNSW route and the pg_textsearch proposal lane are needed. Figures in LIMITS, "Search at scale (S11)".
- **Search by concept (`modes`: `graph`).** A banking term in the query also finds the passages that use another name for it (CET1, Common Equity Tier 1), and then those that name a concept one statement away in a Domain KG the reader may read, asked through `GraphQueries`. It counts half in the fused order. The graph is asked while the words are ranked; when it has not answered in 150 ms, the asked concepts alone are used, and the audit line says so.
- **Leakage v5: search says nothing of what the caller may not read (`LeakageV5ServerTest`).** Hidden documents are planted in a Wing the reader may not read: better matches, exact twins of her documents (the same words, so the same vector) and a Domain KG. Over `POST /api/v1/search` and MCP `search_catalog`, every answer is the same byte for byte (apart from the time asked) with them in the index and out of it, at every limit, in each mode and as of a time, with no word statistics and with statistics built from the readable Wing; statistics built from the whole Bank do flip the order, so the probe would see them if they counted. Also probed: as-of (quarantined then and released now, superseded, a concept recorded after `knownAt`), shred and search switched off (nothing by words, meaning or concept at once), agents (the same answers as the person behind them; nothing once that person has left), the exact and index vector routes (no hidden passage, and K-S timing with 3,000 planted hidden near-duplicates: exact D 0.03, index D 0.08, both under the bound), the concept lane (an unreadable KG adds nothing; the graph call is audited) and the Access Explorer (a hidden node answers as a missing one for why, who and what). The control plants a scope that is skipped into the server and the sweep reports it at every door; without it, 0 findings.
- **Search by meaning as well as by words.** Where an embedding worker is named, `POST /api/v1/search` also ranks the passages in the reader's scope by their vectors' distance to the query's, and fuses the two orders (`Fuser`, reciprocal rank fusion in whole numbers); each hit says its place in each. Up to 200,000 passages in scope every distance is computed; past that the HNSW index is scanned iteratively. When the worker does not answer within 3 seconds, words alone do, and it is left alone for 10 seconds. `modes` picks one or both.
- **Word statistics for ranking.** `POST /api/v1/search/stats {under, reason}` counts words in the documents under a node (at most 500,000 passages) and proposes them for every search (`search.stats.set`, over the whole installation); a rare word outweighs a common one once a second person approves. A version is named by its hash and never changes, and each answer names the one it used. Words in fewer than 5 documents are not kept: they weigh as a word in 4 passages would, like any word the statistics do not know, and a shredded document's own names do not live on there.
- **Keyword search.** `POST /api/v1/search` returns the passages that best match a query among those the caller may read, now or as of a time, with a snippet and the matching words' places. The reader's scope is in the statement that finds passages, the ranking uses nothing outside it, and every hit is read again in one statement that applies the scope and the publication rule. No totals or scores; the audit log has the query's SHA-256 only. English, French and German words are found in any of their forms (Lucene's Snowball stemmers, used as a library); a document whose front matter names no language takes `suci.search.default-language` (`und`: exact words only). Every term weighs the same until word statistics are set. MCP `search_catalog` uses the same search now: a passage needs any of the words, not all; the best matches come first; and Editions the agent may not read no longer crowd out those it may (the first search looked at ten times the limit and filtered afterwards). Its audit line no longer has the query's text. It takes `validAt` and `mode` (lexical, vector, graph) too.
- **PDF text.** A PDF's text layer is read page by page in reading order and goes through Tier 1, Tier 2, Tier 3, facts and search like Markdown; MCP `get_edition` shows it too. The extract step's detail says where each page is (`page=2;char=1840,3702`) and how many pages have no text. Apache PDFBox 3.0.8 reads it in a short-lived Java process with its own small heap and a time limit, so a hostile file is skipped with its reason and can harm neither the node nor the acquisition. The same PDF gives the same text on any machine: no installed font is read. Scanned and encrypted PDFs are skipped with that reason. Settings: `suci.dock.pdf.*`. Every tier and the index now take a document's text from one place, `DocumentText`; the text of Markdown and other text documents, and its spans, are as before.
- **Documents are indexed again when they need it (`reindex` job).** It makes an Edition's passages with the Dock step's own code and then queues its vectors; passages that come out the same are not rewritten. It is queued when search is turned on again, when a document is moved out of a switched-off subtree or its Volume is renamed, by `POST /api/v1/search/reindex` (`node`, `reason`; `search.manage`), and by a sweep for published Editions with missing or outdated passages or without vectors. `chunk_state` records what each Edition was indexed with. A shred, or search turned off, while the job works leaves nothing.
- **Background jobs have their own workers.** `embed` and `reindex` run on `suci.dock.background-workers` (2) threads a node, newest first, and no longer take the Dock's workers from new documents.
- **`shred-vacuum`.** After a shred, or search turned off, deletes passages, one vacuum of the passage, vector and search tables removes the dead rows as soon as no transaction can see them. `docs/LIMITS.md` says what still remains.
- **Keyword ranking with frozen statistics (`suci-query`, package `lexical`).** `Analyzer` turns passages and queries into the same folded terms; `Bm25` ranks by weights from a versioned table, so a hidden passage changes neither the order nor a score of the visible ones, and ties are broken by passage number. Schema 0.23.0 adds the statistics and embedding model tables, and creates the extension `pg_textsearch` where the server loads it.
- **Iceberg is tested like Delta (lake parity).** The lake tests of the server run for both `delta` and `iceberg`: `LakeEditionsTest` and `LakeObjectLockTest` by parameter, and the server tests that publish, shred and audit (`SuciServerTest`, `FactsServerTest`) by a second class for Iceberg (`SuciServerIcebergTest`, `FactsServerIcebergTest`) that runs the methods marked `@LakeParity` and nothing else. `LakeParityTest` writes the same 200 Editions (singly and in group commits) and the facts and table rows of each by 200 jobs at once into both formats and requires equal read-back, equal shred outcomes and no plaintext in any lake file. The lake audit's file count is now per format: 2 files per Edition in Delta (data, log entry), 4 in Iceberg (data, metadata, manifest list, manifest).
- **A race in the lake tables' group commit is fixed (`LakeTables`).** When the leader of a group commit emptied the queue, it looked the queue up again and could carry on into the queue of a job that arrived at that moment, while that job's own leader was committing it: two leaders, and one removed the queue under the other (a `NullPointerException`, found by the 200 jobs of `LakeParityTest`). The leader that empties the queue now stops.
- **Access Explorer, server side.** Who may reach what, and why, now or as of a time (`validAt`, `knownAt`). There is no console page yet.
  - **Endpoints.** `GET /api/v1/access/why` gives the decision and every ACL line or role behind it, with the groups it comes through. `GET /api/v1/access/who` lists who may, page by page, and `group=` opens a group. `GET /api/v1/access/what` lists the subtrees someone may reach and those denied.
  - **One derivation.** `PgAccessControl.derive()` returns the Library Card with its lines, and `scope()` folds the same lines, so the explanation is what is enforced. `Authority.met` does the same for an agent and the people behind it.
  - **Who may ask.** The new permission `access.explain` (admin, auditor, compliance-officer) over the node; anyone may ask `what` about themselves. A node the asker cannot see answers 404 like one that does not exist, and is left out of every list. Every call is a privileged audit line.
  - **Tests.** `AccessExplorerServerTest` compares 12,000 random cases per run with enforcement and with a model that uses no SQL: nested and cyclic groups, DENYs, expired and future grants, inactive principals, and agents with sponsors.
- **Passages get vectors (`embed` job), off until a worker is named.** With `suci.search.embed.endpoint` set, an Edition's passages are embedded after it is published, by `intfloat/multilingual-e5-small` (MIT, 384 dimensions, approved by the owner) in suci-ml; publication never waits, and until then the Edition is found by its words only. The model and the hash of its file come from `embed_models`, and an answer from another model, or that is not one unit vector for each passage, is not stored. Vectors are kept in `chunk_vectors` whatever the Edition's state and go with their passage (shred, search turned off); the refresh of `chunk_index` copies them for Editions readers can see now, so releasing an Edition computes nothing. The job's row records `vectorsSha256` over the stored vectors and the worker's runtime facts. `ml.proto` gains fields, appended. Nothing searches the vectors yet.
- **Search can be turned off for a subtree (schema 0.22.0).** `PUT /api/v1/search/indexing` with `search.manage` (admin) turns search off at a node and everything under it, with no exception lower down: at once, deleting the passages there in the same transaction, and nothing there is indexed while it is off; a document moved there loses its passages too. Turning it on again is a maker-checker change (`search.index.on`).
- **Readers' search copy (schema 0.21.0).** `chunk_index` holds the passages of exactly the Editions a reader can see now, in 16 partitions by Library. The database keeps it in the transaction of each change, so a quarantined, superseded or shredded Edition leaves with the commit that hides it; writers of one document take turns. A window that opens or shuts is bounded by `window_to`, and a sweep (`suci.search.sweep-seconds`, 5) refreshes it: late, it hides and never shows. No stems or vectors yet, and nothing searches it yet.
- **The Dock's `index` step (schema 0.20.0).** After `route` and before `publish`, an Edition's text becomes passages in `catalog_chunks`, which replaces the placeholder tables `catalog_chunks` and `chunk_vectors`. The text of an Edition with a key is sealed under it, and shredding deletes the rows; the step records `chunksSha256`, the same for the same document. The language comes from the front matter. Moving a node no longer rewrites passages. Nothing searches them yet.
- **Agents can choose a knowledge graph.** MCP `query_graph` takes `kg`, a list of Domain KG slugs, `facts` or `mentions`, through the same checks as `POST /graph/query`; the slice leakage suite probes it for held, withdrawn, superseded and shredded Editions.
- **Test runs clean up after earlier ones.** The first database test of a run drops the throwaway `suci_*` databases that killed test JVMs left behind: only names tests make, idle for thirty minutes (six hours until the Sprint 11 change, which let a busy day pile up dozens), with nobody connected.
- **Passages for search: the chunker (`suci-dock`, `Chunker` version 1).** Splits a document's text along its Markdown headings, tables, lists, paragraphs and code into passages of about 200 words, 320 at most, with no overlap and no hole; the front matter is left out. Each chunk has its heading path, its span in the unit extracts use, and a SHA-256; one hash covers them all, and a test pins version 1's output. It uses Sūci's own word count, so the result does not depend on the JDK.
- **Bulk loader no longer hangs when a worker fails mid-COPY.** The open COPY is cancelled before its connection is closed, so the load reports the error and pooled connections go back to the pool. `BulkLoaderFailureTest` reproduces the hang without the fix.
- **The Graph Lens's confirm statement has a time limit (2 s).** Past it nothing is confirmed and SQL answers, so a blocked confirm cannot hold a request (`LensConfirmTimeoutTest`).
- **NOTICE** gains gRPC (with the shaded Netty) and Protocol Buffers.
- **A log reader no longer skips a row held by the newest running transaction.** `OutboxCursor` (the graph relay, the Graph Lens, VisibleNow) took a snapshot's xmax as the point past which a gap is a rollback; a running transaction can be above it, so on a quiet server its row could be passed over for good. It now waits for a transaction id given out after the gap was seen, and writers take their id before a position (`log_writer_id` triggers). The relay, which reads inside a transaction, passes a rolled-back gap one run later than before.
- **An incremental bulk load commits its statements and the `graph-bulk` epoch in one transaction**, so the Graph Lens never confirms an answer that misses loaded statements. A rebuild load, which needs an empty store, still bumps the epoch at its end.

## Sprint 10

- **Gate fixes (Sprint 10 gate).** New `LeakageV4ServerTest`: each narrowing change (end a grant, add a DENY, remove a member, move a node, revoke a key, quarantine, shred, let a window expire, remove a KG route) is committed by direct SQL and every door is probed at once (REST graph query, node, neighbourhood, content, extracts, tables, facts; MCP query_graph, get_edition, search_catalog), with the epoch listener killed and notifications dropped and again with both working; every door shows the Edition before, none after, and undone changes show again within 2 s. 0 findings. It also pins today's catalogue search (10x over-fetch, can return fewer than the limit). The shredding canary (in the title and a table cell) is now looked for in every text, varchar, JSON, array and bytea column of schema `suci` and in the raw bytes of every file under the server's home: none found. `docs/LIMITS.md` states exactly what Lens equality evidence was run (600 random cases and a 75 s concurrent run; the 10,000 cases are a condition for turning the Lens on, for S11). `extractions.recorded_at` is declared in its `CREATE TABLE`.
- **Benchmark (Sprint 10), `suci-eval/bin/bench.sh`.** Builds a synthetic bank KG in a database of its own (up to 10M vertices, 40M quads, 100k Editions with slices, 1,000 Wings) and measures bulk-load rate; 1–3 hop and path latency for SQL and the Graph Lens under random readers; Lens build time, memory and publish-to-Lens lag; epoch propagation across three nodes; Tier 3 gateway overhead against the local stub; and facts query latency. It runs under heavy.sh and nice with a disk guard, writes JSON and cleans up. A small run is part of the build (`BenchTest`). The 10M-vertex figures are in `docs/LIMITS.md` ("Benchmark (S10)").
  - **Known issue recorded.** A bulk load whose worker fails mid-COPY hangs instead of reporting the error. Fixed in Sprint 11.
- **Graph Lens (Sprint 10), off by default (`suci.graph.lens.enabled`).** An in-memory, off-heap copy of the object edges answers the explorer's 2–3 hop neighbourhood reads.
  - **Confirm.** Every answer is confirmed in one SQL statement (scope, publication, the outbox and publication-log heads, the graph-bulk epoch) and computed again in SQL if anything fails, or if the Lens errs, is busy, or runs out of its work budget or the request's deadline.
  - **Cost.** A read skips hidden graphs without reading them, so it costs the same however many statements its anchor has in hidden graphs (pooled K-S at 1M hidden statements: D = 0.04).
  - **Health.** `/api/v1/health/ready` shows only the Lens's state, a fixed reason and its ceiling; sizes and counters are at `GET /api/v1/admin/graph-lens` (administrators).
  - **Memory.** Above `suci.graph.lens.max-memory-mb` it disables itself, checked before each allocation. A graph-bulk change rebuilds it in full.
  - **Explorer.** The row cap now counts drawn edges only.
- **Sūci Tools 0.2.0 and Sūci Lake 0.2.0 (ported from Drishti Tools 1.3.0 and Drishti Lake 0.10.0).** `suci.tools.version` and `suci.lake.version` are 0.2.0. The Aerospike client (with gnu-crypto, GPL-labelled, and luaj) is excluded from `lake-load` in suci-dock, the enforcer bans it on every class path, and `lake.format: aerospike` (or an `aerospike://` root) is refused at start in one sentence. The licence scan of suci-app is now an allow-list (plus a longer deny-list of GPL, AGPL and LGPL spellings). The Dock's lake runtime is pinned to an empty lake folder, so the lake's new unmanaged-lake check on every append sees no lake file (`LakeEditionsTest.noLakeFileOutsideTheDockRefusesAnAppend`).
- **Epoch caches (Sprint 10).** A cache never serves an answer the database would refuse at that moment.
  - **Listener.** `PgEpochClock` listens on its own connection. While that connection is down, every cache is bypassed, and a reconnect drops every entry.
  - **`EpochCache`.**
    - Each lookup first reads `cache_epochs` and the database `now()`, and new entries carry that reading.
    - An entry is dropped when an epoch it depends on moves, or at its next date boundary.
    - Node-keyed entries are capped at 256 per principal.
    - Notifications only free memory.
  - **What uses the caches.** `NowAccess` (card scope, permissions, roles) and `NowBindings` back `Authority`, `GraphScopes.forReader` and the Dock gate. As-of questions are never cached.
  - **`VisibleNow`.** The Editions readers see now, as a bitmap over `card_no`, fed by `publication_log`. It is used only when the log head equals its applied position and `now()` is before its next boundary. A failed round forces a full rebuild.
  - **Revocations are stamped with the database clock.** "End now" for a grant, a membership or a role writes the database's `now()`, not the server's.
  - **Creating a Library bumps `acl` and `library-card-scope`.**
  - **Shutdown.** A node leaving the cluster waits at most 2 s.
  - **Tests.** `EpochDifferentialTest` compared 57,600 cached answers with direct SQL and found 0 wrong, with listener kills. The control finds a leak by step 21. Also `RevocationClockTest`, `NowAccessTimingTest` and `NowAccessBoundTest`.
- **Facts as data (Sprint 10).**
  - **Tier 1 extraction.** Tier 1 now reads quantities from prose and table cells into `suci.facts` and each Edition's `urn:kg:facts/<card>` slice. It covers amounts, ratios, percentages, basis points, thresholds, limits, dates, durations and counts.
  - **New endpoints.**
    - `GET /api/v1/facts` answers within the reader's scope, now or as of a time.
    - `GET /api/v1/editions/{card}/tables[/{n}]` returns an Edition's tables as JSON or CSV.
  - **Lake copy.** After publication, the `lake-tables` job copies facts and tables to `suci_facts` and `suci_tables`. They are sealed under the Edition's key unless its protection is NONE.
  - **Built-in slices.** The mentions, facts and tier3 slices are left out of graph queries unless `kg` names them, and cannot be used as Domain KG slugs.
- **Tier 3 language-model gateway (Sprint 10, `suci-llm`).** Language-model extraction, off by default.
  - **Providers:**
    - configured, each with a residency class;
    - OpenAI-compatible (vLLM, llama.cpp, Ollama, Azure OpenAI), plus a stub for tests;
    - production refuses `external` providers without the owner's signed allowance.
  - **Policies:**
    - bitemporal, per subtree; the nearest policy wins;
    - an MNPI lock turns a whole subtree off;
    - encrypted (ENVELOPE) Editions go to local providers only;
    - widening needs maker-checker (`llm.policy.set`).
  - **Safeguards:**
    - names and identifiers are redacted before text goes to a non-local provider;
    - answers must fit a strict JSON Schema, and every extracted span must be found in the document;
    - prompts use a fixed template and the model gets no tools;
    - calls run at temperature 0 with a seed.
  - **Budgets:**
    - reserved before any call, then settled or released, and swept when a reservation expires;
    - a spent budget answers 429 with Retry-After;
    - budget changes need maker-checker (`llm.budget.set`).
  - **Evidence:** every call is recorded in `llm_calls`, sealed under the Edition key for ENVELOPE Editions, with a per-Edition replay cache and generations.
  - **New endpoints:**
    - `POST /api/v1/editions/{id}/extract3`;
    - `/api/v1/llm/policy`, `/api/v1/llm/policies` and `/api/v1/llm/budgets`;
    - the `extract3` after-publish job, which writes tier 3 extractions, facts and the slice `urn:kg:tier3/<cardId>`.
- **Graph explorer (Sprint 10):**
  - `GET /api/v1/graph/neighbourhood` (iri, hops up to 3, limit up to 2,000, under) and `GET /api/v1/graph/expand` (iri, group, cursor, limit). Both run through `GraphQueries`: same scope, agent intersection, limits, audit and errors.
  - Nodes, edges, labels, types, `degreeInScope` and group counts cover only graphs in the caller's scope. A hidden node answers the same 404 as a missing one, and `truncated` and `next` never reflect hidden data.
  - Above 300 nodes, leaves are grouped by `rdf:type`.
  - Added to the graph leakage suite, with tests for planted hidden neighbours and K-S timing (600 per side).
  - Console: a WebGL explorer at `/graph/explore` (sigma.js 3.0.3, graphology 0.26.0, graphology-layout-forceatlas2 0.10.1, all MIT, vendored; NOTICE added).

## Sprint 9 gate re-check fixes

- **The approver sees who is inside a member group.** A `group.member.add` whose member is a group shows its current members, nested
  ones included, as `membersGaining`, and they are part of its basis: anyone who joins that group while the change waits makes it STALE.
  Joining a group that is itself waiting to join a group (or is inside one that is) is proposed too (202), not applied at once.
- **Immediate group joins cannot race a role grant.** The "reaches no role" check and the membership are written in one transaction that
  locks the group and every group it is in (`principals ... FOR UPDATE`), the row a role assignment locks.
- **Timing.** `PUT /api/v1/graph/kgs/{slug}/routes` runs the same probes for a missing or malformed slug (against a fixed absent node) as
  for a hidden KG; the Hold Shelf and ontology node checks always run both the existence probe (`PgStacks.exists`) and the reach check;
  `PgStacks.reachableByAll` asks every principal about every node instead of stopping at the first empty answer. The leakage suite times
  the routes door (pooled K-S, n = 600, fails at p ≤ 0.01 with D ≥ 0.1).
- **Temporary space in production.** The production profile refuses to start when the database role has no `temp_file_limit` (-1),
  unless `suci.database.allow-unlimited-temp-files=true` (default false); then the readiness check lists it under `warnings`. Outside
  production it stays a warning.
- **Tests.** `PgGraphTimingTest` asserts p > 0.01 again and is `@Disabled` as the known residual until Sprint 10, so it shows as skipped;
  `DomainKgServerTest` takes its as-of boundary from the database's clock; new `StartChecksTest`; two new `GroupMembershipServerTest` cases.
- **Docs.** `Authority.power` and `admin` say they test installation-wide powers per principal and must intersect by node if a power door
  becomes node-scoped.

## Sprint 9 gate fixes

- **Agents at every door.** An agent holds a permission, sees a node or counts a child only where its own roles and every person behind
  it (its sponsor, or for older agents everyone who issued it a key) agree; with anyone behind it inactive, or nobody, it holds nothing.
  `Authority` gains `power`, `admin`, `reachable`, `reachableChildren` and `seers`; the catalog (`/api/v1/catalog/editions`, which served
  extracted metadata on the agent's own card), the Stacks (nodes and child counts), the Hold Shelf and ontology node checks, ontology
  binding impact counts, the audit log, Admin > Configuration, the people list, the Roles page and approval gates now go through it.
  Proposing a maker-checker change checks the proposer the same way (`PgAdminChanges`).
- **Joining a group that holds a role is a grant.** `POST /api/v1/admin/people/{group}/members` into a group that holds a role, itself or
  through a group it is in, proposes a `group.member.add` change (202) for a second person; the joiner and proposer may not approve it.
  A group that reaches no role takes a member at once (200), as before.
- **Proposing Domain KGs over REST.** `POST /api/v1/graph/kgs` and `PUT /api/v1/graph/kgs/{slug}/routes` answer 202 with the change id,
  after graph.manage at the node; a node or KG the caller cannot see answers 404. A slug in use gets one neutral sentence.
- **ASK and the depth cap.** An ASK answered no while a repeated path stopped at its 8-step cap says `truncated: true`,
  `truncatedBy: DEPTH` (REST and MCP), from `GraphReader.askBounded`.
- **`GET /api/v1/graph/kgs`** lists only routes to ontologies bound where the reader may read.
- **A hidden `under` costs what a missing one does.** The graph door checks a node's existence with one index probe (`PgStacks.exists`);
  it used to load the node with its child and Edition counts, which made a hidden node about 0.1 ms slower to refuse (seen by the
  pooled timing test for an agent, which checks once per person behind it).
- **Tier 2 trust.** No Admin override row may set `suci.extract.tier2.*`. The production profile refuses to start with Tier 2 on and no
  `model-sha256`, or with plaintext gRPC to a worker off this host unless `suci.extract.tier2.allow-plaintext-remote=true` (default false).
  Every Tier 2 key is documented in `application.yaml` and CONFIGURATION.md.
- **At start:** an audit line `admin.maker-checker` states whether maker-checker is on; a database role with no `temp_file_limit` is
  warned of, and reported under `warnings` by the readiness check in production.
- **Tests.** The leakage suite's full run now probes a wider-than-sponsor agent and an orphaned agent; new `AgentDoorsServerTest`,
  `GroupMembershipServerTest`, `Tier2TrustTest`; Domain KG tests go through the new endpoints. Flakes fixed: the 429 test has its own
  two threads and a latch; the timing tests take one pooled sample of 600 a side and fail only on p ≤ 0.01 with K-S D ≥ 0.1 (`@Tag("timing")`);
  acquisition waits are 120 s; a time boundary comes from the database's clock. `PgGraphTimingTest` records its p until Sprint 10.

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
- **The server application: Spring Boot 3.5.16, as Drishti's server** (`suci-app`, one executable jar,
  `java -Dsuci.config=/etc/suci/suci.yaml -jar suci-app.jar`, port 19490, virtual threads). Drishti's layout and names:
  `SuciApplication`, `ServerConfiguration`, `NodeLifecycle` (join, ready on schema check, heartbeat, leave);
  `security/` `TokenFilter` (HS256 bearer from the console; health and the cluster map open), `Principal`, `Entitlements`;
  `api/` `AuthController` (`POST /api/v1/auth/login`, service only), `SessionController` (`/api/v1/auth/sessions`),
  `MeController` (`/api/v1/me`), `ShellController` (`/api/v1/shell`: menus and tiles decided by the person's powers from
  `shell/sitemap.yaml`), `ClusterController` (`/api/v1/cluster`, `Suci-Cluster-Epoch`), `HealthController` (live, ready),
  `ApiExceptionHandler` (problem JSON with `SUC-nnnn` codes, as Drishti's `DRS-nnnn`). 7 end-to-end tests on PostgreSQL.
- **Settings managed as Drishti's** (docs/CONFIGURATION.md): `suci.*` properties in `application.yaml` with `${SUCI_...:default}`
  placeholders; precedence application.yaml < `application.local.yaml` (install folder) < **Admin override rows** < settings files
  (`-Dsuci.settings.file=/abs/base.ini,/abs/secrets.ini`, applied first thing in `main`, printed with secrets as ••••) < environment
  (named placeholders and Spring's relaxed names) < arguments. **Named resources** `[db.catalog]`, `[lake.editions]`; secrets'
  **`<key>-file` twins** (mounted secrets). `SuciConfig.fromProperties` binds them (the `-Dsuci.config` YAML file is gone).
- Schema 0.6.0: `config_overrides`, Admin override rows written only through `admin_changes` with four eyes (`PgConfigOverrides`),
  loaded at start by `OverrideRows` (an EnvironmentPostProcessor) just below the environment; never a secret, the node, the database,
  sign-in or the profile. `GET /api/v1/admin/settings` lists every setting with its value and origin; `POST .../changes` proposes,
  `POST .../changes/{id}/approve` approves (another administrator with change.approve); `GET /api/v1/console/settings` serves the console's rows.
- **The development administrator `suci-dev-admin` / `suci-dev-admin123`** (as Drishti's `drishti-dev-admin`): created on the first
  start with no account that has a password (one node of several), holding system-admin, library-admin, curator and compliance-officer over
  the whole installation. **`suci.profile=production`** refuses to start with sign-in off or while that account signs in with its published password.
- Schema 0.7.0: **the System Administrator holds every right at every node** (every permission, content included: the owner's rule).
  The development administrator is now system-admin alone. Roles at any node (reader, contributor, wing-admin, ...) covering that node's
  subtree are pinned by tests. Fixed: a role over the whole installation (the empty path, as the seed admin holds) now reaches every
  Library in the Library Card scope.
- Schema 0.8.0, **roles as the owner set them**:
  - **Node roles** at any node, covering its subtree: `reader` < `writer` < `curator` (each includes the one before) and `admin`
    (manages the subtree; reads no content unless also given a content role). `library-admin`, `wing-admin` and `contributor` are gone.
    Whoever holds `role.assign` over a node grants node roles there.
  - **Platform roles**: `system-admin`, `auditor`, `compliance-officer`, `key-custodian`, `examiner`, `agent`; granted only with `role.manage`.
  - **Four eyes**: no one grants a role to themselves (`role_assignments` CHECK as well). `POST /api/v1/admin/roles/assignments` for
    yourself records a proposal; `POST /api/v1/admin/roles/changes/{id}/approve` by someone with `change.approve` who is neither the
    proposer nor the receiver.
  - **Need-to-know**: `GET /api/v1/admin/directory` (needs `directory.manage` at the node) shows nodes, editions, windows, protection and
    classification, never extracted metadata. Content (`GET /api/v1/catalog/editions?volume=`) needs the Library Card; readers see the
    visible edition, curators every edition.
  - **Privileged reads**: every content read is in the audit log; a read by a system-admin is flagged (`audit_log.privileged`) and listed at
    `GET /api/v1/admin/audit/privileged` for compliance officers and auditors.
  - Production warns when fewer than two people hold system-admin.
- **Platform roles need role.manage over the whole installation**: a system-admin of one Library may not grant them
  (`AccessControl.installationPermissions`).
- For the console's Admin pages: `GET /api/v1/admin/roles?at=` (who holds which role at a node: HERE, INHERITED from where, or BELOW;
  the catalogue; requests waiting; what you may do), `POST /api/v1/admin/roles/assignments/{id}/end` (by whoever could grant it), and
  `GET /api/v1/admin/audit?days=&privileged=` (`PgRoleViews`, `PgAudit.lines`).
- Fixed: with sign-in on, an account named `suci-dev-admin` was treated as the sign-in-off stand-in (every power, no role checks, its
  reads not flagged). The stand-in now applies only while `suci.auth.enabled=false` (`Authority.standIn`); a test pins it.
- **Container image** (`Dockerfile`): the Maven-built jar on `eclipse-temurin:25-jre`, settings from `SUCI_*` or `SUCI_SETTINGS_FILES`.
- **Cluster epoch fixed** (found with the 3-node kit): it was the newest start time plus the count, so it fell when a node left, and it
  was sent only by `/api/v1/cluster`. Now `ClusterView` keeps an epoch that only grows (on any change of members), read from the
  database at most once a second, and every answer carries it (`Suci-Cluster-Epoch`), so a console learns of a departure at once.
- **Ontology Editions and their bindings to nodes** (Sprint 7, F-ONT; schema 0.16.0; contract suchi-docs/design/S7_Ontology_Contract.md):
  `POST /api/v1/ontologies` publishes suci-packs' compiled bundle (LinkML, OWL and SHACL) as an ontology Edition after checking its
  format, each text's SHA-256, that the OWL and SHACL parse as Turtle (Apache Jena 6.4, its JSON-LD left out) and that the OWL declares
  the bundle's `owl:Ontology` and `owl:versionIRI`; up to 8 MiB. The manifest is signed with the node's Edition key (ML-DSA-65 +
  Ed25519, its own purpose `suci-ontology-edition/1`), kept in the new `ontology_editions` (never changed: `refuse_change`). The same
  bundle again, byte for byte, answers 200 with the one kept; the same `versionIri` with other bytes is 409. `GET /api/v1/ontologies`,
  `/ontologies/edition` (texts and `signature.verified`). Bindings (`ontology_bindings`, now with `bound_by`, `bound_at` and a key to the
  Edition): `GET/PUT/DELETE /api/v1/stacks/ontologies` and `POST .../preview`. Bindings add up down the tree, the nearest wins per
  ontology; a change closes rows in transaction time and never updates them, so `validAt`/`knownAt` give any earlier answer again; the
  preview counts the nodes, Volumes and Editions a change reaches and names the nodes below that keep their own. Visibility as the Stacks
  (404 where you cannot see; the preview neither counts nor names a hidden node), `ontology.publish` at the node, every change and every
  refused preview audited, the `ontology` cache epoch bumped. A binding holds from now or a past date, never a future one; its rows are
  only ever closed (a trigger allows setting `tx_to` and nothing else; no DELETE or TRUNCATE), and a change's transaction time is the
  database's clock once its lock is held. The console's Ontologies menu item is live. `NOTICE` carries Jena's attribution.
- **Request bodies are bounded**: an Edition upload and an ontology bundle are read only after the right is checked, and never beyond
  their limit (refused by Content-Length, or once one byte too many has arrived when it is chunked); Spring buffered the whole body
  first, of any size. A write sent with an `Idempotency-Key` is held for hashing only up to the endpoint's own limit.
- **Sprint 10 foundation:**
  - **Schema 0.19.0.**
    - **Epoch triggers.** Cache epochs move in the changing transaction, from statement triggers, once per epoch per transaction: `acl`, `library-card-scope`, `ontology`, `kg-routes`, `llm-policy`. Nothing in Java bumps them any more except the bulk loader, which bumps `graph-bulk` once per load. `Epochs` is the map of which tables move which epochs, and `EpochMapTest` proves the triggers match it in structure (pg_trigger) and in behaviour (each table changed, rolled back).
    - **`catalog_cards.card_no`.** A dense identity number per card, for S11's bitmaps.
    - **`publication_log`.** Append-only (position, kind, volume, card, tx_id), written by triggers on `edition_events` and `volume_windows` in the same transaction. Holds and releases of legal holds are not logged, since a reader sees no change. Each visible change notifies `suci_visibility` with its document, and an outbox write notifies `suci_graph` with its highest position.
    - **New permissions and change kinds.** Permissions `llm.use` (curator) and `llm.manage` (admin); maker-checker kinds `llm.policy.set` and `llm.budget.set`.
    - **Tier 3 tables.** `facts` takes its Tier 1–3 shape. Adds the `llm_*` tables; `extractions` kinds FACT and RELATION; the Dock steps `facts`, `tables` and `extract3`; the reserved `facts/` and `tier3/` graph slices.
    - **Scope-first indexes.** `rdf_quads (g, p, s, o)` and `(g, p, o, s)`.
    - **`work_queue_open`.** A partial index on open work, so a Dock claim no longer walks every finished row. At 110,000 rows a claim took 85 ms, which held the Dock to 7 Editions/s; with the index the Dock publishes about 60/s on the loaded machine.
  - **One publication rule in Java.** `ReaderSql` is the only main source that writes `reader_edition(`. The catalog, search, stacks, editions and graph scope all call it (`ReaderSqlTest`).
  - **Scope-first graph reads (closes the S9 timing residual).** Every pattern and path step reads `rdf_quads` graph by graph from the reader's scope. Each read is fenced so that partitions are pruned at run time, and constants are hidden from the planner's statistics. Measured on the loaded machine: K-S p = 0.36, against 6.8e-147 in Sprint 9. SPARQL conformance unchanged (139/139).
  - **Dock.**
    - The `DockStep` and `DockJob` interfaces. Spring beans are registered at start, so a lane adds a step or an after-publish job without touching `DockService`.
    - Stubs: a `facts` step (skipped until built) and the `lake-tables` and `extract3` work kinds.
    - Publish queues each wanted job inside the publish transaction.
  - **`OutboxCursor`.** The relay's gap-safe reading of a position-ordered log, extracted. The graph relay uses it, and S12's change feed will.
  - **Interfaces.** `EpochClock` (core), `LensRouter` (graph SPI), `LlmGateway` (new module `suci-llm`), and the empty module `suci-graph-lens`. RoaringBitmap 0.9.25 (the lake's version) and networknt json-schema-validator 2.0.8 (the MCP SDK's own) are managed.
  - **Carried from the S9 gate.**
    - A shred during a bulk load waits at most 5 s for the term lock, then rolls back and retries; it fails in one sentence after 6 attempts (`ShredDuringBulkLoadTest`).
    - Production checks every seeded username, not only the two built-in ones, against both published passwords. The bootstrap order is documented, including a database first started under production.
    - Shredding also erases `llm_calls`.
- **Scoped property paths (Sprint 9, lane B):**
  - **Compiler.** The PostgreSQL compiler answers SPARQL property paths (`/ | ^ * + ?`) as recursive SQL that applies the reader's scope and the statements' known time at every step, so a path never passes through a graph the reader cannot see.
    - A repeated path follows at most 8 steps and cycles end. When stopping at 8 leaves a further pair unreached, the answer is cut with `truncatedBy: DEPTH`, decided from rows in scope only.
    - A path seeded from a join starts from at most 10,000 nodes.
  - **Refused before anything runs:** negated property sets, a path that can match zero steps with neither end a constant or already bound, a repeat whose body can match zero steps, and `p{0}`.
  - **Timing.** A constant graph is resolved through the scope inside the statement, so a hidden graph and a nonexistent one run the same plan at the same cost. An unknown term runs the same statement as a hidden one.
    - Known residual: a term used heavily but only in hidden graphs is still measurably slower (`docs/LIMITS.md`). Sprint 10 reads scope-first.
  - **Limits.** The statement time limit is never unlimited, and running out of temporary space (53400) is answered like a timeout. `temp_file_limit` for the server's role is set at deployment.
  - **Other graph stores.** `PgGraphScopes.expand` turns a subtree scope into its graphs, up to the store's `maxScopeGraphs`. `ValuesScopeRewriter` writes the scope into a plan for stores that cannot apply it themselves.
  - **Reserved IRIs.** Graph IRIs under `urn:suci:graph:` are reserved: schema CHECK `rdf_graphs_reserved`, also refused by the writer and the bulk loader.
  - **Parser.** `SparqlParser` reads groups that mix triples and paths.
  - **Proofs.**
    - The conformance kit has 210 cases, 76 of them paths.
    - A Jena reference provider runs rewritten plans and equals the oracle.
    - The random-scope property test covers paths and Domain KG slices.
    - EXPLAIN checks show a hidden graph and a missing one with identical plans and no buffers read.
- **Graph query surface (Sprint 9, lane A):**
  - **Endpoints.** `POST /api/v1/graph/query` takes SPARQL SELECT and ASK and answers W3C JSON results. It accepts `validAt`, `knownAt`, `under`, `graphs` and `kg`; `limit` is at most 10,000 and `timeoutMs` at most 30 s. When `kg` is given without `graphs`, only Domain KGs are read.
  - `GET /api/v1/graph/node` (labels, types and paged edges), `GET /api/v1/graph/kgs` (the KGs with a slice in scope, from the scope itself) and the MCP tool `query_graph`.
  - **One door.** All of them go through one door that reads the caller's Library Card for READ as of now.
  - **Errors.**
    - A hidden or unknown node answers 404, and the two cost the same.
    - Errors are one sentence; a parse error gives its position only, and errors from execution never pass through as 400.
    - An answer stopped by its time limit, or by a PostgreSQL resource limit, is cut by `TIME`, not a failure.
    - At most 2 queries at once per caller (429, `SUC-1029`) and 16 per node.
  - **Audit.** Every call is audited as `graph.query` with the query's SHA-256, never its text, with `on_behalf_of` for agents and `privileged` for system-admins. A future `validAt` or `knownAt` is audited DENIED.
  - **MCP.** `query_graph` sends its JSON once and audits the rows it sends.
  - **Agents do no more than the people answerable for them, at every door (REST, MCP and graph).** This was a leak before Sprint 9 outside the graph. A permission holds only where the agent and every person behind it (its sponsor, else the people who issued its keys) hold it. An agent with nobody behind it, or with anyone behind it inactive, holds nothing.
  - **Leakage suite v3** probes the graph surface: REST, MCP, the explorer, `under`, kgs, outsiders, provisioners, inactive sponsors and hostile input. Its control finds a planted leak. K-S tests check that a hidden `under` and a missing one take the same time.
- **First approver (Sprint 9):**
  - A fresh install started outside production now seeds `suci-dev-approver` beside `suci-dev-admin`, in the same transaction. The approver is a compliance-officer over the whole installation: it holds `change.approve` but not `role.assign`. Without it, the install's first grant could never be approved.
  - Settings: `suci.identity.seed-approver` (`SUCI_SEED_APPROVER`), plus `-username`, `-password`, `-display-name` and `-roles`.
  - Under production, the server refuses to start while the approver still signs in with its published password. It warns when fewer than two active people hold `change.approve` over the whole installation; the warning counts the compliance-officer and system-admin roles only.
- **Tier 2, Java side (Sprint 9, lane D):**
  - The Dock's `extract2` step reads entity mentions through the ML worker (GLiNER) over gRPC. It is off unless `suci.extract.tier2.enabled-under` names a subtree; when off it records `{"skipped":"tier 2 is off"}`.
  - Windows of at most 384 words are cut in Java at paragraph boundaries, and code-point offsets from the worker become Java offsets.
  - Rows are `extractions(tier 2, ENTITY, label, {text, score}, char=s,e)`. The step detail carries `tier2_fingerprint`, `resultSha256` and `sliceSha256`.
  - Mentions go into the card's own slice `urn:kg:mentions/<cardId>`, checked against the built-in closed `suci:MentionShape`. They are never typed with ontology classes and carry `prov:wasGeneratedBy urn:suci:software:tier2/<fingerprint>`.
  - While the worker is unreachable the step retries with backoff and the Edition is not published. A model that does not match the pinned `model-sha256` fails the acquisition. The client has deadlines, retries and its own concurrency limit (`suci.extract.tier2.*`).
  - Evidence: 200 documents give identical results across a worker restart and a different process count (`Tier2CorpusEvidenceTest`, opt-in). Throughput is in `docs/LIMITS.md`.
  - The `extract`, `extract2`, `graph` and `route` steps refuse to write for an Edition whose key has been destroyed.
- **Domain KG slices (Sprint 9, lane C):**
  - **Route step.** The Dock's `route` step writes one slice per KG, `urn:kg:<slug>/<cardId>`, for each KG defined at the Edition's Volume or above it that routes an ontology the Edition was validated against.
    - A slice holds the Edition graph's statements in that ontology's namespace plus the `rdf:type` statements naming its classes, sorted, with `sliceSha256` over its N-Triples lines.
    - KGs and routes are taken as of the Edition's commit. No backfill: adding a KG or a route does not slice Editions committed before it.
    - A slice that says anything about a subject other than the Edition or `<edition>#…` is refused and not written. The refusal is logged, counted (`suci.dock.route.refused`) and recorded by count and hash only, never by IRI.
    - The graph and route steps refuse to write for an Edition whose key has been destroyed. This is checked on the key row in the step's own transaction.
    - The route step fails if the Edition graph it rebuilds differs from the graph step's `graphSha256`.
  - **Change kinds.** `graph.domain.create` and `graph.domain.route` are ChangeHandlers; the proposer needs `graph.manage` at the node. Routes are closed in transaction time, never deleted. A retired KG's slices stay readable as history.
  - **Selectors.** `ScopeSql` applies the `tiers` and `kgs` selectors of a subtree scope as conditions beside the subtrees. Shelf graphs are read only when a scope asks for them.
  - **Shredding** drops every graph of the card (the Edition graph, KG slices and mention slices) and erases every change body of those graphs, including graphs dropped earlier.
  - **Term garbage collection.** Dropping graphs removes the dictionary terms only they used, collected once per shred.
    - One lock is shared by every term writer, including bulk loads from their first read of the dictionary, and taken alone, first, by the collector. A term being reused is therefore never removed.
    - No literal unique to a shredded Edition remains in `rdf_terms`.
    - New index `rdf_terms_datatype`.
  - **Bulk loader** refuses graphs named as an Edition's slice.
- **Maker-checker, generalised (Sprint 9, lane F):**
  - Whatever grants or widens access waits for a second person. `PgAdminChanges` keeps every kind's rules over `ChangeHandler` beans: `role.assign` (every grant, not only a role for yourself), `scim.member.add` and `setting.change`. Other packages add kinds by declaring a bean, and a handler may name the permission its proposer needs (`proposePermission`).
  - The approver holds `change.approve` over a node covering the change's scope. They are not the proposer or the subject, nor an agent or sponsor of either (`same_person`), nor a member of a subject group. All of this is checked again in the transaction that applies the change, which holds it `FOR UPDATE`.
  - A changed before-state (`basis_sha256`) answers 409 STALE. A change that cannot be applied is recorded FAILED with one sentence. Changes expire after 7 days, and the proposer may withdraw one while it waits. Agents never approve.
  - The API is `GET /api/v1/admin/changes?state=&kind=&mine=`, `GET /{id}` (with `diff` and `you`), `POST /{id}/approve {note?}`, `/reject {reason ≥ 10}` and `/withdraw`. A change exists only for its proposer and those who could approve it (404 otherwise). Every transition and refusal is audited (`change.*`, ALLOWED/DENIED/FAILED).
  - The old approve URLs (`/admin/roles/changes`, `/admin/settings/changes`, `/admin/scim/changes`) stay for one sprint as aliases. `suci-admin approve` uses the new URL.
  - `suci.admin.maker-checker.enabled` defaults to true. False restores the flows from before Sprint 9 and is for development only: the production profile refuses it, and it can never be set by an Admin override row.
  - `group.member.add` is deferred.
- **Sprint 9 foundation** (schema 0.18.0; contract suchi-docs/design/S9_Contract.md):
  - **Domain KGs:** `domain_kgs` (a KG is defined at a Directory node, `urn:kg:<slug>`; a slug is never given again) and `domain_routes`
    (the ontologies a KG takes). Rows of both are only ever closed in transaction time.
  - **`rdf_graphs.kg_id`**, and one check per tier: an EDITION graph has a card and no KG; a SHELF graph has neither; a DOMAIN graph has a
    KG, with a card (a slice of that Edition) or without one (reference data). Tier 2's mention slices (`urn:kg:mentions/<cardId>`) are
    DOMAIN graphs of no KG, always with a card. A DOMAIN graph's KG, card and place are derived in the database from its IRI, never taken
    from the writer: a slice is placed at its Edition's Volume, reference data at the KG's node. A DOMAIN graph that names no KG is refused,
    so `suci-admin graph load` into `urn:kg:<slug>` now needs that KG to exist.
  - **Maker-checker, generalised:** `admin_changes` gains `scope_path`, `subject_principal`, `summary`, `diff`, `basis_sha256`,
    `expires_at` (7 days), `decision_note` and `failure`, and the states `WITHDRAWN` and `FAILED`. A trigger keeps what was proposed
    unchanged, allows one decision and only forward moves, never approves an expired change, and refuses deletion. The approver may not be
    the change's subject. `ChangeHandler` (suci-core) is what each kind implements.
  - **Dock:** the saga is now commit, resolve, extract, extract2, validate, graph, route, publish. `extract2` (Tier 2) and `route` (Domain KG
    slices) record that they were skipped until they are built. `extractions.kind` gains `ENTITY`.
  - **Graph SPI:** `GraphScope.Rule.Subtrees` gains `tiers` (EDITION and DOMAIN unless named) and `kgs`; both only narrow, and an empty one is
    refused as `UNSCOPED`. `ScopeRewriter` (suci-query) is declared. `GraphStores` (`writer()`, `reader()`, `capabilities()`) replaces the
    Dock's own graph store, for every reader and writer of the graph.
  - **`suci-ml-client`:** gRPC stubs generated from suci-ml's `ml.proto` (from the suci-ml checkout beside the server, else the copy in the
    module), with gRPC 1.79.0 and protoc of the protobuf-java release the server already uses (4.36.2).
  - Permission `graph.manage` (admin role). The console's `/graph` and `/admin/approvals` are planned for S9.
- **PostgreSQL graph provider** (Sprint 8):
  - **Queries:** SPARQL is parsed once into Sūci's algebra and compiled to one SQL statement. The reader's scope is applied to every pattern: allowed and denied subtrees, the Edition each reader sees, and statements as known at a given time.
  - **Writes** happen in the catalogue's own transaction, with term ids computed in Java and collisions handled. Each change is recorded in the graph outbox.
  - **Checks:** results match Jena on 134 cases, and a random-scope property test finds no leak.
  - **Errors:** a failed graph query answers with a fixed sentence and an id. PostgreSQL's message, which can quote SQL or hidden values, goes only to the server log under that id.
  - **Catalogue changed underneath Sūci:** an Edition graph whose card was removed no longer blocks the card that later takes its Edition number. The old graph is kept as evidence, renamed `#orphaned-<id>` and dropped.
  - **Bulk loader:** graph IRIs are now terms. Blank nodes are scoped per graph, as the writer scopes them, and per file. Loading into an Edition graph is refused.
- **Leakage suite v2:** adds probes for held Editions (REST and MCP), Hold Shelf lists, counts, reports and actions, the SCIM key outside SCIM and every other caller at SCIM's door, a SCIM-made leaver's token, key and session, and the graph store read with each actor's Library Card scope. 3,395 probes, 0 findings; the control detects a leak of every new kind.
- **Bulk graph loader and outbox relay** (Sprint 8):
  - **Loading:** `suci-admin graph load FILE.nq [--rebuild]` streams N-Quads with RIOT. It hashes terms in parallel with `TermIds`, writes binary COPY by hand into UNLOGGED staging, and remaps id collisions through `rdf_term_collision_seq`.
  - **Rebuild mode** works on an empty store only. It drops the quad indexes, then rebuilds them per partition in parallel, exactly as declared. Duplicate quads are removed, and a failure restores the store.
  - **Incremental mode** loads into a live store.
  - **`GraphOutboxRelay`** feeds a graph store outside PostgreSQL. It holds the `graph-writer` lease and reads only below the snapshot's xmin, in contiguous positions. It waits out gaps left by transactions still in flight and passes those left by rollbacks. Each apply carries the fencing token, and positions advance only while the token is current. It does nothing when the graph lives in PostgreSQL.
- **SHACL gate and Hold Shelf** (Sprint 8):
  - **The Dock** now runs commit, resolve, extract, validate, graph, publish.
  - **resolve** records the ontology bindings in force at the Edition's `committed_at`.
  - **validate** builds the Edition's data graph from its front matter, deterministic with `graphSha256`. It checks that graph against each bound ontology's SHACL Core shapes, together with the ontology's subclass closure, and writes a canonical report with its SHA-256.
  - **On failure** the Edition goes on the Hold Shelf. Its acquisition is `HELD`, the Edition is `QUARANTINED`, and readers stay on the previous Edition.
  - **graph** writes the Edition graph and its PROV-O, with no wall-clock time, in the step's own transaction.
  - **Hold Shelf API** (`/api/v1/holdshelf`): list, read, revalidate, release and withdraw. Release needs a reason of at least 10 characters and may not be done by the person who uploaded the Edition.
  - **Ontologies** whose shapes use `sh:sparql` or `sh:js` are refused.
  - **Shredding** an Edition drops its graph, erases its outbox bodies and empties its hold report.
  - The unused `current_editions` view is removed (schema 0.17.1).
- **SCIM 2.0** (Sprint 8) at `/api/v1/scim/v2`:
  - **Endpoints:** ServiceProviderConfig, ResourceTypes, Schemas, Users and Groups, with GET, POST, PUT, PATCH and DELETE.
  - **Requests:** `eq` filters joined by `and`; paging; Entra's `"False"`; `application/scim+json` errors.
  - **Who may call it:** only a SERVICE principal's access key holding `scim.provision`. The token filter refuses that key everywhere else and refuses every other caller here. SCIM sees only the accounts it created.
  - **No rights from SCIM:** it changes people, groups and membership only. Joining a group that holds a PLATFORM role waits for a second person (`change.approve`).
  - **Leaver** (`active=false` or DELETE), in one transaction:
    - sessions ended and keys revoked;
    - memberships, roles and ACL lines closed bitemporally;
    - sponsored agents suspended;
    - caches bumped.
    Past access stays answerable as of earlier dates. DELETE is soft, and reactivating restores nothing.
  - **Set-up:** `suci-admin scim provisioner create|key|key revoke`. A second person approves the provisioner's role before any key is issued.
- **Sprint 8 gate fixes** (schema 0.17.2):
  - **Outbox relay:** a gap is waited out with a barrier taken for that gap only, so a barrier left from an earlier gap can no longer pass a later gap whose transaction is still running. A row that cannot be decoded is never passed over: the relay applies what comes before it, holds there, raises one `ALERT` in the log (with its position) after 3 attempts, and keeps its normal cadence instead of failing every tick.
  - **Graph writer:** an empty statement change, or one spanning several graphs, is refused. A quad change's graph is read from its quads, not from the outbox row.
  - **Graph queries:** a stored literal that looks like a number or a date-time but is not one (2024-02-30, year 0000, 1e999) is a SPARQL error (the row is dropped), never a failed query. This holds even when the literal sits in a graph the reader cannot see. The casts are `suci_try_float8/float4/numeric/timestamptz` in the schema, built on `pg_input_is_valid`, and the date-time pattern is tighter.
  - **Named graphs:** naming a graph in a `Graphs` scope no longer gets round publication. An Edition graph, or any graph tied to a card, is read only while that card is the reader's Edition.
  - **Time limits:** after a query stops at its time limit, the answer is decoded in a transaction that is read only again.
  - **Four eyes:** an agent and its sponsor count as one person. `principals.sponsor` is set to the agent's maker when the agent is made, and the schema's `same_person()` also treats an agent's key issuer as its person.
    - The person who acquired an Edition, or their agent, may not release it from the Hold Shelf.
    - A joiner's agent may not approve the joiner's held SCIM membership.
  - **SCIM leaver:** suspends the agents they sponsor. For agents made before 0.17.2, it falls back to the agents holding a key the leaver issued. In the same transaction, every change still waiting for a second person that the leaver proposed or would have received is `WITHDRAWN` (a new `admin_changes` state, with `decision_note` "the person left"). People made before SCIM was connected are not reachable by SCIM in Sprint 8 (`docs/LIMITS.md`).
  - **SCIM set-up:** the provisioner's principal and its role proposal are made in one transaction, and every refusal is audited `DENIED`. Revoking a key reaches only the keys of a provisioner.
  - **Hold Shelf:**
    - Releasing an Edition records the resolution and queues its graph. The Dock's publish step then writes `RELEASED`, naming the curator, strictly after the quarantine. So readers never see an Edition before its graph is written.
    - A hold's note may be written only by the update that resolves the hold. Its report may be emptied only once the Edition has a `SHREDDED` event.
    - Reading a hold, whose report quotes held content, is audited `ALLOWED`.
  - **Crypto-shredding:** now also deletes everything extracted from the Edition's text, in the same transaction: extractions (front matter, tables, identifiers, amounts), facts, chunks and their vectors. Before, these stayed in plaintext.
- **Readers see an Edition only once it is published** (Sprint 8 foundation; schema 0.17.0; contract suchi-docs/design/S8_Contract.md).
  Until now every committed Edition was shown to readers at once, while the Dock was still extracting it. Now `reader_edition()` shows
  the newest Edition that has a `PUBLISHED` event (the Dock's last step) or a `RELEASED` one (a curator, from the Hold Shelf) at or before
  `known_at`, and no quarantine since (unless released after it) and no shredding. So an upload appears to readers when the Dock finishes
  with it, a few seconds later; an Edition the coming SHACL gate holds (@3) leaves readers on @2; a published Edition that is quarantined
  or shredded gives way to the one before; and the Time Machine answers the same way as of any earlier moment. Curators still see every
  Edition, as before. Tests that read just after an upload now wait for its acquisition to be DONE.
  Also in 0.17.0, for the rest of Sprint 8: `hold_shelf` (one open hold per card; a trigger lets only the resolution and the note be
  filled in, once, and shredding empty the report; never deleted), acquisition state `HELD`; `rdf_terms.term_id` computed from the term
  (`TermIds` in suci-graph-spi: the first 63 bits of SHA-256 over the canonical term; `term_hash` stays the authority, a colliding term
  takes an id from the negative `rdf_term_collision_seq`); `graph_outbox.tx_id` (the writing transaction, so the relay never skips a
  late-committing lower position); an index on `rdf_graphs(card_id)`; SCIM columns on `principals` (`user_name`, unique ignoring case,
  `email`, `scim_version`, `provisioned_by`); permissions `holdshelf.review` and `holdshelf.release` on curator (not `hold.*`, which
  is legal holds) and `scim.provision`, held only by the new `provisioner` role, which the database lets only a SERVICE principal hold,
  and then no other role (system-admin does not carry it). Graph SPI: `GraphScope.Rule` (`Graphs` or `Subtrees`; a null or empty scope
  is refused as `UNSCOPED`), `TransactionalGraphWriter`. `jena-shacl` at Jena's version (6.4.0), with jena-arq's exclusions; no other
  dependency moved.
- **R1 scale run** (Sprint 6): 547,226 Editions through the API and the Dock on one node, 0 failed or duplicated, sample verified,
  lake audit INTACT (figures in `docs/LIMITS.md`). The owner stopped it at 55% of the planned million.
- **Editions read from their own file**: opening an Edition reads the one data file its card records, after checking its size and
  SHA-256 against the card; a scan of the table at the Edition's version read the footer of every file the table held, so the Dock
  slowed as a Library grew (4 Editions/s after 20,000; now 171/s). Cards without recorded files are still read by a scan. A lake that
  cannot be read just now (`LakeUnreadable`) is no longer an integrity failure: the Dock tries again and verification answers 503,
  where twelve Editions were failed for good on a transient `EOFException`. The lake's libraries log at WARN: their per-read INFO lines
  made a 250 MB log in 40,000 Editions.
- **Group commit to the lake**: Editions arriving together for one Library share one lake commit (the first in line commits at once
  with whatever is waiting; up to 200 Editions or 64 MiB), each with its own version, signature, card and savepoint, so one that fails
  fails alone. New Delta tables checkpoint every 100 commits, not 10. Before, every Edition was its own commit and Delta wrote a
  checkpoint listing every file each 10 commits: at a million Editions about a terabyte of checkpoints, and 41 Editions/s with 15
  cores busy. A shared data file is protected for the longest retention any of its Editions needs.
- **No files in /tmp**: `bin/suci-server` starts a node with its own temp folder (`SUCI_TEMP_DIR`, else `<SUCI_HOME>/tmp`), as does
  the container; Tomcat's base and document root go there even without it; tests keep temporary files in `target/` and the server
  test removes its home (a build left a lake in /tmp each run).
- **As-of replay of access, proved** (R1 gate): `AsOfReplayTest` writes a random history of about 120 changes (roles, ALLOW and DENY
  lines, nested group memberships, back-dated and future-dated ends and corrections) and checks some 80,000 answers, at every
  boundary and between, against a model that replays only what was recorded by the "known at" moment. 0 wrong over five seeds;
  16 to 20% of the answers depend on when they were known, so an engine that ignored it would fail. A failure prints its seed
  (`-Dsuci.replay.seed=…` replays it).
- **Limits documented** (`docs/LIMITS.md`): every limit with its value, whether it can be changed, and why; where there is none, that is
  said. On the way: browsing follows nested groups as access control does (it stopped at one level); `/api/v1/stacks` gives
  `maxUploadBytes` on Volumes you may write, so the console states the server's limit rather than its own; the upload form no longer
  tells a writer the next version number (it gave away a scheduled Edition).
- **Leakage suite v1** (Sprint 6; F-SEC-12): `suci-eval` probes every REST and MCP surface as thirteen people and agents (readers,
  curators, a writer, an admin, a group member, a DENY, an ended role, a deactivated user, a revoked agent, an auditor, nobody) against
  a Library whose every name and Edition carries a unique token; it counts content, existence, count, access and error disclosures and
  misses, and a control run proves it sees a leak when there is one. It runs in `mvnw install` (`SuciServerTest`, report in
  `suci-app/target/leakage-report.md`). Its first run found, now fixed: a READ DENY was ignored by content reads and by browsing; a
  deactivated person's token kept working until it expired; child counts and a reader's Edition count and latest version counted
  what they could not see; a reader could verify superseded and scheduled Editions; a NUL in a Call Number gave a 500 (names now
  refuse control and direction characters). 2,833 probes, 0 findings.
- **Failover you can kill a node in** (Sprint 6, cluster thread; schema 0.15.0): an Idempotency-Key's claim belongs to its node and is
  taken over once that node is gone; uploads keep their key in the acquisition (`UNIQUE (acquired_by, idem_key)`), so a retry after a
  crash returns the Edition already made; Dock work of a dead node is taken back at once; LOCAL master keys carry a fingerprint on
  their ring, and a node without the same key is not ready (it made its own before: an Edition another node wrote could not be opened);
  `suci.node.address` follows `server.port`; `/api/v1/stacks` says what each node may hold (`mayHold`).
- **People, agent keys and `suci-admin`** (Sprint 5, F-ADM; schema 0.14.0): `/api/v1/admin/people` (find, add, deactivate and
  reactivate, group membership, scoped to the installation or one Library); access keys in `access_keys` (an agent's Library Card,
  or a person's own CLI key; hashed, always expiring, revocable, dead with a deactivated principal, audited); and `suci-admin`, a
  CLI over the REST API (`bin/suci-admin`) with idempotent, retried writes.
- **Safe retries and read-your-writes** (Sprint 5, cluster thread): `Idempotency-Key` on every API write (kept per principal for a
  day in `idempotency_keys`; replayed answers, 422 for a reused key, 409 while in flight; eight racing retries make one Edition), and
  `Suci-Catalog-Position` / `Suci-Min-Position` (the database's WAL position) so reads can wait for a person's own writes.
- **The Stacks API** (Sprint 5: F-API-01; schema 0.13.0): browse (a person sees only branches where they hold a role, at, above or below),
  create, move (within a Library; roles reissued at the new place and the old rows closed in transaction time; key rings and index
  paths follow; `node_moves` keeps each move) and rename. Edition names are never reused, and a move never loosens encryption or write
  protection over published Editions.
- **MCP server for agents** (Sprint 5: F-MCP-01, skeleton): `/api/v1/mcp` on the official MCP Java SDK (2.2.1, stateless Streamable
  HTTP: any node answers), behind the same token filter as the API. Tools `search_catalog` (Volume names and Tier 1 extracts, the
  Edition in effect only) and `get_edition` (every integrity check before serving; text, extracts and citation facts). The agent's Library
  Card decides what exists for it; every call is audited under its own name. Tested with the SDK's own client.
- **Write protection of the lake** (Sprint 5: F-LAKE-03; schema 0.12.0): Object Lock in compliance mode per Wing (an Edition's data and
  commit files locked until its signed retain-until date; tested against MinIO, where even the store's root cannot delete them), or the
  audit trail: catalogue cards hash-chained per Library by the database, lake files' SHA-256 recorded, files read-only on a folder. The
  strictest requirement on the path applies, is never loosened over Editions, and the catalogue refuses an Edition below it. The lake
  audit (`/api/v1/lake/audit`) recomputes the chain outside the database, re-hashes every file, checks the locks, and returns a signed
  head that later shows a cut tail or a fork. S3 settings `suci.lake.s3.*`.
- **The Receiving Dock** (Sprint 4: F-DOCK-01, F-EXT-01; schema 0.11.0): every Edition arrives as an acquisition and runs the saga
  (authorize, resolve, commit, extract, validate, graph, index, publish). Authorize and commit happen on arrival, in the card's
  transaction with the acquisition and its first queued step; extract and publish are shared work (`work_queue`, `FOR UPDATE SKIP
  LOCKED`) that any node takes, recorded once in `saga_steps` with their results; a claim left by a stopped node is taken over, and the
  stopped node can no longer finish it. Steps not built yet are reported as planned with their sprint. Progress is stored
  (`progress_events`) and served as JSON or Server-Sent Events, resumable with `Last-Event-ID` on any node. `/api/v1/acquisitions`,
  `/api/v1/acquisitions/{id}`, `/{id}/events`, `/api/v1/editions/{card}/extracts`. Tested with 30 acquisitions across the cluster kit:
  all done, the steps spread over the three nodes.
- **Tier 1 extraction** (`suci-dock`): front matter, Markdown tables, identifiers kept only when their check digits hold (LEI, ISIN, IBAN;
  BIC where named; control ids), dictionary terms by Aho-Corasick (built-in banking dictionary plus `suci.dock.terms-file`) and money
  amounts; bit-identical on re-run; about 34,000 pages a second on 24 cores.
- The sitemap marks each page not built yet with the sprint that builds it (`planned:`); the shell model carries it (`planned` on menu
  items and tiles), so the console never links to a page that fails.
- **Editions in Sūci Lake, signed and sealed** (Sprint 3: F-LAKE-01/02, F-TRU-01, F-PRIV-01; schema 0.10.0): `POST /api/v1/editions`
  publishes the next Edition of a Volume, `GET /api/v1/editions`, `/{card}/content` and `/{card}/verify` list, serve and check them.
  Each Edition is hashed (SHA-256), sealed with its own AES-256-GCM data key (or its data subject's key for personal data) wrapped by the
  key ring's master key, signed with **ML-DSA-65 and Ed25519 together** (JDK only; each node has its own key, the public halves in
  `signing_keys`, so any node verifies any other's), and appended to its Library's `suci_editions` table (Delta or Iceberg, through the
  lake's own loader) at a version its card records. Content is served only after every check passes again; tampering with a card, its
  manifest or the lake is refused, never served; a crypto-shredded Edition is `410 Gone` and still verifiable without its key.
- **Lake commit coordinator on PostgreSQL**: one writer per Library in the whole cluster (an advisory lock around numbering, the lake
  commit and the card), and one waiter per Library per node, so a burst of uploads cannot take every database connection. Tested with 30
  Editions published at once across the three nodes of the cluster kit: versions 1–30 each once, all verified and opened on every node.
- Development keys (`suci.keys.dir`): the LOCAL master key of the `dev-local` ring created on first start, and each node's signing key.
  `KMS`/`HSM` rings are refused by name until their adapters arrive; production warns about LOCAL keys. `suci.keys.*` cannot be changed by
  an Admin override row. The image keeps keys in `/var/lib/suci/keys` (`SUCI_KEYS_DIR`).
- **Sign-in with Microsoft Entra ID or any OpenID Connect provider** (F-SEC-01; schema 0.9.0, `suci.auth.oidc.*`, docs/CONFIGURATION.md):
  authorization code flow with PKCE, the state, nonce and verifier kept in `oidc_logins` (single use, any node finishes it). The server
  checks the ID token with the JDK alone: RS256/384/512 against the provider's published keys (refetched on a new key id, at most once a
  minute), issuer, audience, expiry, nonce, and multi-factor sign-in (`amr`; the production profile refuses `require-mfa=false` and a
  non-https issuer). People are found by `principals.external_id` (unique); unknown people are refused unless `create-unknown`. The
  group claim keeps claim-given memberships in step, with history. `GET /api/v1/auth/methods`, `POST /api/v1/auth/oidc/start`,
  `POST /api/v1/auth/oidc/finish` (the console's service identity only). Tested against a provider that really signs (`FakeIdp`).
- **The development administrator is `suci-dev-admin` / `suci-dev-admin123`** (renamed from `suchi-`).
- Example settings files: `config/settings.examples/{base,dev,secrets}.ini`.
- The compiler keeps parameter names (`-parameters`), as Spring Boot's own parent does.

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
