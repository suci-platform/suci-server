<!-- Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server (copied from Sūci ML's card). Proprietary: see LICENSE. -->
# Model card: multilingual-e5-small (passage and query embeddings)

| | |
|---|---|
| Source | https://huggingface.co/intfloat/multilingual-e5-small (intfloat, "Multilingual E5 Text Embeddings: A Technical Report", arXiv 2402.05672) |
| Revision | `614241f622f53c4eeff9890bdc4f31cfecc418b3` |
| Licence | **MIT** (model card metadata: `license: mit`, read 2026-12-21) |
| Architecture | BERT encoder, 12 layers, hidden size 384, XLM-RoBERTa tokenizer; output 384 dimensions; at most 512 tokens |
| Format used | ONNX, FP32, as the publisher ships it (`onnx/model.onnx`), fetched with `tools/fetch_model.py`; the PyTorch weights are never downloaded |
| SHA-256 | `model.onnx` ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665; `tokenizer.json` 0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39; `config.json` bbb7c133...a6b6 (full values in `models/models.lock`, which is authoritative) |
| Stored | in git, in this folder (Sūci Server S11): `model.onnx` cut into `model.onnx.part-01` … `part-10` (each at most 49,000,000 bytes), every file's and piece's size and SHA-256 in `pieces.json`; the server joins and verifies them into `<suci.home>/cache/models/` before it loads the model. The ML worker keeps its own copy under its `--models-dir` |

## Intended use
Finding passages of bank documents by meaning, across languages. Passages are embedded with the prefix `passage: ` and questions with `query: `, both added by
the worker; the last hidden states are averaged over the tokens and scaled to unit length, as the publisher's card describes.

## Known limits
- Similarities are only good for ranking. They sit in a narrow, high band: in our check, a sentence and its translation scored 0.90 to 0.93 and unrelated
  sentences 0.73 to 0.87 (EN, FR, DE). Unrelated sentences in one language score higher than unrelated sentences in two.
- At most 512 tokens are read; the rest of a longer passage is not in its vector.
- Our pooling was checked by those similarities, not against the publisher's Python package.
- Vectors depend on the model file, the runtime and the CPU's vector instructions, so they are outside the bit-identical claim.
- A vector reveals something of its text and is protected as the text is.
- Not evaluated for bias or on banking documents. Part of the model-risk file (OSFI E-23, SR 11-7).

## Owner approval

Approved by the owner as the embedding model for Release 1 (Sprint 11 contract, owner decision 1; recorded here 2026-12-21; licence MIT, revision 614241f622f53c4eeff9890bdc4f31cfecc418b3; model.onnx SHA-256 as in models.lock).
