<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE. -->
# Sizing

How much machine Sūci needs. The figures come from the benchmarks recorded in [LIMITS.md](LIMITS.md). **No bank may be given a sizing promise from Release 2 or Release 3:** no bench has run for either.

- Search time (fused p95) is not measured in Release 2: deferred to the performance run after R3. The 200 ms target is a target.
- Late lanes and query-embedding time: deferred to the performance run after R3.
- As-of search under 3 s and its document cap: deferred. The cap stays at its default of 2,000 documents and is not a measured figure; a search that runs out of time is refused.
- Recall of the index route is shown on the exam corpus only (recall@10 ≥ 0.9 at `ef_search` 200); at 10k, 1M and 10M passages it is deferred, and `ef_search` stays at its default.
- The timing judgement of the search routes on two copied worlds at 10k passages: deferred to the quiet leakage run before the pilot (S18).

## Memory for search

**About 30 GB of RAM per 10M passages for the search tables and indexes, beyond PostgreSQL's own.**

- This memory is for the search tables and indexes: the Library's `chunk_index` partition with its words (`lex`) and their TOAST, the HNSW index, `chunk_bits` and the document keys. It is what a search reads.
- "Beyond PostgreSQL's own" means on top of `shared_buffers`, connections, upkeep memory (`maintenance_work_mem`), the operating system and the Sūci server's heap.
- Search meets 200 ms p95 for a reader of every Library, and for carved scopes up to about 30,000 passages, when these fit in memory: a stated limit from the S11/S12 analysis, not a measurement.
- **This figure is derived, not measured hot:** it is the sum of the search tables' and indexes' sizes at 10M passages. No run has yet had them all in memory, so 200 ms p95 at 10M is not shown.
- At 10M passages on a 61 GB test machine (about 33 GB left for the page cache, shared with other jobs), cold reads took 75 to 90% of search time. Fused p95 was 0.7 to 1.1 s for one Stack and for the reader of every Library; 6 to 10 s for a carved scope of 360,000 passages (an agent's), its words lane late in every search; and 3.9 s as of a past instant over 80 documents, with 480 documents and more past the 10 s timeout. The same statements run again from memory took a fraction of that (one Stack's words: 38 ms instead of 276 ms).
- **The keyword GIN index (S12) is larger and costs more to write than the S11 figures above show.** It is `GIN (lang_group, lex_terms, scope_keys)`: each passage adds its four scope keys to the index besides its terms, and the row holds its terms without positions (`lex_terms`, about 1.6 KB a passage, estimate) and the keys (`scope_keys`, about 90 bytes). It has no pending list (`fastupdate = off`, so a scan never reads lately written hidden rows), so every passage written updates the index at once: indexing and publishing cost more than with a pending list. The performance run after R3 records the index's size (`ginGb`) and build time (`ginLexMs`); these figures are to be restated from it.
- The full database at 10M passages is about 67 GB. The passage text (`catalog_chunks`, about 27 GB) and the vectors kept for re-indexing (`chunk_vectors`, about 9 GB) are read for snippets and as-of searches, not for every search, so they do not have to fit.

| Passages | RAM for search, beyond PostgreSQL's own |
|---|---|
| 1M | about 3 GB |
| 3M | about 9 GB |
| 10M | about 30 GB |

## The bundled language model (S13)

- **Memory:** about 3.5 GB while it runs (estimate), on top of everything above; it is started only on a Tier 3 call and stopped after 30 idle minutes. The server refuses to start it below 8 GB of total memory or about 4.2 GB available.
- **Threads:** the child takes half the cores, 2 to 12 (`suci.llm.bundled.threads`), beside in-server embedding's quarter of the cores for passages and 2 for questions. On a machine of 8 cores or fewer the three add up to more than the machine: lower `suci.llm.bundled.threads` or `suci.search.embed.passage-threads`.
- **Disk:** 2.5 GB for the joined model under `<suci.home>/cache/models` and about 15 MB for the unpacked runtime, besides the 2.5 GB of pieces in the models folder.

## Disk

- About 7 GB of database per 1M passages (67 GB at 10M), plus room for upkeep: building an HNSW index or a `CLUSTER` needs about the size of the table again.
