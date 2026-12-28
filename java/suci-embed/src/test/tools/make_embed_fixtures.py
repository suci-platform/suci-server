# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
"""Writes the parity fixtures of the in-server embedder (S11 design §4) from the ML worker's own engine, once, on the certified machine.

    TMPDIR=~/suci-bench-scratch/tmp PYTHONPATH=<suci-ml>/src <python with suci-ml's lock> make_embed_fixtures.py \
        <model folder with model.onnx> <suci-testdata> <output folder>

Writes e5-parity.json (60 texts, EN/FR/DE, with the worker's token ids and 16-bit vectors) and e5-ids.json.gz (5,000 lines across scripts,
token ids only). The Java tests read them; they never need Python.
"""
from __future__ import annotations

import gzip
import hashlib
import json
import random
import sys
from pathlib import Path

from suci_ml import embed_engine
from suci_ml.embed_engine import EmbedEngine

LONG = ("The bank's market risk limits framework sets value-at-risk, stressed value-at-risk and sensitivity limits for every trading desk, "
        "and each limit has an owner who must approve any temporary excess before the end of the business day. ")

TEXTS = [
    # English: twenty, one of them a query
    ("en-q", "QUERY", "who approves a temporary excess of a trading desk limit?"),
    ("en-1", "PASSAGE", "OK"),
    ("en-2", "PASSAGE", "Temporary excesses of a desk limit are approved by the head of market risk before the end of the business day."),
    ("en-3", "PASSAGE", "The counterparty credit policy requires collateral for every exposure above the threshold agreed in the CSA."),
    ("en-4", "PASSAGE", "Liquidity coverage ratio: high-quality liquid assets divided by net cash outflows over thirty days."),
    ("en-5", "PASSAGE", "Board minutes, February 2027: the risk appetite statement was approved without amendment."),
    ("en-6", "PASSAGE", "Model risk standard\nEvery model in the inventory is validated before first use and at least once a year."),
    ("en-7", "PASSAGE", "The issues and exceptions register lists open findings, their owners and the dates by which they must be closed."),
    ("en-8", "PASSAGE", "FX desk limits: EUR/USD net open position ≤ USD 50m; GBP/USD ≤ USD 20m."),
    ("en-9", "PASSAGE", "Operational losses above CAD 250,000 are reported to the regulator within five business days."),
    ("en-10", "PASSAGE", "A customer's personal data is kept for seven years after the account is closed, then deleted."),
    ("en-11", "PASSAGE", "  Leading and trailing   spaces,\ttabs and\r\nline breaks   are part of this passage.  "),
    ("en-12", "PASSAGE", "Daily VaR monitoring compares the 99% one-day VaR with the limit and escalates a breach to the CRO."),
    ("en-13", "PASSAGE", "Interest rate risk in the banking book (IRRBB) is measured as the change in economic value of equity."),
    ("en-14", "PASSAGE", "The treasury limits handbook defines the funding concentration limit per counterparty and per currency."),
    ("en-15", "PASSAGE", "Anti-money-laundering controls: transactions over USD 10,000 are screened against sanctions lists."),
    ("en-16", "PASSAGE", "Section 4.2 — Escalation: the rates desk informs the CRO's office of any limit breach within one hour."),
    ("en-17", "PASSAGE", "Stress testing scenarios include a 300 basis point parallel shift and a 40% fall in equity prices."),
    ("en-18", "PASSAGE", "The control register maps each obligation to the controls that meet it and the evidence they produce."),
    ("en-19", "PASSAGE", LONG * 14),
    # French: twenty, one of them a query
    ("fr-q", "QUERY", "qui approuve un dépassement temporaire de la limite d'un desk de négociation ?"),
    ("fr-1", "PASSAGE", "Le dépassement temporaire d'une limite de desk est approuvé par le responsable des risques de marché avant la fin de la journée."),
    ("fr-2", "PASSAGE", "La politique de risque de contrepartie exige une garantie pour toute exposition au-delà du seuil convenu."),
    ("fr-3", "PASSAGE", "Ratio de liquidité à court terme : actifs liquides de haute qualité divisés par les sorties nettes sur trente jours."),
    ("fr-4", "PASSAGE", "Procès-verbal du conseil, février 2027 : la déclaration d'appétit pour le risque a été approuvée sans modification."),
    ("fr-5", "PASSAGE", "ﬁnancement, ﬂux et eﬀet : Ｂａｎｑｕｅ ＡＢＣ１２３, cafe\u0301, e\u0301te\u0301, Ångström, œuvre, Æsop, ½ ㎏ ™ ①."),
    ("fr-6", "PASSAGE", "Chaque modèle de l'inventaire est validé avant sa première utilisation et au moins une fois par an."),
    ("fr-7", "PASSAGE", "Les pertes opérationnelles supérieures à 250 000 € sont déclarées au régulateur dans les cinq jours ouvrables."),
    ("fr-8", "PASSAGE", "Les données personnelles d'un client sont conservées sept ans après la clôture du compte, puis supprimées."),
    ("fr-9", "PASSAGE", "« Article 12 » — Le comité des risques se réunit chaque trimestre ; ses décisions sont consignées."),
    ("fr-10", "PASSAGE", "Le risque de taux d'intérêt du portefeuille bancaire est mesuré par la variation de la valeur économique des fonds propres."),
    ("fr-11", "PASSAGE", "Où est-il ? Là-bas, près de l'hôpital, à côté du maïs et de Noël."),
    ("fr-12", "PASSAGE", "Les scénarios de crise comprennent une hausse parallèle de 300 points de base des taux."),
    ("fr-13", "PASSAGE", "Le registre des contrôles relie chaque obligation aux contrôles qui la satisfont."),
    ("fr-14", "PASSAGE", "Lutte contre le blanchiment : les virements de plus de 10 000 € sont filtrés contre les listes de sanctions."),
    ("fr-15", "PASSAGE", "Le manuel des limites de trésorerie définit la limite de concentration du financement par contrepartie."),
    ("fr-16", "PASSAGE", "Le VaR quotidien à 99 % est comparé à la limite ; un dépassement est remonté au directeur des risques."),
    ("fr-17", "PASSAGE", "Garde-fous : aucune exception n'est accordée sans l'accord écrit du responsable de la conformité."),
    ("fr-18", "PASSAGE", "Ça"),
    ("fr-19", "PASSAGE", "L'audit interne examine chaque année l'efficacité du dispositif de gestion des risques."),
    # German: twenty, one of them a query
    ("de-q", "QUERY", "wer genehmigt eine vorübergehende Überschreitung eines Handelslimits?"),
    ("de-1", "PASSAGE", "Eine vorübergehende Überschreitung eines Desk-Limits wird vom Leiter Marktrisiko vor Geschäftsschluss genehmigt."),
    ("de-2", "PASSAGE", "Die Kontrahentenrisikorichtlinie verlangt Sicherheiten für jedes Exposure oberhalb des vereinbarten Schwellenwerts."),
    ("de-3", "PASSAGE", "Liquiditätsdeckungsquote: hochwertige liquide Aktiva geteilt durch Nettomittelabflüsse über dreißig Tage."),
    ("de-4", "PASSAGE", "Protokoll der Vorstandssitzung, Februar 2027: Die Risikoappetiterklärung wurde ohne Änderung genehmigt."),
    ("de-5", "PASSAGE", "Jedes Modell im Inventar wird vor dem ersten Einsatz und mindestens einmal jährlich validiert."),
    ("de-6", "PASSAGE", "Operationelle Verluste über 250.000 € werden der Aufsicht innerhalb von fünf Geschäftstagen gemeldet."),
    ("de-7", "PASSAGE", "Personenbezogene Daten eines Kunden werden sieben Jahre nach Kontoschließung aufbewahrt und dann gelöscht."),
    ("de-8", "PASSAGE", "Straße, Größe, Maßnahme, Fußgängerübergänge und Donaudampfschifffahrtsgesellschaftskapitän."),
    ("de-9", "PASSAGE", "Das Zinsänderungsrisiko im Anlagebuch wird als Veränderung des wirtschaftlichen Werts des Eigenkapitals gemessen."),
    ("de-10", "PASSAGE", "Stresstests umfassen eine Parallelverschiebung der Zinskurve um 300 Basispunkte."),
    ("de-11", "PASSAGE", "ja"),
    ("de-12", "PASSAGE", "Das Kontrollregister ordnet jeder Pflicht die Kontrollen zu, die sie erfüllen."),
    ("de-13", "PASSAGE", "Geldwäscheprävention: Überweisungen über 10.000 € werden gegen Sanktionslisten geprüft."),
    ("de-14", "PASSAGE", "„Abschnitt 4.2“ – Eskalation: Der Zinshandel informiert das Büro des CRO innerhalb einer Stunde."),
    ("de-15", "PASSAGE", "Der tägliche VaR (99 %, ein Tag) wird mit dem Limit verglichen; eine Überschreitung wird eskaliert."),
    ("de-16", "PASSAGE", "Das Treasury-Limit-Handbuch definiert das Konzentrationslimit der Refinanzierung je Kontrahent und Währung."),
    ("de-17", "PASSAGE", "Die interne Revision prüft jährlich die Wirksamkeit des Risikomanagementsystems."),
    ("de-18", "PASSAGE", "Ausnahmen werden nur mit schriftlicher Zustimmung der Compliance-Funktion gewährt."),
    ("de-19", "PASSAGE", "Kündigungsfrist: drei Monate zum Quartalsende; Änderungen bedürfen der Schriftform."),
]

