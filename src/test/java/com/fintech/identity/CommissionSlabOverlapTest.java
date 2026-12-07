package com.fintech.identity;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fintech.identity.AdminPlatformService.CommissionSlab;
import com.fintech.platform.web.ApiException;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CommissionSlabOverlapTest {

    private static CommissionSlab slab(String min, String max) {
        return new CommissionSlab(new BigDecimal(min), new BigDecimal(max), "BANK", "FIXED",
                new BigDecimal("10.00"), BigDecimal.ZERO, new BigDecimal("60.00"), new BigDecimal("20.00"),
                new BigDecimal("10.00"), new BigDecimal("10.00"));
    }

    @Test
    @DisplayName("slabs that start above the previous maximum are accepted")
    void adjacentSlabsAreFine() {
        assertDoesNotThrow(() -> AdminPlatformService.requireNoOverlap(
                List.of(slab("1", "1000"), slab("1001", "2000"), slab("2001", "999999999"))));
    }

    @Test
    @DisplayName("a slab that starts on the previous maximum is refused")
    void sharedBoundaryOverlaps() {
        ApiException failure = assertThrows(ApiException.class,
                () -> AdminPlatformService.requireNoOverlap(List.of(slab("1", "1000"), slab("1000", "2000"))));
        assertEquals("COMMISSION_SLAB_OVERLAP", failure.getCode());
    }

    @Test
    @DisplayName("a slab wholly inside another is refused")
    void nestedSlabOverlaps() {
        ApiException failure = assertThrows(ApiException.class,
                () -> AdminPlatformService.requireNoOverlap(List.of(slab("1", "5000"), slab("2000", "3000"))));
        assertEquals("COMMISSION_SLAB_OVERLAP", failure.getCode());
    }

    @Test
    @DisplayName("one slab and no slabs are both valid")
    void trivialSetsAreFine() {
        assertDoesNotThrow(() -> AdminPlatformService.requireNoOverlap(List.of()));
        assertDoesNotThrow(() -> AdminPlatformService.requireNoOverlap(List.of(slab("0", "999999999"))));
    }
}
