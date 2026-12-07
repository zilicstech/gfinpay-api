package com.fintech.commission;

import com.fintech.dmt.DmtProperties;
import com.fintech.ledger.LedgerService;
import com.fintech.ledger.PlatformLedgerService;
import com.fintech.ledger.WalletService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Commission settings per service, in amount slabs. Flat rupees or a percentage of the
 * transaction
 * are credited to the hub, distributor, and retailer rewards wallets.
 * For DMT, also resolves the Admin-configured (or property-default) wallet
 * surcharge ({@code fee})
 * deducted from the retailer's {@code MAIN} operating wallet.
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
    private final DmtProperties dmtProps;
    private PlatformLedgerService platformLedger;

    public CommissionEngine(JdbcTemplate jdbc, WalletService walletService, LedgerService ledgerService) {
        this(jdbc, walletService, ledgerService, new DmtProperties());
    }

    @Autowired
    public void setPlatformLedger(PlatformLedgerService platformLedger) {
        this.platformLedger = platformLedger;
    }

    @Autowired
    public CommissionEngine(
            JdbcTemplate jdbc,
            WalletService walletService,
            LedgerService ledgerService,
            DmtProperties dmtProps) {
        this.jdbc = jdbc;
        this.walletService = walletService;
        this.ledgerService = ledgerService;
        this.dmtProps = dmtProps != null ? dmtProps : new DmtProperties();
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
            BigDecimal fallbackFee = "DMT".equalsIgnoreCase(txnType)
                    ? computeSurcharge(base, dmtProps.defaultSurchargeMode(), dmtProps.defaultSurchargeValue(),
                            dmtProps.defaultSurchargeMin())
                    : nil;
            return new Resolution(null, false, fallbackFee, nil, nil, nil, nil, "BANK");
        }
        Map<String, Object> r = rows.get(0);
        UUID ruleId = (UUID) r.get("rule_id");
        String source = "CUSTOMER".equalsIgnoreCase(String.valueOf(r.get("commission_source"))) ? "CUSTOMER" : "BANK";
        String type = String.valueOf(r.get("commission_type"));
        BigDecimal total = commissionTotal(type, source, base, money(r.get("commission_value")),
                money(r.get("customer_charge_min")));
        BigDecimal[] shares = split(total, money(r.get("retailer_pct")), money(r.get("distributor_pct")),
                money(r.get("hub_pct")), money(r.get("platform_pct")));
        BigDecimal fee = "CUSTOMER".equals(source) ? total : nil;
        return new Resolution(ruleId, false, fee, shares[0], shares[1], shares[2], shares[3], source);
    }

    /**
     * Commission amount for one transaction. Fixed is the configured rupee value. Percentage is of
     * the transaction, and a customer-sourced percentage is never below its minimum.
     */
    public static BigDecimal commissionTotal(String mode, String source, BigDecimal amount, BigDecimal value,
            BigDecimal minimum) {
        BigDecimal clean = money(value);
        if ("FIXED".equalsIgnoreCase(mode) || "FLAT".equalsIgnoreCase(mode)) {
            return clean;
        }
        BigDecimal computed = pct(amount == null ? BigDecimal.ZERO : amount, clean);
        if ("CUSTOMER".equalsIgnoreCase(source)) {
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

    public static BigDecimal computeSurcharge(BigDecimal amount, String modeRaw, BigDecimal value,
            BigDecimal minAmount) {
        BigDecimal nil = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        if (amount == null || amount.signum() <= 0 || value == null) {
            return nil;
        }
        BigDecimal cleanVal = value.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        if ("FLAT".equalsIgnoreCase(modeRaw) || "FIXED".equalsIgnoreCase(modeRaw)) {
            return cleanVal;
        }
        BigDecimal computed = pct(amount, cleanVal);
        BigDecimal floor = minAmount == null ? nil : minAmount.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return computed.max(floor);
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
        // A customer-sourced commission is already inside the retailer wallet debit, so the mirror
        // recorded it. Crediting it again here would count the same money twice. A bank-sourced
        // commission never touches a wallet, so it is credited explicitly and the partner shares
        // above are the matching debits. The platform slice is whatever remains.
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
