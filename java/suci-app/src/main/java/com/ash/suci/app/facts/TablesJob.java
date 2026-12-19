// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.facts;

import com.ash.suci.app.dock.DockJob;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.dock.lake.LakeTables;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.persistence.PgFacts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code lake-tables} job (Sprint 10): after an Edition is published, its facts and its Markdown tables are copied to the Library's
 * {@code suci_facts} and {@code suci_tables} in the lake ({@link LakeTables}), for the bank's own engines. Queued in the publishing
 * transaction for an Edition that has any, and run later on any node, so it never holds publication back and a held Edition never reaches the
 * lake. Values are sealed under the Edition's key unless its protection is NONE; a shredded Edition is not copied at all.
 */
public class TablesJob implements DockJob {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PgFacts facts;
    private final LakeTables lake;
    private final EditionKeys keys;
    private final boolean enabled;

    public TablesJob(PgFacts facts, LakeTables lake, EditionKeys keys, boolean enabled) {
        this.facts = facts;
        this.lake = lake;
        this.keys = keys;
        this.enabled = enabled;
    }

    @Override
    public String kind() {
        return LAKE_TABLES;
    }

    @Override
    public boolean wanted(PgEditions.Card card) {
        return enabled && facts.anyFactOrTable(card.cardId());
    }

    @Override
    public void run(Context ctx) {
        PgEditions.Card card = ctx.card();
        LakeTables.Sealer sealer = sealer(ctx, card);
        lake.write(edition(card, facts.of(card.cardId()), facts.tables(card.cardId()), sealer), ctx.work().attempts() > 1);
        ctx.done(c -> {
        });
    }

    /** The Edition's key as a sealer, or none for protection NONE; a destroyed key ends the job (nothing of a shredded Edition is copied). */
    private LakeTables.Sealer sealer(Context ctx, PgEditions.Card card) {
        if ("NONE".equals(card.protection())) {
            return null;
        }
        EditionKey key;
        try {
            key = keys.open(card.keyId());
        } catch (KeyException e) {
            if (keys.state(card.keyId()).map(s -> !s.equals("ACTIVE")).orElse(true)) {
                throw ctx.permanent("The Edition was shredded, so its facts and tables are not copied to the lake.");
            }
            throw e;
        }
        byte[] dataKey = key.dataKey();
        String keyId = key.keyId();
        return (plain, aad) -> Envelope.seal(dataKey, plain, aad + "|" + keyId);
    }

    /** One Edition's lake rows: the same facts and tables always make the same rows. */
    static LakeTables.Edition edition(PgEditions.Card card, List<PgFacts.Row> rows, List<PgFacts.Table> tables, LakeTables.Sealer sealer) {
        String id = card.cardId().toString();
        List<Map<String, Object>> factRows = new ArrayList<>();
        for (PgFacts.Row r : rows) {
            Map<String, Object> keysOf = keys(card);
            keysOf.put("tier", r.tier());
            keysOf.put("ordinal", r.ordinal());
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("kind", r.kind());
            v.put("subject_iri", r.subjectIri());
            v.put("concept_iri", r.conceptIri());
            v.put("op", r.op());
            v.put("value", r.value() == null ? null : r.value().stripTrailingZeros().toPlainString());
            v.put("value_hi", r.valueHi() == null ? null : r.valueHi().stripTrailingZeros().toPlainString());
            v.put("value_text", r.valueText());
            v.put("value_date", r.valueDate() == null ? null : r.valueDate().toString());
            v.put("unit_ucum", r.unitUcum());
            v.put("currency", r.currency());
            v.put("as_of", r.asOf() == null ? null : r.asOf().toString());
            v.put("as_of_basis", r.asOfBasis());
            v.put("span_ref", r.spanRef());
            v.put("table_ref", r.tableRef());
            v.put("extractor", r.extractor());
            v.put("confidence", r.confidence());
            v.put("recorded_at", r.recordedAt() == null ? null : r.recordedAt().toString());
            factRows.add(LakeTables.row(LakeTables.factId(id, r.tier(), r.ordinal()), keysOf, v, LakeTables.FACTS, sealer));
        }
        List<Map<String, Object>> tableRows = new ArrayList<>();
        for (PgFacts.Table t : tables) {
            JsonNode value;
            try {
                value = JSON.readTree(t.valueJson());
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
            List<String> columns = strings(value.path("columns"));
            int r = 0;
            for (JsonNode cells : value.path("rows")) {
                r++;
                Map<String, Object> keysOf = keys(card);
                keysOf.put("table_ordinal", t.n());
                keysOf.put("row_index", r);
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("label", t.label());
                v.put("columns", columns);
                v.put("cells", strings(cells));
                v.put("span_ref", t.spanRef());
                tableRows.add(LakeTables.row(LakeTables.rowId(id, t.n(), r), keysOf, v, LakeTables.TABLES, sealer));
            }
        }
        return new LakeTables.Edition(card.libraryId(), id, factRows, tableRows);
    }

    private static Map<String, Object> keys(PgEditions.Card card) {
        Map<String, Object> k = new LinkedHashMap<>();
        k.put("card_id", card.cardId().toString());
        k.put("edition_dn", card.editionDn());
        k.put("volume", card.volume().toString());
        k.put("protection", card.protection());
        k.put("key_id", card.keyId());
        return k;
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText("")));
        return out;
    }
}
