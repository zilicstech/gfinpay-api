package com.fintech.onboarding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class IdNameTest {

    @Test
    void panNameReplacesTheNameEnteredAtInvite() {
        IdName.Resolved resolved = IdName.resolve("Ramesh Kumar", "RAMESH KUMAR", "Shop Name Typed");
        assertEquals("Ramesh Kumar", resolved.name());
        assertEquals(IdName.PAN, resolved.source());
    }

    @Test
    void missingPanNameUsesTheAadhaarName() {
        IdName.Resolved resolved = IdName.resolve("", "Asha Devi", "Name Typed By Distributor");
        assertEquals("Asha Devi", resolved.name());
        assertEquals(IdName.AADHAAR, resolved.source());
    }

    @Test
    void blankPanAndAadhaarKeepTheFallbackWithoutASource() {
        IdName.Resolved resolved = IdName.resolve("  ", null, "Typed Name");
        assertEquals("Typed Name", resolved.name());
        assertNull(resolved.source());
    }
}
