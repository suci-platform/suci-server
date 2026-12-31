# The tour of Bank of Example

Twelve stops through the pilot's demo bank (S18 contract section 6). Each stop says who signs in, what they do, what they should see, the check
that asserts it and the sprint it rests on. `pilot check` runs the same checks against your installation and prints one line a stop;
`PilotTourServerTest` runs them against a seeded server. A stop that rests on a sprint your server does not have says so
(`NOT_ON_THIS_SERVER`); it is never passed, and `pilot check` exits 1 on it as on a failure. Timings and sizes are deferred to the performance run.

## Set it up

```sh
bin/pilot.sh install --home ~/suci-pilot      # a fresh database and one folder; on Windows: bin\pilot.cmd
bin/pilot.sh seed    --home ~/suci-pilot      # Bank of Example, through the product's own doors
bin/pilot.sh check   --home ~/suci-pilot      # the twelve stops
bin/pilot.sh stop    --home ~/suci-pilot      # start | stop
bin/pilot.sh remove  --home ~/suci-pilot      # takes away what install made, and nothing else
```

`install` needs PostgreSQL (with pgvector) it can create a database in: `--db-url`, `--db-user`, `--db-password-file` (or `SUCI_DB_PASSWORD`).
The server listens on 127.0.0.1, port 19590 unless `--port` says otherwise. The sign-ins are in `<home>/pilot/sign-ins.txt`, readable by you
only; they differ on every installation. With `--replay`, `seed` leaves the model's card and exam owed (the server's exam API has no replay
cache), so the stops that need an answer say so.

## What the demo bank is, and where it differs from the story

- **Documents:** those of `suci-testdata/bank-of-example`, oldest first. Only the Editions present exist: the Market Risk Limits Policy has @4 and
  @5 (there is no @1 to @3), the Counterparty Credit Policy @6 and @7. The server numbers a Volume's Editions from 1, so policy @4 is Edition 1
  and @5 is Edition 2 (the same for the credit policy).
- **Dates:** an Edition dated later than the day you seed takes effect at the moment you seed it; a future date would hide it from every reader.
- **Directory:** four Wings (Board, Compliance, Finance, Risk). The directory holds Volumes in Stacks only, so the Board's and Compliance's
  documents sit in a Stack `ou=General`.
- **Added by the kit:** three limit sheets that restate the Rates limit in a table (*VaR Monitoring*, *Rates Escalation*, *Credit Desk*), owned
  by Marc, Aisha and Sam, each naming its data steward, Dana Quill (stop 10); Sam reads Credit Risk only (stop 7); Nadia, the privacy officer,
  reads Market Risk, so two of the three sheets are hers to read and the third is routed to its owner; a second model validator, Victor, who approves Vera's card; Vera's read on
  `o=Library Exam`, the Library the server makes when an exam run is queued, so that she can open the signed report (who reads reports is a
  bank's own maker-checker decision).
- **Prose does not ripple (LIMITS):** a number quoted in a sentence carries no concept, so the two procedures of the test bank that restate
  EUR 12m only in prose get **no `ripple.quote` task**; only numbers in tables do. The limit sheets are in a table for that reason (owed: S19).
- **The second person:** every grant is proposed by `suci-dev-admin` and approved by `suci-dev-approver`.
- **Priya** reads the Risk and Finance Wings, not the Board's papers or Compliance's.
- **Priya's agent:** an agent's sponsor is whoever creates it, so during seeding Priya is made administrator of the Library (it carries no
  content) to create hers; the grant is ended in a `finally`, whatever the step does, and stop 12 asserts she holds it no longer (LIMITS). The
  agent reads Market Risk only.
- **Ontology:** the test ontology (suci-testdata 0.2.0, whose `Document` takes the documents' own `call_number`, `edition` and `note`) is
  published and bound at `o=Bank of Example` through maker-checker: *FX Desk Limits* is held by the gate, as the story has it, and no other
  document is.
- **Jurisdiction packs** are skeletons with no content, so none is loaded.

## The twelve stops

| # | Who | Do | See | Checked by | Rests on |
|---|---|---|---|---|---|
| 1 | Priya | Search "Rates VaR limit"; open the Reading Room *Market Risk Limits* and ask for the Rates limit | An answer whose every sentence quotes a passage, each quote opening its passage | `PilotTour` stop 1 | S14 (needs a local answering model and its approved card) |
| 2 | Priya | Move Time Machine back to 1 October 2026, search or ask about non-bank counterparty limits, open the Edition | The Editions of then: EUR 40m, not today's EUR 50m | stop 2 | S14 |
| 3 | Marc, then Aisha | Marc publishes the Market Risk Limits Policy @5 through the review step; Aisha approves (done by `seed`) | Priya reads @5 | stop 3 | S6 for the publication; **the review step rests on S17** |
| 4 | Marc | Open the diff, Edition 1 to 2 | Numbers first: Rates VaR EUR 12m becomes EUR 10m | stop 4 | S16 |
| 5 | Marc and Aisha, then Priya | Open the tasks; open notices | A `ripple.quote` task each for the limit sheet whose table restates EUR 12m; Priya's earlier answer (the one `seed` asked) has a notice. A limit restated only in prose makes no task (LIMITS) | stop 5 | S16 (the notice needs an answering model) |
| 6 | Elena | Open a wall around Market Risk, then close it (second person) | Priya loses the policy from search and her Shelf; her old answer is the missing one or shows none of its quotes; she cannot tell why | stop 6 | S17 |
| 7 | Daniel | Open the ripple run of the new Edition | One edge withheld: the publisher is told nothing. This is the boundary rule: a task is made only when the owner may read what changed, so some tasks you expect are not there, and only oversight sees how many | stop 7 | S16 |
| 8 | Elena, Daniel | Elena, who reads nothing, asks for break-glass; a second person opens it; she opens the policy's text; Daniel reviews | She reads only while it is open, and Daniel sees what she read | stop 8 | S17 |
| 9 | Daniel, Nadia, Karl, Omar | Hold a note made for this stop; ask to destroy it; release; destroy; verify the certificate | A held Edition cannot be destroyed; released, it goes and the certificate verifies | stop 9 | S17 |
| 10 | Nadia | Open a DSAR case for "Dana Quill", the data steward the kit's three limit sheets name (a second person approves it) | Three places: two she reads, the third routed to its owner as a review, named without its words | stop 10 | S17 |
| 11 | Vera | Open the model cards and the exam report | An approved card, with a passed exam and a signed report | stop 11 | S12, S14 (needs a model) |
| 12 | Priya's agent | Search as the agent; try the Reading Room | A part of what Priya finds, never more; the Reading Room refuses agents; Priya holds no administrator's role | stop 12 | S11, S14 |

In `PilotTourServerTest` the answering model is a stand-in that only quotes; stops 1, 2 (the answer), 5 (the notice) and 11 have not been run
with the real model by that test.

Each stop signs in as its person with the password in `sign-ins.txt` and reaches nothing that person could not reach alone. The agent has no
password: it acts with its own token.

## What the S17 stops do to your installation

Once the server has S17: stop 6 opens a wall and closes it again; stop 9 adds a Volume and a note of its own each time and destroys the note;
stop 10 opens a case and closes it. No document of the bank is destroyed.
