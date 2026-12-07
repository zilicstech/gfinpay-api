package com.fintech.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Append-only book of the platform itself. A wallet debit is money a partner paid in, so it is
 * mirrored as a platform credit. A wallet credit is money the platform paid out, so it is mirrored
 * as a platform debit. Banks and customers have no wallet, so those legs are posted explicitly.
 */
@Service
public class PlatformLedgerService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final JdbcTemplate jdbc;

    public PlatformLedgerService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Mirrors one wallet posting group. Uses the same group id as {@code ledger_entries}. */
    public void mirror(UUID transactionId, UUID postingGroup, List<LedgerService.Entry> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        List<LedgerService.Entry> live = new ArrayList<>();
        for (LedgerService.Entry entry : entries) {
            if (entry != null && entry.amount() != null && entry.amount().signum() > 0 && entry.walletId() != null) {
                live.add(entry);
            }
        }
        if (live.isEmpty()) {
            return;
        }
        Map<UUID, Map<String, Object>> wallets = loadWallets(live);
        Origin origin = origin(transactionId);
        LocalDate today = LocalDate.now(IST);
        List<Object[]> batch = new ArrayList<>();
        for (LedgerService.Entry entry : live) {
            Map<String, Object> wallet = wallets.get(entry.walletId());
            String userType = wallet == null ? "" : String.valueOf(wallet.get("user_type"));
            String walletKind = wallet == null ? "MAIN" : String.valueOf(wallet.get("wallet_kind"));
            UUID owner = wallet == null ? null : (UUID) wallet.get("user_id");
            batch.add(new Object[] {
                    postingGroup,
                    transactionId,
                    java.sql.Date.valueOf(today),
                    origin.txnType(),
                    inferKind(origin.txnType(), walletKind, entry.narration()),
                    platformDirection(entry.direction()),
                    entry.amount(),
                    counterpartyType(userType),
                    owner,
                    null,
                    entry.walletId(),
                    null,
                    origin.retailerUserId(),
                    origin.distributorUserId(),
                    origin.hubId(),
                    entry.narration() == null || entry.narration().isBlank() ? origin.txnType() : entry.narration()
            });
        }
        insert(batch);
    }

    /**
     * Posts a leg that has no wallet, such as a bank settlement or a bank-paid commission.
     * A blank posting group starts a new one. A non-positive amount is ignored.
     */
    /** Bank principal or settlement. The provider code is taken from the transaction when omitted. */
    public UUID postBank(UUID transactionId, UUID postingGroup, String entryKind, String direction,
            BigDecimal amount, String narration) {
        return postExternal(transactionId, postingGroup, entryKind, direction, amount, "BANK", null, narration);
    }

    public UUID postExternal(UUID transactionId, UUID postingGroup, String entryKind, String direction,
            BigDecimal amount, String counterpartyType, String counterpartyRef, String narration) {
        if (amount == null || amount.signum() <= 0) {
            return postingGroup;
        }
        String kind = required(entryKind, "entry kind").toUpperCase(Locale.ROOT);
        String way = required(direction, "direction").toUpperCase(Locale.ROOT);
        String party = required(counterpartyType, "counterparty").toUpperCase(Locale.ROOT);
        if (!"CREDIT".equals(way) && !"DEBIT".equals(way)) {
            throw new IllegalArgumentException("Direction must be CREDIT or DEBIT");
        }
        UUID group = postingGroup == null ? UUID.randomUUID() : postingGroup;
        Origin origin = origin(transactionId);
        String ref = counterpartyRef == null || counterpartyRef.isBlank() ? origin.partnerCode() : counterpartyRef.trim();
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[] {
                group,
                transactionId,
                java.sql.Date.valueOf(LocalDate.now(IST)),
                origin.txnType(),
                kind,
                way,
                amount,
                party,
                null,
                ref,
                null,
                null,
                origin.retailerUserId(),
                origin.distributorUserId(),
                origin.hubId(),
                narration == null || narration.isBlank() ? kind : narration
        });
        insert(rows);
        return group;
    }

    /**
     * Undoes a bank commission credit for this transaction. Customer-sourced commission has no bank
     * credit, so this is a no-op there. The partner clawback is already mirrored from the rewards debit.
     */
    public void reverseBankCommission(UUID transactionId) {
        BigDecimal net = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END), 0)
                  FROM platform_ledger
                 WHERE transaction_id = ?
                   AND counterparty_type = 'BANK'
                   AND entry_kind IN ('COMMISSION', 'REVERSAL')
                """, BigDecimal.class, transactionId);
        if (net != null && net.signum() > 0) {
            postExternal(transactionId, UUID.randomUUID(), "REVERSAL", "DEBIT", net, "BANK", null,
                    "Commission returned to bank");
        }
    }

    static String platformDirection(String walletDirection) {
        return "DEBIT".equalsIgnoreCase(walletDirection) ? "CREDIT" : "DEBIT";
    }

    static String counterpartyType(String userType) {
        if (userType == null) {
            return "ADMIN";
        }
        return switch (userType.toUpperCase(Locale.ROOT)) {
            case "RETAILER" -> "RETAILER";
            case "MASTER_DISTRIBUTOR" -> "DISTRIBUTOR";
            case "HUBADMIN" -> "HUB";
            default -> "ADMIN";
        };
    }

    static String inferKind(String txnType, String walletKind, String narration) {
        String note = narration == null ? "" : narration.toLowerCase(Locale.ROOT);
        if (note.contains("reversal") || note.contains("refund") || note.contains("return")
                || note.contains("release")) {
            return "REVERSAL";
        }
        String type = txnType == null ? "" : txnType.toUpperCase(Locale.ROOT);
        if ("ADJUSTMENT".equals(type) || "REWARDS_TRANSFER".equals(type) || "EARNINGS_WITHDRAW".equals(type)) {
            return "ADJUSTMENT";
        }
        if ("REWARDS".equalsIgnoreCase(walletKind)) {
            return "COMMISSION";
        }
        if (type.startsWith("CASHOUT") || type.startsWith("AEPS")) {
            return "SETTLEMENT";
        }
        return "PRINCIPAL";
    }

    private Map<UUID, Map<String, Object>> loadWallets(List<LedgerService.Entry> entries) {
        StringBuilder sql = new StringBuilder("""
                SELECT w.id, w.user_id, w.wallet_kind, u.user_type
                  FROM wallets w
                  JOIN users u ON u.id = w.user_id
                 WHERE w.id IN (
                """);
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            args.add(entries.get(i).walletId());
        }
        sql.append(")");
        Map<UUID, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql.toString(), args.toArray())) {
            out.put((UUID) row.get("id"), row);
        }
        return out;
    }

    private Origin origin(UUID transactionId) {
        if (transactionId == null) {
            return Origin.unknown();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT t.txn_type, t.partner_code, t.agent_user_id, a.user_type,
                       a.parent_id, COALESCE(a.hub_id, p.hub_id) AS hub_id
                  FROM transactions t
                  JOIN users a ON a.id = t.agent_user_id
                  LEFT JOIN users p ON p.id = a.parent_id
                 WHERE t.id = ?
                """, transactionId);
        if (rows.isEmpty()) {
            return Origin.unknown();
        }
        Map<String, Object> row = rows.get(0);
        String agentType = String.valueOf(row.get("user_type"));
        UUID agentId = (UUID) row.get("agent_user_id");
        UUID retailer = "RETAILER".equals(agentType) ? agentId : null;
        UUID distributor = "MASTER_DISTRIBUTOR".equals(agentType) ? agentId : (UUID) row.get("parent_id");
        if ("RETAILER".equals(agentType)) {
            distributor = (UUID) row.get("parent_id");
        }
        return new Origin(
                String.valueOf(row.get("txn_type")),
                row.get("partner_code") == null ? null : String.valueOf(row.get("partner_code")),
                retailer,
                distributor,
                (UUID) row.get("hub_id"));
    }

    private void insert(List<Object[]> rows) {
        jdbc.batchUpdate("""
                INSERT INTO platform_ledger
                    (posting_group, transaction_id, entry_date, txn_type, entry_kind, direction, amount,
                     counterparty_type, counterparty_user_id, counterparty_ref, wallet_id, rule_id,
                     retailer_user_id, distributor_user_id, hub_id, narration)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, rows);
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + label);
        }
        return value.trim();
    }

    private record Origin(String txnType, String partnerCode, UUID retailerUserId, UUID distributorUserId, UUID hubId) {
        static Origin unknown() {
            return new Origin("UNKNOWN", null, null, null, null);
        }
    }
}
