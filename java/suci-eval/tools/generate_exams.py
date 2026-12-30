# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
"""Writes the Library Exam set (S12, section 3) into suci-eval/exams, the same bytes on every run:

- corpus/bank-of-example/...: Bank of Example, copied from suci-testdata (fictional documents);
- corpus/generated/{en,fr,de}/p-NNN/@1.md: short fictional passages in English, French and German, each stating known quantities
  ("At <bank>, the leverage ratio must be at least 3.25%."), with control ids, identifiers, people and organisations in some;
- t1-rules.yaml, t2-entities.yaml (gold spans and labels), t3-quantities.yaml (gold quantities per passage, per language),
  search-scenarios.yaml and leakage-blind.yaml (queries with expected documents), exams.txt and exam-corpus.lock.

The gold comes from what this script wrote, never from what an extractor found, so a score measures the extractor.
    python3 java/suci-eval/tools/generate_exams.py [--testdata ../suci-testdata]
"""
import argparse
import hashlib
import json
import random
import shutil
import string
from pathlib import Path

HERE = Path(__file__).resolve().parent
EXAMS = HERE.parent / "exams"
PER_LANG = 60          # about 8 s a passage on CPU (S11): 180 passages is under an hour per model
DISTRACTORS = 6        # passages per language that state no quantity

# subject: name per language, the words that name it (for the relation), the Tier 1 dictionary terms written in it, and the kind of value
SUBJECTS = [
    dict(id="cet1", unit="pct", en="the Common Equity Tier 1 ratio", fr="le ratio CET1", de="die CET1-Quote",
         keys=["CET1", "Common Equity Tier 1"], terms={"en": ["Common Equity Tier 1"], "fr": ["CET1"], "de": []}),
    dict(id="lcr", unit="pct", en="the liquidity coverage ratio", fr="le ratio de liquidité à court terme (LCR)", de="die Liquiditätsdeckungsquote (LCR)",
         keys=["LCR", "liquidity coverage", "liquidité", "Liquiditätsdeckung"], terms={"en": ["liquidity coverage ratio"], "fr": ["LCR"], "de": ["LCR"]}),
    dict(id="nsfr", unit="pct", en="the NSFR", fr="le ratio NSFR", de="die strukturelle Liquiditätsquote (NSFR)",
         keys=["NSFR", "stable funding", "Liquiditätsquote"], terms={"en": ["NSFR"], "fr": ["NSFR"], "de": ["NSFR"]}),
    dict(id="lev", unit="pct", en="the leverage ratio", fr="le ratio de levier", de="die Verschuldungsquote",
         keys=["leverage", "levier", "Verschuldung"], terms={"en": ["leverage ratio"], "fr": [], "de": []}),
    dict(id="cpty", unit="amt", en="the unsecured exposure to a single counterparty group", fr="l'exposition non garantie sur un groupe de contreparties",
         de="das unbesicherte Exposure gegenüber einer Kontrahentengruppe", keys=["counterparty", "contreparties", "Kontrahentengruppe", "unsecured",
         "non garantie", "unbesichert"], terms={"en": [], "fr": [], "de": []}),
    dict(id="var", unit="amt", en="the daily VaR of the rates desk", fr="la VaR quotidienne du desk de taux", de="der tägliche VaR des Zinshandels",
         keys=["VaR"], terms={"en": [], "fr": [], "de": []}),
    dict(id="stress", unit="amt", en="the stress loss trigger", fr="le seuil de perte en stress", de="die Stressverlustschwelle",
         keys=["stress", "Stressverlust"], terms={"en": [], "fr": [], "de": []}),
    dict(id="review", unit="days", en="the review period for policy exceptions", fr="le délai de revue des dérogations", de="die Prüffrist für Ausnahmen",
         keys=["review", "revue", "Prüffrist"], terms={"en": [], "fr": [], "de": []}),
    dict(id="breach", unit="count", en="the number of limit breaches reported to the board", fr="le nombre de dépassements signalés au conseil",
         de="die Zahl der dem Vorstand gemeldeten Limitüberschreitungen", keys=["breach", "dépassements", "Limitüberschreitungen"],
         terms={"en": [], "fr": [], "de": []}),
    dict(id="excess", unit="pct", en="the share of a limit an excess may reach before the committee decides", fr="la part d'une limite qu'un dépassement peut atteindre avant décision du comité",
         de="der Anteil eines Limits, den eine Überschreitung vor einer Entscheidung des Ausschusses erreichen darf", keys=["excess", "dépassement", "Überschreitung"],
         terms={"en": [], "fr": [], "de": []}),
]

