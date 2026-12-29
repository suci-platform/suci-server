<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci. Proprietary: see LICENSE of suci-server; the model itself is MIT (LICENSE here). -->
# Model card: phi-4-mini-instruct Q4_K_M (the bundled language model)

| | |
|---|---|
| Source | https://huggingface.co/microsoft/Phi-4-mini-instruct at revision `cfbefacb99257ffa30c83adab238a50856ac3083` (Microsoft) |
| Licence | **MIT** (`LICENSE` in this folder, copied from the source revision) |
| Architecture | Phi-4-mini, 3.8 billion parameters, decoder only |
| Format used | GGUF, quantised Q4_K_M by us: `convert_hf_to_gguf.py --outtype bf16`, then `llama-quantize Q4_K_M`, llama.cpp v1.2.0 (commit `7b923e60af99239b876f33c192b736623ab573cf`); facts in `PROVENANCE.txt` |
| SHA-256 | `model.gguf` 791720016e014bea62ad5ede224d8fc7dab0ea473051c222ea14af108a55924e (2,493,844,416 bytes); every piece's in `pieces.json` |
| Stored | `model.gguf` cut into `model.gguf.part-01` … `part-51` (each at most 49,000,000 bytes); the server joins and verifies them into `<suci.home>/cache/models/phi-4-mini-instruct-q4km/<sha256>/model.gguf` |
| Runtime | llama.cpp `llama-server` v1.2.0 as a child process of the Sūci server, on 127.0.0.1 only (`runtime/llama-server-v1.2.0/` of this repository) |
| Languages | **en** only (the card's `languages`): Tier 3 on a passage in any other language, or in no stated language, is held before any call |

## Intended use
Tier 3 extraction (quantities and their relations) from English bank documents, through Sūci's gateway: temperature 0, a JSON Schema for the answer,
one request at a time, passages never leave the node. From Sprint 14, the Librarian's local model.

## Exam (S12 Library Exam, `t3-quantities` v1, 180 passages, 60 per language)
| Language | Recall (≥ 0.70) | Relation F1 (≥ 0.50) | Grounding rejects (≤ 0.20) | Passed |
|---|---|---|---|---|
| en | 0.8868 | 0.52 | 0.1215 | yes |
| fr | 0.7757 | 0.1979 | 0.1748 | no |
| de | 0.6486 | 0.3037 | 0.2793 | no |

Rule c of the design note applies: bundled for English only. The run was repeated at temperature 0 with identical answers. Signed reports (kept by the
lead as the card's exam evidence, not in this folder): `phi/report.json` SHA-256 ffcad7f6e9254d1e48cb6e33e09c37d750f61554a9b635cb75812c72a78db17c,
`phi/report.sig.json` eace4dbb378e6cdbcb4001d99d97fc3727295db0045f682499c9b2daae668fb5, `phi-rerun/report.json`
550380571b6a7d3523dd37a91acd5961e32fe1e0645b401fb78b497924eaf867. The exam is sat again through the bundled provider before the card is approved.

## Known limits
- English only, as above. French and German passages get no Tier 3 on this model.
- On CPU it reads about 84 tokens/s and writes about 18 (measured on the build machine, 12 threads): about 8–9 s a passage.
- Memory: about 3.5 GB resident with an 8,192-token context (estimate); the server refuses to start it with less than the model's size × 1.3 + 1 GB free.
- The GGUF is our conversion of the publisher's weights, not a file the publisher shipped; the source hashes are in `PROVENANCE.txt`.
- Not evaluated for bias. Part of the model-risk file (OSFI E-23, SR 11-7).

## Approval
Not yet approved: the card is proposed and approved in the server through `model.card.approve` (maker-checker), with `model_sha256` the joined GGUF's.