# Scripts for the second fixture: ranges of code points that the vocabulary covers, plus marks, symbols and spaces that the normaliser changes
BLOCKS = {
    "latin-ext": [(0x00C0, 0x024F)], "greek": [(0x0391, 0x03C9)], "cyrillic": [(0x0410, 0x044F)], "armenian": [(0x0531, 0x0587)],
    "hebrew": [(0x05D0, 0x05EA)], "arabic": [(0x0621, 0x064A), (0x0660, 0x0669)], "devanagari": [(0x0905, 0x0939), (0x093E, 0x094D)],
    "bengali": [(0x0985, 0x09B9)], "tamil": [(0x0B85, 0x0BB9)], "thai": [(0x0E01, 0x0E3A)], "georgian": [(0x10D0, 0x10FA)],
    "hangul": [(0xAC00, 0xD7A3)], "kana": [(0x3041, 0x30FF)], "cjk": [(0x4E00, 0x9FFF)], "fullwidth": [(0xFF01, 0xFF5E), (0xFF61, 0xFF9F)],
    "marks": [(0x0300, 0x036F)], "symbols": [(0x2000, 0x206F), (0x2100, 0x218F), (0x2460, 0x24FF), (0x3300, 0x33FF), (0xFB00, 0xFB06)],
    "emoji": [(0x1F300, 0x1F64F)], "controls": [(0x0000, 0x001F), (0x007F, 0x009F)],
}


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def id_lines(testdata: Path, vocab: list[str]) -> list[str]:
    """5,000 lines: every non-empty line of suci-testdata's documents, then lines across scripts, made from pieces of the vocabulary and from
    code points of each script (a fixed seed, so the file is the same each time)."""
    lines = []
    for md in sorted(testdata.rglob("*.md")):
        if ".git" not in md.parts:
            lines += [ln for ln in md.read_text(encoding="utf-8").splitlines() if ln.strip()]
    rnd = random.Random(20261228)
    by_script: dict[str, list[str]] = {name: [] for name in BLOCKS}
    for piece in vocab:
        word = piece.replace("\u2581", "")
        for name, ranges in BLOCKS.items():
            if word and all(any(lo <= ord(ch) <= hi for lo, hi in ranges) for ch in word):
                by_script[name].append(word)
    names = sorted(BLOCKS)
    while len(lines) < 5000:
        name = names[len(lines) % len(names)]
        kind = rnd.random()
        if kind < 0.5 and by_script[name]:
            words = [rnd.choice(by_script[name]) + (rnd.choice(by_script[name]) if rnd.random() < 0.3 else "") for _ in range(rnd.randint(1, 14))]
            line = rnd.choice([" ", " ", "  ", "\t", ", "]).join(words)
        else:
            ranges = BLOCKS[name] + (BLOCKS[rnd.choice(names)] if kind > 0.8 else [])
            chars = []
            for _ in range(rnd.randint(1, 60)):
                lo, hi = rnd.choice(ranges)
                chars.append(chr(rnd.randint(lo, hi)))
                if rnd.random() < 0.15:
                    chars.append(rnd.choice([" ", " ", "  ", "\u3000", "\u00a0", "\n"]))
            line = "".join(chars)
        lines.append(line)
    return lines[:5000]