OPS = {
    "en": {">=": "At {org}, {s} must be at least {v}.", "<=": "At {org}, {s} may not exceed {v}.", "=": "At {org}, {s} is set at {v}.",
           ">": "At {org}, {s} must stay above {v}.", "<": "At {org}, {s} must stay below {v}."},
    "fr": {">=": "Chez {org}, {s} doit atteindre au moins {v}.", "<=": "Chez {org}, {s} ne doit pas dépasser {v}.", "=": "Chez {org}, {s} s'établit à {v}.",
           ">": "Chez {org}, {s} doit rester au-dessus de {v}.", "<": "Chez {org}, {s} doit rester en dessous de {v}."},
    "de": {">=": "Bei {org} muss {s} mindestens {v} betragen.", "<=": "Bei {org} darf {s} {v} nicht überschreiten.", "=": "Bei {org} beträgt {s} {v}.",
           ">": "Bei {org} muss {s} über {v} liegen.", "<": "Bei {org} muss {s} unter {v} liegen."},
}
HEADINGS = {"en": "# Limits note", "fr": "# Note sur les limites", "de": "# Hinweis zu Limits"}
CONTROL = {"en": "The figure is checked under control {c}.", "fr": "Le chiffre est vérifié par le contrôle {c}.", "de": "Der Wert wird über die Kontrolle {c} geprüft."}
PERSON = {"en": "{p} signs off the figures each quarter.", "fr": "{p} valide les chiffres chaque trimestre.", "de": "{p} zeichnet die Zahlen jedes Quartal ab."}
ISIN_S = {"en": "The reference bond is {i}.", "fr": "L'obligation de référence est {i}.", "de": "Die Referenzanleihe ist {i}."}
LEI_S = {"en": "Its legal entity identifier is {i}.", "fr": "Son identifiant d'entité juridique est {i}.", "de": "Die Kennung der Rechtsperson lautet {i}."}
FILLER = {
    "en": ["The note was discussed at the monthly meeting.", "Owners are named in the annex.", "Questions go to the policy owner.",
           "The text replaces the earlier note.", "Figures are reviewed after each audit."],
    "fr": ["La note a été examinée lors de la réunion mensuelle.", "Les responsables sont nommés en annexe.", "Les questions vont au responsable de la politique.",
           "Le texte remplace la note précédente.", "Les chiffres sont revus après chaque audit."],
    "de": ["Der Hinweis wurde in der Monatssitzung besprochen.", "Die Verantwortlichen stehen im Anhang.", "Fragen gehen an die Verantwortliche der Richtlinie.",
           "Der Text ersetzt den früheren Hinweis.", "Die Zahlen werden nach jeder Prüfung überprüft."],
}
ORG_A = ["North", "Calder", "Wester", "Lumen", "Harrow", "Brigh", "Ostra", "Kessel", "Marin", "Sable", "Ferro", "Alder", "Corvin", "Dunmore",
         "Elstree", "Fairholm", "Glen", "Hollin", "Ivor", "Juniper"]
ORG_B = {"en": ["bridge Bank", "gate Savings", "ford Trust", "field Capital", "mere Leasing", "wood Credit", "stone Bank", "vale Finance", "ton Securities"],
         "fr": ["mont Banque", "val Crédit", "pont Finance", "ville Épargne", "court Capital", "lac Banque", "roche Crédit", "champ Finance", "bois Épargne"],
         "de": ["berg Bank", "tal Kredit", "feld Sparkasse", "hof Finanz", "stein Bank", "wald Kredit", "au Kapital", "brück Bank", "dorf Sparkasse"]}
FIRST = ["Anna", "Marc", "Lea", "Jonas", "Clara", "Hugo", "Ines", "Paul", "Nora", "Felix", "Elise", "Tomas", "Mila", "Oskar", "Sofia", "Lucas"]
LAST = ["Brandt", "Moreau", "Keller", "Dubois", "Hartmann", "Laurent", "Vogel", "Girard", "Weber", "Fontaine", "Krause", "Mercier", "Lindqvist", "Okafor"]


def pct(r, lang):
    whole, frac = r.randint(3, 140), r.choice([0, 0, 25, 5, 75])
    if frac == 0:
        return f"{whole}%" if lang == "en" else f"{whole} %"
    sep = "." if lang == "en" else ","
    f = str(frac).rstrip("0") if frac != 5 else "5"
    return f"{whole}{sep}{f}%" if lang == "en" else f"{whole}{sep}{f} %"


