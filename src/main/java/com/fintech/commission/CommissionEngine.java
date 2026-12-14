package com.fintech.commission;

import com.fintech.ledger.LedgerService;
import com.fintech.ledger.PlatformLedgerService;
import com.fintech.ledger.WalletService;
import com.fintech.platform.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * One commission rule for every service: an amount slab, where the commission is taken from,
 * and how that amount is split. Bank commission is paid by the provider. Customer and retailer
 * commission is an extra charge; a service that has not already included it has the fee debited
 * from the retailer wallet here.
 */
@Service
public class CommissionEngine {

    private static final Logger log = LoggerFactory.getLogger(CommissionEngine.class);

    public record Resolution(UUID ruleId, boolean overridden, BigDecimal fee,
            BigDecimal retailerShare, BigDecimal distributorShare, BigDecimal hubShare,
            BigDecimal platformShare, String source) {

        public static Resolution zero() {
            BigDecimal nil = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            return new Resolution(null, false, nil, nil, nil, nil, nil, "BANK");
        }
    }

    /**
     * Originating outlet network stamped on each earning row for admin reporting.
     */
    public record EarningNetwork(UUID retailerUserId, UUID distributorUserId, UUID hubId) {
    }

    private final JdbcTemplate jdbc;
    private final WalletService walletService;
    private final LedgerService ledgerService;
    private PlatformLedgerService platformLedger;

    @Autowired
    public void setPlatformLedger(PlatformLedgerService platformLedger) {
        this.platformLedger = platformLedger;
    }

    public CommissionEngine(JdbcTemplate jdbc, WalletService walletService, LedgerService ledgerService) {
        this.jdbc = jdbc;
        this.walletService = walletService;
        this.ledgerService = ledgerService;
    }