def main() -> None:
    model_dir, testdata, out = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3])
    engine = EmbedEngine(model_dir, intra_op_threads=1)
    texts = []
    for tid, kind, text in TEXTS:
        prefixed = embed_engine.PREFIXES[kind] + text
        enc = engine.tokenizer.encode(prefixed)
        vector, truncated = engine.embed(prefixed)
        texts.append({"id": tid, "kind": kind, "text": text, "ids": enc.ids, "truncated": truncated,
                      "vector": [float(x) for x in vector]})
    assert len(texts) == 60 and any(t["truncated"] for t in texts)
    facts = {"modelSha256": sha256(model_dir / "model.onnx"), "tokenizerSha256": sha256(model_dir / "tokenizer.json"),
             "onnxruntime": engine.onnxruntime_version, "tokenizers": __import__("tokenizers").__version__, "pooling": embed_engine.POOLING_VERSION,
             "cpuIsa": embed_engine.cpu_isa(), "intraOpThreads": 1, "graphOptimization": "ORT_ENABLE_EXTENDED"}
    (out / "e5-parity.json").write_text(json.dumps({"facts": facts, "texts": texts}, ensure_ascii=False, separators=(",", ":")) + "\n", encoding="utf-8")
    vocab = [p for p, _ in json.loads((model_dir / "tokenizer.json").read_text(encoding="utf-8"))["model"]["vocab"]]
    lines = id_lines(testdata, vocab)
    rows = []
    for line in lines:
        enc = engine.tokenizer.encode(line)
        rows.append({"text": line, "ids": enc.ids, "truncated": bool(enc.overflowing)})
    with gzip.open(out / "e5-ids.json.gz", "wt", encoding="utf-8", compresslevel=9) as f:
        json.dump({"tokenizerSha256": facts["tokenizerSha256"], "tokenizers": facts["tokenizers"], "lines": rows}, f, ensure_ascii=False)
    print(f"wrote {len(texts)} texts and {len(rows)} id lines to {out}")


if __name__ == "__main__":
    main()