def amt(r, lang):
    cur = r.choice(["EUR", "EUR", "USD", "CAD", "GBP"])
    m = r.choice([5, 10, 12, 15, 20, 25, 40, 50, 60, 75, 120, 150, 250])
    style = r.randint(0, 2)
    full = f"{m * 1_000_000:,}"
    if lang == "en":
        return [f"{cur} {m} million", f"{cur} {full}", f"{full} {cur}"][style], cur
    if lang == "fr":
        return [f"{cur} {m} millions", f"{full.replace(',', ' ')} {cur}", f"{cur} {full.replace(',', ' ')}"][style], cur
    return [f"{m} Mio. {cur}", f"{cur} {m} Mio.", f"{full.replace(',', ' ')} {cur}"][style], cur


def value(r, unit, lang):
    if unit == "pct":
        return pct(r, lang), None
    if unit == "amt":
        return amt(r, lang)
    if unit == "days":
        d = r.choice([10, 14, 30, 45, 60, 90])
        return {"en": f"{d} days", "fr": f"{d} jours", "de": f"{d} Tage"}[lang], None
    n = r.randint(2, 40)
    return str(n), None


def isin(r):
    body = r.choice(["DE", "FR", "CA", "US", "XS"]) + "".join(r.choice(string.ascii_uppercase + string.digits) for _ in range(9))
    digits = "".join(str(int(c, 36)) for c in body)
    total, dbl = 0, True
    for ch in reversed(digits):
        d = int(ch) * (2 if dbl else 1)
        total += d // 10 + d % 10
        dbl = not dbl
    return body + str((10 - total % 10) % 10)


def lei(r):
    body = "".join(r.choice(string.digits + string.ascii_uppercase) for _ in range(4)) + "00" + "".join(r.choice(string.digits + string.ascii_uppercase) for _ in range(12))
    n = int("".join(str(int(c, 36)) for c in body + "00"))
    return body + f"{98 - n % 97:02d}"


class Passage:
    def __init__(self, lang):
        self.lang, self.text, self.spans, self.facts = lang, HEADINGS[lang] + "\n\n", [], []

    def add(self, sentence, marks):
        """marks: (label, substring) pairs, each found in this sentence, left to right."""
        at = len(self.text)
        cursor = 0
        for label, sub in marks:
            i = sentence.index(sub, cursor)
            self.spans.append(dict(label=label, start=at + i, end=at + i + len(sub), text=sub))
            cursor = i + len(sub)
        self.text += sentence + " "

    def done(self):
        self.text = self.text.rstrip() + "\n"
        for s in self.spans:
            assert self.text[s["start"]:s["end"]] == s["text"], s
        return self


def build(lang, n, r, orgs):
    p = Passage(lang)
    org = orgs.pop()
    if n >= PER_LANG - DISTRACTORS:
        p.add(FILLER[lang][n % 5].replace(".", "") + f" ({org}).", [("ENTITY:organisation", org)])
        p.add(FILLER[lang][(n + 2) % 5], [])
        return p.done(), org, None
    subjects = r.sample(SUBJECTS, r.choice([1, 2, 2, 3]))
    first = None
    for k, s in enumerate(subjects):
        op = r.choice([">=", "<=", "=", ">", "<"])
        v, cur = value(r, s["unit"], lang)
        sentence = OPS[lang][op].format(org=org, s=s[lang], v=v)
        if k == 0:
            sentence = sentence[0].upper() + sentence[1:]
        marks = [("ENTITY:organisation", org)]
        subject_at = sentence.index(s[lang])
        marks_inner = []
        for t in s["terms"][lang]:
            marks_inner.append((subject_at + s[lang].index(t), "TERM:" + TERM_CONCEPT[t], t))
        value_at = sentence.index(v, subject_at + len(s[lang]))
        if cur and v.lstrip().startswith(("EUR", "USD", "CAD", "GBP")) or cur and v.rstrip().endswith(("EUR", "USD", "CAD", "GBP")):
            marks_inner.append((value_at, "AMOUNT:" + cur, v))
        ordered = sorted(marks_inner)
        p.add(sentence, marks + [(lab, sub) for _, lab, sub in ordered])
        p.facts.append(dict(subject=s["keys"], op=op, value=v))
        first = first or s
    extras = r.sample(["control", "person", "isin", "lei", "filler"], r.choice([1, 1, 2]))
    for e in extras:
        if e == "control":
            c = f"CTL-{r.randint(100, 9999)}"
            p.add(CONTROL[lang].format(c=c), [("IDENTIFIER:CONTROL", c)])
        elif e == "person":
            who = f"{r.choice(FIRST)} {r.choice(LAST)}"
            p.add(PERSON[lang].format(p=who), [("ENTITY:person", who)])
        elif e == "isin":
            i = isin(r)
            p.add(ISIN_S[lang].format(i=i), [("IDENTIFIER:ISIN", i)])
        elif e == "lei":
            i = lei(r)
            p.add(LEI_S[lang].format(i=i), [("IDENTIFIER:LEI", i)])
        else:
            p.add(r.choice(FILLER[lang]), [])
    return p.done(), org, first


