// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import com.ash.suci.core.directory.Directory;
import com.ash.suci.core.directory.DirectoryException;
import com.ash.suci.core.directory.DirectoryNode;
import com.ash.suci.core.directory.NodeType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PgDirectoryTest {

    static TestDatabase db;
    static Directory dir;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        dir = new PgDirectory(db.ds);
        dir.add(cn("o=Bank"), NodeType.LIBRARY, "Bank");
        dir.add(cn("ou=Risk,o=Bank"), NodeType.WING, "Risk");
        dir.add(cn("ou=Credit Risk,ou=Risk,o=Bank"), NodeType.STACK, "Credit Risk");
        dir.add(cn("cn=Basel III,ou=Credit Risk,ou=Risk,o=Bank"), NodeType.VOLUME, "Basel III");
        dir.add(cn("ou=Zürich Desk,ou=Risk,o=Bank"), NodeType.STACK, "Zürich Desk");
        dir.add(cn("ou=Race Track,o=Bank"), NodeType.WING, "Race Track");
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static CallNumber cn(String s) {
        return CallNumber.parse(s);
    }

    @Test
    void findsANodeWithItsExactName() {
        DirectoryNode n = dir.find(cn("CN=Basel III, OU=Credit Risk, OU=Risk, O=Bank")).orElseThrow();
        assertEquals("cn=Basel III,ou=Credit Risk,ou=Risk,o=Bank", n.callNumber().toString());
        assertEquals(NodeType.VOLUME, n.type());
        assertTrue(dir.find(cn("cn=Nothing,o=Bank")).isEmpty());
    }

    @Test
    void subtreeAndChildren() {
        List<String> all = dir.subtree(cn("o=Bank")).stream().map(n -> n.displayName()).toList();
        assertEquals("Bank", all.getFirst());                       // root first
        assertTrue(all.containsAll(List.of("Risk", "Credit Risk", "Basel III", "Zürich Desk")), all.toString());
        List<String> kids = dir.children(cn("ou=Risk,o=Bank")).stream().map(n -> n.displayName()).toList();
        assertEquals(List.of("Credit Risk", "Zürich Desk"), kids);
        assertEquals(2, dir.subtree(cn("ou=Credit Risk,ou=Risk,o=Bank")).size());
    }

    @Test
    void refusesWhatTheLibraryCannotHold() {
        assertThrows(DirectoryException.class, () -> dir.add(cn("o=Bank"), NodeType.LIBRARY, "again"));
        assertThrows(DirectoryException.class, () -> dir.add(cn("cn=X,ou=Nowhere,o=Bank"), NodeType.VOLUME, "orphan"));
        assertThrows(DirectoryException.class, () -> dir.add(cn("cn=X,ou=Risk,o=Bank"), NodeType.VOLUME, "volume under a wing"));
        assertThrows(DirectoryException.class, () -> dir.add(cn("ou=Loose"), NodeType.WING, "a root that is not a library"));
    }

    @Test
    void racingNodesAddOnce() throws Exception {
        // eight cluster nodes add the same Stack at once: exactly one wins, the others are told it exists
        var pool = Executors.newVirtualThreadPerTaskExecutor();
        Callable<Boolean> add = () -> {
            try {
                dir.add(cn("ou=Race,ou=Race Track,o=Bank"), NodeType.STACK, "Race");
                return true;
            } catch (DirectoryException e) {
                return false;
            }
        };
        List<Future<Boolean>> results = pool.invokeAll(java.util.Collections.nCopies(8, add));
        long wins = 0;
        for (Future<Boolean> f : results) {
            wins += f.get() ? 1 : 0;
        }
        pool.close();
        assertEquals(1, wins);
    }

    @Test
    void theDatabaseUsesOnlyTheSuciSchema() throws SQLException {
        try (Connection c = db.raw(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM pg_class r JOIN pg_namespace n ON n.oid = r.relnamespace WHERE n.nspname = 'public'")) {
            rs.next();
            assertEquals(0, rs.getInt(1));
        }
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SHOW search_path")) {
            rs.next();
            assertEquals("suci", rs.getString(1));
        }
    }

    @Test
    void theSchemaFileIsRefusedOnABuiltDatabaseAndChangesNothing() throws SQLException {
        try (Connection c = db.raw()) {
            assertThrows(SQLException.class, () -> SchemaFile.build(c));
            SchemaFile.check(c);
        }
        assertTrue(dir.find(cn("o=Bank")).isPresent());
    }
}
