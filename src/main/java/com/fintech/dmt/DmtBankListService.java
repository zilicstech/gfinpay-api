package com.fintech.dmt;

import com.fintech.emerald.EmeraldTraceContext;
import com.fintech.platform.web.ApiException;
import com.fintech.provider.ProviderDispatch;
import com.fintech.provider.ProviderRegistry;
import com.fintech.provider.ServiceProviderRouter;
import com.fintech.provider.canonical.ProviderModels;
import com.fintech.provider.port.DmtPort;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Recipient banks for a DMT transfer, read from the live provider. PaySprint's stored
 * directory is gone; InstantPay keeps its own short-lived cache.
 */
@Service
public class DmtBankListService {

    private static final Logger log = LoggerFactory.getLogger(DmtBankListService.class);

    private final JdbcTemplate jdbc;
    private final ProviderDispatch dispatch;
    private final ProviderRegistry registry;

    public DmtBankListService(JdbcTemplate jdbc) {
        this(jdbc, null, null);
    }

    @Autowired
    public DmtBankListService(JdbcTemplate jdbc, ProviderDispatch dispatch, ProviderRegistry registry) {
        this.jdbc = jdbc;
        this.dispatch = dispatch;
        this.registry = registry;
    }

    /** Active banks for the retailer desk, served from the provider cache when it is still fresh. */
    public List<Map<String, Object>> active(String query, Integer limit) {
        return activeForRetailer(null, query, limit);
    }

    public List<Map<String, Object>> activeForRetailer(UUID retailerUserId, String query, Integer limit) {
        int maxRows = limit == null ? 40 : Math.max(1, Math.min(limit, 100));
        return filter(fetch(retailerUserId, false), query, maxRows);
    }

    /**
     * Asks the provider for its current bank list. Used by the flow test to prove the
     * InstantPay banks call, and safe to call when a desk wants a fresh copy.
     */
    public Map<String, Object> syncFromAdmin(UUID adminUserId) {
        List<ProviderModels.DmtBankItem> banks = fetch(adminUserId, true);
        log.info("DMT_BANK refresh count={}", banks.size());
        return Map.of("synced", banks.size(), "total", banks.size());
    }

    public Map<String, Object> findActiveByBankId(String bankId) {
        if (bankId == null || bankId.isBlank()) {
            return null;
        }
        String wanted = bankId.trim();
        for (ProviderModels.DmtBankItem bank : fetch(null, false)) {
            if (bank.bankId() != null && bank.bankId().trim().equals(wanted)) {
                return row(bank);
            }
        }
        return null;
    }

    private List<ProviderModels.DmtBankItem> fetch(UUID actorUserId, boolean force) {
        if (registry == null) {
            return List.of();
        }
        ServiceProviderRouter.RoutedChannel channel = null;
        DmtPort port = null;

        if (actorUserId != null && dispatch != null) {
            try {
                ProviderDispatch.RoutedDmt routed = dispatch.dmt(actorUserId);
                channel = routed.channel();
                port = routed.port();
            } catch (Exception ignored) {
                // Admin user or unprovisioned user — fall back to the platform DMT channel.
            }
        }

        if (port == null) {
            List<Map<String, Object>> chRows = jdbc.queryForList("""
                    SELECT c.id AS channel_id, c.channel_key, c.provider_code, c.pipe_code, c.config_json::text AS config_json,
                           (SELECT m.outlet_code FROM provider_merchant_accounts m
                             WHERE m.provider_code = c.provider_code AND m.status = 'ACTIVE'
                               AND m.outlet_code IS NOT NULL AND m.outlet_code <> ''
                             ORDER BY m.updated_at DESC LIMIT 1) AS outlet_code
                      FROM service_provider_channels c
                     WHERE c.supports_dmt = TRUE AND c.active = TRUE
                     ORDER BY c.priority_order ASC
                     LIMIT 1
                    """);
            if (chRows.isEmpty()) {
                if (force) {
                    throw ApiException.of(HttpStatus.UNPROCESSABLE_ENTITY, "DMT_CHANNEL_NOT_CONFIGURED",
                            "No active DMT provider channel is configured.");
                }
                return List.of();
            }
            Map<String, Object> row = chRows.get(0);
            String providerCode = String.valueOf(row.get("provider_code")).trim();
            String outletCode = row.get("outlet_code") == null ? "" : String.valueOf(row.get("outlet_code")).trim();
            channel = new ServiceProviderRouter.RoutedChannel(
                    (UUID) row.get("channel_id"),
                    String.valueOf(row.get("channel_key")),
                    providerCode,
                    String.valueOf(row.get("pipe_code")),
                    outletCode,
                    "",
                    "FULL_KYC",
                    "SYNCED",
                    String.valueOf(row.get("config_json")),
                    "");
            port = registry.dmt(providerCode);
        }

        List<ProviderModels.DmtBankItem> liveBanks;
        try (var ignored = EmeraldTraceContext.open(actorUserId, "DMT_BANK_SYNC", null)) {
            liveBanks = port.listBanks(channel, force);
        }
        if (liveBanks == null || liveBanks.isEmpty()) {
            if (force) {
                throw ApiException.of(HttpStatus.UNPROCESSABLE_ENTITY, "DMT_BANK_SYNC_EMPTY",
                        "Provider returned an empty DMT bank list. Ensure at least one active merchant outlet is onboarded.");
            }
            return List.of();
        }
        return liveBanks;
    }

    private static List<Map<String, Object>> filter(List<ProviderModels.DmtBankItem> banks, String query, int limit) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<ProviderModels.DmtBankItem> matched = new ArrayList<>();
        for (ProviderModels.DmtBankItem bank : banks) {
            if (bank.bankId() == null || bank.bankId().isBlank() || bank.name() == null || bank.name().isBlank()) {
                continue;
            }
            if (!q.isEmpty()) {
                String id = bank.bankId().toLowerCase(Locale.ROOT);
                String name = bank.name().toLowerCase(Locale.ROOT);
                String ifsc = bank.ifscGlobal() == null ? "" : bank.ifscGlobal().toLowerCase(Locale.ROOT);
                if (!id.contains(q) && !name.contains(q) && !ifsc.contains(q)) {
                    continue;
                }
            }
            matched.add(bank);
        }
        matched.sort(Comparator.comparing(bank -> bank.name().toLowerCase(Locale.ROOT)));
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProviderModels.DmtBankItem bank : matched) {
            if (out.size() >= limit) {
                break;
            }
            out.add(row(bank));
        }
        return out;
    }

    private static Map<String, Object> row(ProviderModels.DmtBankItem bank) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bank_id", bank.bankId().trim());
        out.put("bank_name", bank.name().trim().replaceAll("\\s+", " "));
        out.put("ifsc_alias", blankToNull(bank.ifscAlias()));
        out.put("ifsc_global", blankToNull(bank.ifscGlobal()));
        out.put("imps_enabled", bank.impsEnabled());
        out.put("neft_enabled", bank.neftEnabled());
        out.put("imps_failure_rate", bank.impsFailureRate());
        out.put("neft_failure_rate", bank.neftFailureRate());
        return out;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim().toUpperCase(Locale.ROOT);
    }
}
