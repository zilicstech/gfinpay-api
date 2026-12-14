package com.fintech.commission;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class CommissionEngineSplitTest {

    @Test
    void ratiosThatSumTo100ReconstituteTheTotal() {
        BigDecimal[] shares = CommissionEngine.split(new BigDecimal("10.00"),
                new BigDecimal("60"), new BigDecimal("20"), new BigDecimal("10"), new BigDecimal("10"));
        assertEquals(new BigDecimal("6.00"), shares[0]);
        assertEquals(new BigDecimal("2.00"), shares[1]);
        assertEquals(new BigDecimal("1.00"), shares[2]);
        assertEquals(new BigDecimal("1.00"), shares[3]);
        assertEquals(new BigDecimal("10.00"), shares[0].add(shares[1]).add(shares[2]).add(shares[3]));
    }

    @Test
    void roundingRemainderLandsOnThePlatform() {
        BigDecimal[] shares = CommissionEngine.split(new BigDecimal("10.00"),
                new BigDecimal("33.33"), new BigDecimal("33.33"), new BigDecimal("33.33"), new BigDecimal("0.01"));
        assertEquals(new BigDecimal("3.33"), shares[0]);
        assertEquals(new BigDecimal("3.33"), shares[1]);
        assertEquals(new BigDecimal("3.33"), shares[2]);
        assertEquals(new BigDecimal("0.01"), shares[3]);
    }

    @Test
    void zeroTotalPaysNobody() {
        BigDecimal[] shares = CommissionEngine.split(BigDecimal.ZERO,
                new BigDecimal("60"), new BigDecimal("20"), new BigDecimal("10"), new BigDecimal("10"));
        assertEquals(new BigDecimal("0.00"), shares[0]);
        assertEquals(new BigDecimal("0.00"), shares[1]);
        assertEquals(new BigDecimal("0.00"), shares[2]);
        assertEquals(new BigDecimal("0.00"), shares[3]);
    }

    @Test
    void percentCustomerCommissionHonoursTheMinimum() {
        assertEquals(new BigDecimal("12.00"), CommissionEngine.commissionTotal(
                "PERCENT", "CUSTOMER", new BigDecimal("500.00"), new BigDecimal("1.20"), new BigDecimal("12.00")));
        assertEquals(new BigDecimal("24.00"), CommissionEngine.commissionTotal(
                "PERCENT", "CUSTOMER", new BigDecimal("2000.00"), new BigDecimal("1.20"), new BigDecimal("12.00")));
        assertEquals(new BigDecimal("5.00"), CommissionEngine.commissionTotal(
                "PERCENT", "BANK", new BigDecimal("500.00"), new BigDecimal("1.00"), new BigDecimal("12.00")));
        assertEquals(new BigDecimal("12.00"), CommissionEngine.commissionTotal(
                "PERCENT", "RETAILER", new BigDecimal("100.00"), new BigDecimal("1.00"), new BigDecimal("12.00")));
        assertEquals(new BigDecimal("1.00"), CommissionEngine.commissionTotal(
                "FIXED", "RETAILER", new BigDecimal("100.00"), new BigDecimal("1.00"), BigDecimal.ZERO));
    }
}
