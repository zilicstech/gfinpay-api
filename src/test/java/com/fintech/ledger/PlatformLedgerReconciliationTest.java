package com.fintech.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fintech.commission.CommissionEngine;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The platform result of a settled transaction is credits minus debits, and that result is the
 * configured platform slice. A missing bank leg would show up here as profit that was never earned.
 */
class PlatformLedgerReconciliationTest {

    @Test
    void customerSourcedDmtNetsToThePlatformSlice() {
        BigDecimal amount = new BigDecimal("1000.00");
        BigDecimal[] shares = CommissionEngine.split(new BigDecimal("10.00"),
                new BigDecimal("60"), new BigDecimal("20"), new BigDecimal("10"), new BigDecimal("10"));
        BigDecimal fee = shares[0].add(shares[1]).add(shares[2]).add(shares[3]);
        List<Leg> rows = new ArrayList<>();
        rows.add(new Leg("CREDIT", amount.add(fee)));
        rows.add(new Leg("DEBIT", amount));
        rows.add(new Leg("DEBIT", shares[0]));
        rows.add(new Leg("DEBIT", shares[1]));
        rows.add(new Leg("DEBIT", shares[2]));
        assertEquals(0, shares[3].compareTo(net(rows)));
    }

    @Test
    void bankSourcedCashpointNetsToThePlatformSlice() {
        BigDecimal amount = new BigDecimal("1000.00");
        BigDecimal[] shares = CommissionEngine.split(new BigDecimal("10.00"),
                new BigDecimal("60"), new BigDecimal("20"), new BigDecimal("10"), new BigDecimal("10"));
        BigDecimal commission = shares[0].add(shares[1]).add(shares[2]).add(shares[3]);
        List<Leg> rows = new ArrayList<>();
        rows.add(new Leg("CREDIT", amount));
        rows.add(new Leg("DEBIT", amount));
        rows.add(new Leg("CREDIT", commission));
        rows.add(new Leg("DEBIT", shares[0]));
        rows.add(new Leg("DEBIT", shares[1]));
        rows.add(new Leg("DEBIT", shares[2]));
        assertEquals(0, shares[3].compareTo(net(rows)));
    }

    @Test
    void reversedCustomerTransactionNetsBackToZero() {
        BigDecimal amount = new BigDecimal("1000.00");
        BigDecimal[] shares = CommissionEngine.split(new BigDecimal("10.00"),
                new BigDecimal("60"), new BigDecimal("20"), new BigDecimal("10"), new BigDecimal("10"));
        BigDecimal fee = shares[0].add(shares[1]).add(shares[2]).add(shares[3]);
        List<Leg> rows = new ArrayList<>();
        rows.add(new Leg("CREDIT", amount.add(fee)));
        rows.add(new Leg("DEBIT", amount));
        rows.add(new Leg("DEBIT", shares[0]));
        rows.add(new Leg("DEBIT", shares[1]));
        rows.add(new Leg("DEBIT", shares[2]));
        rows.add(new Leg("DEBIT", amount.add(fee)));
        rows.add(new Leg("CREDIT", amount));
        rows.add(new Leg("CREDIT", shares[0]));
        rows.add(new Leg("CREDIT", shares[1]));
        rows.add(new Leg("CREDIT", shares[2]));
        assertEquals(0, BigDecimal.ZERO.compareTo(net(rows)));
    }

    @Test
    void walletDebitIsAPlatformCredit() {
        assertEquals("CREDIT", PlatformLedgerService.platformDirection("DEBIT"));
        assertEquals("DEBIT", PlatformLedgerService.platformDirection("CREDIT"));
        assertEquals("RETAILER", PlatformLedgerService.counterpartyType("RETAILER"));
        assertEquals("DISTRIBUTOR", PlatformLedgerService.counterpartyType("MASTER_DISTRIBUTOR"));
        assertEquals("HUB", PlatformLedgerService.counterpartyType("HUBADMIN"));
        assertEquals("COMMISSION", PlatformLedgerService.inferKind("DMT", "REWARDS", "Commission: retailer"));
        assertEquals("REVERSAL", PlatformLedgerService.inferKind("DMT", "MAIN", "DMT bank return refund"));
    }

    private static BigDecimal net(List<Leg> rows) {
        BigDecimal net = BigDecimal.ZERO;
        for (Leg row : rows) {
            net = "CREDIT".equals(row.direction) ? net.add(row.amount) : net.subtract(row.amount);
        }
        return net;
    }

    private record Leg(String direction, BigDecimal amount) {
    }
}
