package com.fintech.reports;

import com.fintech.identity.AdminAccess;
import com.fintech.platform.web.ApiException;
import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Reads the platform book for the transaction listing and the profit-and-loss summary. */
@Service
public class PlatformLedgerReportService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final int MAX_DAYS = 366;
    private static final int PAGE_SIZE = 50;

    private final JdbcTemplate jdbc;
    private final AdminAccess access;

    public PlatformLedgerReportService(JdbcTemplate jdbc, AdminAccess access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    public Map<String, Object> list(LocalDate from, LocalDate to, String txnType, String counterpartyType,
            String entryKind, Integer page) {
        requirePlatformStaff();
        Range range = range(from, to);
        int pageNo = page == null || page < 1 ? 1 : page;
        StringBuilder where = new StringBuilder(" WHERE pl.entry_date BETWEEN ? AND ? ");
        List<Object> args = new ArrayList<>();
        args.add(Date.valueOf(range.from()));
        args.add(Date.valueOf(range.to()));
        appendFilter(where, args, "pl.txn_type", txnType);
        appendFilter(where, args, "pl.counterparty_type", counterpartyType);
        appendFilter(where, args, "pl.entry_kind", entryKind);
        access.appendHubFilter(where, args, "pl.hub_id");

        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*)::int FROM platform_ledger pl " + where, Integer.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(PAGE_SIZE);
        pageArgs.add((pageNo - 1) * PAGE_SIZE);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT pl.id, pl.entry_date, pl.created_at, pl.txn_type, pl.entry_kind, pl.direction, pl.amount,
                       pl.counterparty_type, pl.counterparty_ref, pl.narration, pl.transaction_id,
                       pl.retailer_user_id, ret.full_name AS retailer_name,
                       pl.distributor_user_id, dist.full_name AS distributor_name,
                       pl.hub_id, h.name AS hub_name
                  FROM platform_ledger pl
                  LEFT JOIN users ret ON ret.id = pl.retailer_user_id
                  LEFT JOIN users dist ON dist.id = pl.distributor_user_id
                  LEFT JOIN hubs h ON h.id = pl.hub_id
                """ + where + " ORDER BY pl.created_at DESC, pl.id DESC LIMIT ? OFFSET ?", pageArgs.toArray());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", range.from().toString());
        out.put("to", range.to().toString());
        out.put("page", pageNo);
        out.put("pageSize", PAGE_SIZE);
        out.put("total", total == null ? 0 : total);
        out.put("rows", rows);
        return out;
    }

    public Map<String, Object> profitAndLoss(LocalDate from, LocalDate to) {
        requirePlatformStaff();
        Range range = range(from, to);
        StringBuilder filter = new StringBuilder(" WHERE pl.entry_date BETWEEN ? AND ? ");
        List<Object> args = new ArrayList<>();
        args.add(Date.valueOf(range.from()));
        args.add(Date.valueOf(range.to()));
        access.appendHubFilter(filter, args, "pl.hub_id");
        String where = filter.toString();
        Map<String, Object> totals = sums("SELECT " + sumColumns() + " FROM platform_ledger pl " + where, args);
        List<Map<String, Object>> byService = jdbc.queryForList(
                "SELECT pl.txn_type, " + sumColumns() + " FROM platform_ledger pl " + where
                        + " GROUP BY pl.txn_type ORDER BY pl.txn_type",
                args.toArray());
        List<Map<String, Object>> byDay = jdbc.queryForList(
                "SELECT pl.entry_date, " + sumColumns() + " FROM platform_ledger pl " + where
                        + " GROUP BY pl.entry_date ORDER BY pl.entry_date",
                args.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", range.from().toString());
        out.put("to", range.to().toString());
        out.put("totals", totals);
        out.put("byService", byService);
        out.put("byDay", byDay);
        return out;
    }

    private static String sumColumns() {
        return """
                COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END), 0) AS income,
                COALESCE(SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE 0 END), 0) AS payouts,
                COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END), 0) AS net
                """;
    }

    private Map<String, Object> sums(String sql, List<Object> args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args.toArray());
        if (rows.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("income", BigDecimal.ZERO);
            empty.put("payouts", BigDecimal.ZERO);
            empty.put("net", BigDecimal.ZERO);
            return empty;
        }
        return rows.get(0);
    }

    private static void appendFilter(StringBuilder sql, List<Object> args, String column, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        sql.append(" AND ").append(column).append(" = ? ");
        args.add(raw.trim().toUpperCase(Locale.ROOT));
    }

    private void requirePlatformStaff() {
        if (!access.me().platformStaff()) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
    }

    private Range range(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            LocalDate today = LocalDate.now(IST);
            return new Range(today, today);
        }
        if (to.isBefore(from)) {
            throw ApiException.of(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_DATE_RANGE",
                    "To date cannot be before from date");
        }
        if (ChronoUnit.DAYS.between(from, to) > MAX_DAYS) {
            throw ApiException.of(HttpStatus.UNPROCESSABLE_ENTITY, "DATE_RANGE_TOO_LONG",
                    "Choose a range of at most " + MAX_DAYS + " days");
        }
        return new Range(from, to);
    }

    private record Range(LocalDate from, LocalDate to) {
    }
}