    /**
     * Reads the slab whose amount band contains this transaction. An amount outside every
     * configured band earns no commission, the same as a service with no rule at all.
     * The top of a band is compared against whole rupees so that a ₹1,000.50 bill still falls in
     * a 1-1000 band rather than between it and the next one.
     */
    public Resolution resolve(UUID retailerUserId, String txnType, BigDecimal amount) {
        BigDecimal nil = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal base = amount == null ? nil : amount.setScale(2, RoundingMode.HALF_UP);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT r.id AS rule_id,
                       r.commission_type AS commission_type,
                       r.commission_source AS commission_source,
                       r.commission_value AS commission_value,
                       r.customer_charge_min AS customer_charge_min,
                       r.retailer_split_pct AS retailer_pct,
                       r.distributor_split_pct AS distributor_pct,
                       r.hub_split_pct AS hub_pct,
                       r.platform_split_pct AS platform_pct
                  FROM commission_rules r
                 WHERE r.txn_type = ?
                   AND r.effective_from <= now()
                   AND (r.effective_to IS NULL OR r.effective_to > now())
                   AND ? >= r.slab_min
                   AND floor(?) <= r.slab_max
                 ORDER BY r.effective_from DESC, r.slab_min
                 LIMIT 1
                """, txnType, base, base);
        if (rows.isEmpty()) {
            return Resolution.zero();
        }
        Map<String, Object> r = rows.get(0);
        UUID ruleId = (UUID) r.get("rule_id");
        String source = commissionSource(r.get("commission_source"));
        String type = String.valueOf(r.get("commission_type"));
        BigDecimal total = commissionTotal(type, source, base, money(r.get("commission_value")),
                money(r.get("customer_charge_min")));
        BigDecimal[] shares = split(total, money(r.get("retailer_pct")), money(r.get("distributor_pct")),
                money(r.get("hub_pct")), money(r.get("platform_pct")));
        BigDecimal fee = "BANK".equals(source) ? nil : total;
        return new Resolution(ruleId, false, fee, shares[0], shares[1], shares[2], shares[3], source);
    }

    /**
     * Commission amount for one transaction. Fixed is the configured rupee value. Percentage is of
     * the transaction. A percentage taken from the customer or the retailer is never below its minimum.
     */
    public static BigDecimal commissionTotal(String mode, String source, BigDecimal amount, BigDecimal value,
            BigDecimal minimum) {
        BigDecimal clean = money(value);
        if ("FIXED".equalsIgnoreCase(mode) || "FLAT".equalsIgnoreCase(mode)) {
            return clean;
        }
        BigDecimal computed = pct(amount == null ? BigDecimal.ZERO : amount, clean);
        if (!"BANK".equalsIgnoreCase(source)) {
            return computed.max(money(minimum));
        }
        return computed;
    }

    /**
     * Splits a commission into retailer, distributor, hub, and platform. The first three are rounded
     * to paise and the platform receives whatever is left, so the four amounts add back to the total.
     */
    public static BigDecimal[] split(BigDecimal total, BigDecimal retailerPct, BigDecimal distributorPct,
            BigDecimal hubPct, BigDecimal platformPct) {
        BigDecimal nil = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        if (total == null || total.signum() <= 0) {
            return new BigDecimal[] { nil, nil, nil, nil };
        }
        BigDecimal retailer = pct(total, money(retailerPct));
        BigDecimal distributor = pct(total, money(distributorPct));
        BigDecimal hub = pct(total, money(hubPct));
        BigDecimal platform = total.subtract(retailer).subtract(distributor).subtract(hub).setScale(2, RoundingMode.HALF_UP);
        if (platform.signum() < 0) {
            platform = nil;
        }
        if (platformPct != null && platformPct.signum() == 0 && retailer.signum() == 0 && distributor.signum() == 0
                && hub.signum() == 0) {
            return new BigDecimal[] { nil, nil, nil, nil };
        }
        return new BigDecimal[] { retailer, distributor, hub, platform };
    }

    public EarningNetwork networkForRetailer(UUID retailerUserId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT r.id AS retailer_user_id,
                       r.parent_id AS distributor_user_id,
                       COALESCE(r.hub_id, d.hub_id) AS hub_id
                  FROM users r
                  LEFT JOIN users d ON d.id = r.parent_id
                 WHERE r.id = ?
                """, retailerUserId);
        if (rows.isEmpty()) {
            return new EarningNetwork(retailerUserId, null, null);
        }
        Map<String, Object> row = rows.get(0);
        return new EarningNetwork(
                (UUID) row.get("retailer_user_id"),
                (UUID) row.get("distributor_user_id"),
                (UUID) row.get("hub_id"));
    }

    public void recordEarning(UUID transactionId, UUID ruleId, UUID beneficiaryUser,
            String roleInSplit, BigDecimal amount, UUID postingGroup,
            EarningNetwork network) {
        if (ruleId == null || amount == null || amount.signum() <= 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO commission_earnings
                    (transaction_id, rule_id, beneficiary_user, role_in_split, amount, posting_group,
                     retailer_user_id, distributor_user_id, hub_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (transaction_id, beneficiary_user) DO NOTHING
                """, transactionId, ruleId, beneficiaryUser, roleInSplit, amount, postingGroup,
                network.retailerUserId(), network.distributorUserId(), network.hubId());
    }

    /** Credits the configured reward into each party's rewards wallet. */
    public void creditRewards(UUID txnId, UUID retailerId, String txnType, BigDecimal amount) {
        Integer existing = jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM commission_earnings WHERE transaction_id = ?", Integer.class, txnId);
        if (existing != null && existing > 0) {
            return;
        }
        Resolution res = resolve(retailerId, txnType, amount);
        if (res.ruleId() == null) {
            log.info("COMMISSION_SKIP txnId={} type={} reason=no_rule", txnId, txnType);
            return;
        }
        BigDecimal commissionTotal = res.retailerShare().add(res.distributorShare()).add(res.hubShare())
                .add(res.platformShare());
        if (commissionTotal.signum() <= 0) {
            return;
        }
        if (res.fee().signum() > 0) {
            collectFeeIfMissing(txnId, res.fee());
        }
        EarningNetwork network = networkForRetailer(retailerId);
        UUID postingGroup = UUID.randomUUID();
        pay(txnId, retailerId, res.retailerShare(), "Commission: retailer", res.ruleId(), "RETAILER", postingGroup,
                network);
        if (network.distributorUserId() != null) {
            pay(txnId, network.distributorUserId(), res.distributorShare(), "Commission: distributor",
                    res.ruleId(), "DISTRIBUTOR", postingGroup, network);
        }
        UUID hubAdmin = hubAdmin(network.hubId());
        if (hubAdmin != null && !hubAdmin.equals(retailerId) && !hubAdmin.equals(network.distributorUserId())) {
            pay(txnId, hubAdmin, res.hubShare(), "Commission: hub", res.ruleId(), "HUB", postingGroup, network);
        }
        // Customer and retailer commission is already a wallet debit, so the mirror recorded it.
        // Crediting it again would count the same money twice. Bank commission never touches a
        // wallet, so it is credited explicitly and the partner shares above are the matching debits.
        if ("BANK".equals(res.source()) && platformLedger != null) {
            platformLedger.postExternal(txnId, UUID.randomUUID(), "COMMISSION", "CREDIT", commissionTotal, "BANK",
                    null, "Commission from bank");
        }
        log.info("COMMISSION_REWARDS txnId={} type={} source={} retailer={} distributor={} hub={} platform={}",
                txnId, txnType, res.source(), res.retailerShare(), res.distributorShare(), res.hubShare(),
                res.platformShare());
    }

    /**
     * Idempotently reverses previously credited rewards when a settled transaction
     * is later reversed/refunded by the destination bank.
     */
    public void reverseRewards(UUID txnId, String reason) {
        refundCollectedFee(txnId);
        List<Map<String, Object>> earnings = jdbc.queryForList("""
                SELECT id, beneficiary_user, amount
                  FROM commission_earnings
                 WHERE transaction_id = ?
                """, txnId);
        if (earnings.isEmpty()) {
            return;
        }
        for (Map<String, Object> row : earnings) {
            UUID earningId = (UUID) row.get("id");
            UUID userId = (UUID) row.get("beneficiary_user");
            BigDecimal amount = money(row.get("amount"));
            if (userId != null && amount.signum() > 0) {
                WalletService.WalletInfo rewards = walletService.lockRewards(userId);
                BigDecimal clawback = rewards.available().min(amount);
                if (clawback.signum() > 0) {
                    ledgerService.post(txnId, rewards.walletId(), "DEBIT", clawback,
                            reason == null || reason.isBlank() ? "Commission reversal" : reason);
                    walletService.adjustCache(rewards.walletId(), clawback.negate(), BigDecimal.ZERO);
                }
            }
            jdbc.update("DELETE FROM commission_earnings WHERE id = ?", earningId);
        }
        if (platformLedger != null) {
            platformLedger.reverseBankCommission(txnId);
        }
        log.info("COMMISSION_REVERSED txnId={} count={}", txnId, earnings.size());
    }

    /** Returns a fee this engine debited on its own. A rail that bundled the fee uses another narration. */
    private void refundCollectedFee(UUID txnId) {
        BigDecimal net = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE
                         WHEN direction = 'DEBIT' AND narration = 'Commission' THEN amount
                         WHEN direction = 'CREDIT' AND narration = 'Commission reversal' THEN -amount
                         ELSE 0 END), 0)
                  FROM ledger_entries
                 WHERE transaction_id = ?
                """, BigDecimal.class, txnId);
        if (net == null || net.signum() <= 0) {
            return;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT wallet_id FROM ledger_entries
                 WHERE transaction_id = ? AND direction = 'DEBIT' AND narration = 'Commission'
                 ORDER BY created_at DESC
                 LIMIT 1
                """, txnId);
        if (rows.isEmpty() || rows.get(0).get("wallet_id") == null) {
            return;
        }
        UUID walletId = (UUID) rows.get(0).get("wallet_id");
        walletService.lockByWalletId(walletId);
        ledgerService.post(txnId, walletId, "CREDIT", net, "Commission reversal");
        walletService.adjustCache(walletId, net, BigDecimal.ZERO);
    }

    /**
     * Debits a customer or retailer commission when this transaction has not already included it.
     * Rails that debit amount plus fee up front store that fee, and this leaves them alone.
     */
    private void collectFeeIfMissing(UUID txnId, BigDecimal fee) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT wallet_id, COALESCE(fee, 0) AS fee FROM transactions WHERE id = ?", txnId);
        if (rows.isEmpty() || money(rows.get(0).get("fee")).signum() > 0) {
            return;
        }
        UUID walletId = (UUID) rows.get(0).get("wallet_id");
        if (walletId == null) {
            return;
        }
        WalletService.WalletInfo wallet = walletService.lockByWalletId(walletId);
        if (wallet.available().compareTo(fee) < 0) {
            throw ApiException.of(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_WALLET_BALANCE",
                    "Wallet balance is less than the commission");
        }
        ledgerService.post(txnId, walletId, "DEBIT", fee, "Commission");
        walletService.adjustCache(walletId, fee.negate(), BigDecimal.ZERO);
        jdbc.update("UPDATE transactions SET fee = ?, updated_at = now() WHERE id = ?", fee, txnId);
    }

    private void pay(UUID txnId, UUID userId, BigDecimal amount, String narration, UUID ruleId,
            String role, UUID postingGroup, EarningNetwork network) {
        if (userId == null || amount == null || amount.signum() <= 0) {
            return;
        }
        WalletService.WalletInfo rewards = walletService.lockRewards(userId);
        ledgerService.post(txnId, rewards.walletId(), "CREDIT", amount, narration);
        walletService.adjustCache(rewards.walletId(), amount, BigDecimal.ZERO);
        recordEarning(txnId, ruleId, userId, role, amount, postingGroup, network);
    }

    private UUID hubAdmin(UUID hubId) {
        if (hubId == null) {
            return null;
        }
        List<UUID> rows = jdbc.query("""
                SELECT id FROM users
                 WHERE user_type = 'HUBADMIN' AND hub_id = ? AND status = 'ACTIVE'
                 ORDER BY created_at
                 LIMIT 1
                """, (rs, row) -> rs.getObject("id", UUID.class), hubId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public static String commissionSource(Object raw) {
        String source = raw == null ? "" : String.valueOf(raw).trim().toUpperCase(java.util.Locale.ROOT);
        if ("CUSTOMER".equals(source) || "RETAILER".equals(source)) {
            return source;
        }
        return "BANK";
    }

    private static BigDecimal pct(BigDecimal fee, BigDecimal percentage) {
        return fee.multiply(percentage).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal money(Object value) {
        BigDecimal parsed = moneyOrNull(value);
        return parsed == null ? BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP) : parsed;
    }

    private static BigDecimal moneyOrNull(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.setScale(2, RoundingMode.HALF_UP);
        }
        return new BigDecimal(value.toString()).setScale(2, RoundingMode.HALF_UP);
    }
}
