// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CallNumberTest {

    @ParameterizedTest
    @ValueSource(strings = {"cn=\\00,o=Bank", "cn=Line\nBreak,o=Bank", "cn=\u202Ekoob,o=Bank", "o=Bank\u2066x", "cn=Tab\there,o=Bank"})
    void namesHoldNoControlOrDirectionCharacters(String dn) {
        assertThrows(CallNumberException.class, () -> CallNumber.parse(dn));
    }

    @Test
    void parsesAndCanonicalises() {
        CallNumber c = CallNumber.parse("CN=Basel III , OU=Credit Risk,O=Bank");
        assertEquals("cn=Basel III,ou=Credit Risk,o=Bank", c.toString());
        assertEquals(3, c.depth());
        assertEquals(List.of("o", "ou", "cn"), c.typesRootFirst());
    }

    @Test
    void ltreeIsRootFirstAndReversible() {
        CallNumber c = CallNumber.parse("cn=Basel III,ou=Credit_Risk,o=Bank");
        assertEquals("Bank.Credit_5fRisk.Basel_20III", c.ltree());
        assertEquals(c, CallNumber.fromLtree(c.ltree(), c.typesRootFirst()));
    }

    @Test
    void escapesRoundTrip() {
        CallNumber c = CallNumber.parse("cn=Smith\\, John,ou=R\\2b D,o=Bank");
        assertEquals("Smith, John", c.rdns().get(0).value());
        assertEquals("R+ D", c.rdns().get(1).value());
        assertEquals(c, CallNumber.parse(c.toString()));
    }

    @Test
    void unicodeValuesSurvive() {
        CallNumber c = CallNumber.parse("cn=सूचि,ou=Zürich,o=Bank");
        assertEquals(c, CallNumber.fromLtree(c.ltree(), c.typesRootFirst()));
        assertTrue(c.ltree().matches("[A-Za-z0-9_.]+"));
    }

    @Test
    void hierarchy() {
        CallNumber stack = CallNumber.parse("ou=Credit Risk,o=Bank");
        CallNumber vol = stack.child("cn", "Basel III");
        assertEquals(stack, vol.parent());
        assertTrue(stack.contains(vol));
        assertTrue(stack.contains(stack));
        assertFalse(vol.contains(stack));
        assertFalse(CallNumber.parse("ou=Credit Risk,o=Other").contains(vol));
        assertNull(CallNumber.parse("o=Bank").parent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "o", "=Bank", "o=", "cn=a+sn=b,o=Bank", "o=Bank,", "cn=a\\", "cn=a\\zz,o=B", "cn=a\"b,o=B", "1x=a"})
    void refusesMalformed(String dn) {
        assertThrows(CallNumberException.class, () -> CallNumber.parse(dn));
    }

    @Test
    void refusesLabelsPostgresCannotStore() {
        assertThrows(CallNumberException.class, () -> CallNumber.parse("cn=" + "é".repeat(400) + ",o=Bank"));
    }
}