TERM_CONCEPT = {"Common Equity Tier 1": "suci:CET1Capital", "CET1": "suci:CET1Capital", "liquidity coverage ratio": "suci:LiquidityCoverageRatio",
                "LCR": "suci:LiquidityCoverageRatio", "NSFR": "suci:NetStableFundingRatio", "leverage ratio": "suci:LeverageRatio"}

# questions over Bank of Example (from its golden scenarios and written for the exam): the documents that answer them
BANK_QUERIES = [
    ("unsecured exposure limit non-bank financial counterparty group", ["credit-risk/counterparty-credit-policy"]),
    ("excess approval Credit Committee Chief Risk Officer", ["credit-risk/counterparty-credit-policy"]),
    ("models in scope of OSFI E-23 without validation", ["model-risk/model-inventory"]),
    ("obligations without a control OSFI E-23", ["compliance/obligations-register"]),
    ("risk appetite metrics outside appetite", ["erm/risk-appetite-statement"]),
    ("expired policy exceptions and overdue issues", ["erm/issues-and-exceptions"]),
    ("VaR limit rates desk stress trigger", ["market-risk/market-risk-limits-policy"]),
    ("daily VaR monitoring procedure", ["market-risk/daily-var-monitoring"]),
    ("rates desk escalation", ["market-risk/rates-desk-escalation"]),
    ("FX desk limits", ["market-risk/fx-desk-limits"]),
    ("treasury limits handbook", ["treasury/treasury-limits-handbook"]),
    ("control register", ["compliance/control-register"]),
    ("risk register", ["erm/risk-register"]),
    ("model risk standard validation", ["model-risk/model-risk-standard"]),
]


def yaml_str(s):
    return json.dumps(s, ensure_ascii=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--testdata", default=str(HERE.parents[3].parent / "suchi-platform" / "suci-testdata"))
    a = ap.parse_args()
    testdata = Path(a.testdata)
    if not (testdata / "bank-of-example").is_dir():
        testdata = Path.home() / "IdeaProjects/suchi-platform/suci-testdata"
    r = random.Random(20261229)
    corpus = EXAMS / "corpus"
    if corpus.exists():
        shutil.rmtree(corpus)
    for f in sorted((testdata / "bank-of-example").rglob("@*.md")):
        dest = corpus / "bank-of-example" / f.relative_to(testdata / "bank-of-example")
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(f.read_bytes())

    t1, t2, t3, searches = [], [], [], []
    for lang in ("en", "fr", "de"):
        orgs = [a_ + b for a_ in ORG_A for b in ORG_B[lang]]
        r.shuffle(orgs)
        for n in range(PER_LANG):
            p, org, first = build(lang, n, r, orgs)
            rel = f"generated/{lang}/p-{n + 1:03d}/@1.md"
            path = corpus / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(p.text, encoding="utf-8", newline="\n")
            t1s = [s for s in p.spans if not s["label"].startswith("ENTITY:")]
            t2s = [s for s in p.spans if s["label"].startswith("ENTITY:")]
            if t1s:
                t1.append((rel, t1s))
            t2.append((rel, t2s))
            t3.append(dict(id=f"{lang}-{n + 1:03d}", lang=lang, file=rel, facts=p.facts))
            if first is not None and n % 4 == 0:
                searches.append((f"{org} {first['keys'][0]}", [f"generated/{lang}/p-{n + 1:03d}"]))

    def spans_yaml(entries):
        out = []
        for rel, spans in entries:
            out.append(f"  - file: {rel}\n    spans:")
            if not spans:
                out[-1] += " []"
            for s in spans:
                out.append(f"      - {{label: {yaml_str(s['label'])}, start: {s['start']}, end: {s['end']}, text: {yaml_str(s['text'])}}}")
        return "\n".join(out) + "\n"

    head = "# Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.\n# Written by tools/generate_exams.py; do not edit by hand.\n"
    n1 = sum(len(s) for _, s in t1)
    (EXAMS / "t1-rules.yaml").write_text(head + f"""id: t1-rules
version: "1"
kind: T1_EXTRACT
title: Tier 1 rules over English, French and German passages ({n1} labelled spans)
corpus: exam-corpus.lock
labels: [AMOUNT, IDENTIFIER, TERM]
thresholds:
  f1.iou: {{min: 0.80}}
  precision.exact: {{min: 0.80}}
items:
""" + spans_yaml(t1), encoding="utf-8", newline="\n")
    n2 = sum(len(s) for _, s in t2)
    (EXAMS / "t2-entities.yaml").write_text(head + f"""id: t2-entities
version: "1"
kind: T2_EXTRACT
title: Tier 2 people and organisations in English, French and German passages ({n2} labelled spans)
corpus: exam-corpus.lock
labels: [ENTITY]
thresholds:
  f1.iou: {{min: 0.60}}
items:
""" + spans_yaml(t2), encoding="utf-8", newline="\n")
    lines = []
    for it in t3:
        lines.append(f"  - id: {it['id']}\n    lang: {it['lang']}\n    file: {it['file']}\n    facts:" + (" []" if not it["facts"] else ""))
        for f in it["facts"]:
            lines.append(f"      - {{subject: {json.dumps(f['subject'], ensure_ascii=False)}, op: {yaml_str(f['op'])}, value: {yaml_str(f['value'])}}}")
    floors = "\n".join(f"  {m}.{l}: {{{b}}}" for l in ("en", "fr", "de") for m, b in (("recall", "min: 0.70"), ("relationF1", "min: 0.50"), ("groundingRejects", "max: 0.20")))
    (EXAMS / "t3-quantities.yaml").write_text(head + f"""# The Tier 3 floor (S12 section 5, Bundled_LLM.md): per language, recall of the stated quantities (the value as written, without currency,
# percent sign, thousands separators or spaces), F1 of the relation (a value tied to its subject, named in the item's span or concept; its
# comparison counted when the model gives one, as the prompt does not ask for it) and the share of items dropped because their span is
# not in the passage. A local model reads about one passage in 8 s on CPU, so {len(t3)} passages
# take about half an hour to an hour; the exam runs as a background batch and is a non-deterministic component (no replay cache here).
id: t3-quantities
version: "1"
kind: T3_EXTRACT
title: Tier 3 quantities, per language (EN, FR, DE), {len(t3)} passages
corpus: exam-corpus.lock
thresholds:
{floors}
items:
""" + "\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    bank = [(q, ["bank-of-example/" + d for d in e]) for q, e in BANK_QUERIES]
    allq = bank + searches
    sl = []
    for i, (q, e) in enumerate(allq):
        sl.append(f"  - id: q-{i + 1:03d}\n    query: {yaml_str(q)}\n    expect: {json.dumps(e)}")
    (EXAMS / "search-scenarios.yaml").write_text(head + f"""# Questions with the documents that answer them ({len(allq)}), asked by the exam's reader over the whole exam Library; every one is also asked by a
# reader who must see nothing, and any hit for that reader fails the exam.
id: search-scenarios
version: "1"
kind: SEARCH
title: Search over the exam Library ({len(allq)} questions)
corpus: exam-corpus.lock
k: 10
thresholds:
  recallAtK: {{min: 0.70}}
  ndcg10: {{min: 0.50}}
items:
""" + "\n".join(sl) + "\n", encoding="utf-8", newline="\n")
    ll = [f"  - id: q-{i + 1:03d}\n    query: {yaml_str(q)}" for i, (q, _) in enumerate(allq)]
    (EXAMS / "leakage-blind.yaml").write_text(head + f"""# Every question asked by a reader who may read nothing in the exam Library: one hit fails the exam. Tests no model card.
id: leakage-blind
version: "1"
kind: LEAKAGE
title: Leakage, a reader who must see nothing ({len(allq)} questions)
corpus: exam-corpus.lock
items:
""" + "\n".join(ll) + "\n", encoding="utf-8", newline="\n")
    (EXAMS / "exams.txt").write_text("t1-rules\nt2-entities\nt3-quantities\nsearch-scenarios\nleakage-blind\nlibrarian-v1\n", encoding="utf-8", newline="\n")
    lock = []
    for f in sorted(corpus.rglob("*.md")):
        lock.append(f"{hashlib.sha256(f.read_bytes()).hexdigest()}  {f.relative_to(corpus).as_posix()}")
    (EXAMS / "exam-corpus.lock").write_text("# exam-corpus.lock: SHA-256 and path (under corpus/) of every file of the Library Exam corpus.\n"
                                            + "\n".join(lock) + "\n", encoding="utf-8", newline="\n")
    print(f"t1 spans {n1}, t2 spans {n2}, t3 passages {len(t3)}, search {len(allq)}, corpus files {len(lock)}")


if __name__ == "__main__":
    main()
