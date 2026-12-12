package com.fintech.identity;

import com.fintech.platform.security.AuthPrincipal;
import com.fintech.platform.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class AdminAccess {

    private final JdbcTemplate jdbc;

    public AdminAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public AuthPrincipal me() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AuthPrincipal principal)) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
        return principal;
    }

    public boolean superAdmin() {
        return me().superAdmin();
    }

    public boolean platformAdmin() {
        return me().platformAdmin();
    }

    public boolean superAdminOrPlatformAdmin() {
        return me().superAdminOrPlatformAdmin();
    }

    public void requireSuperAdmin() {
        if (!superAdmin()) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only a super admin can do this");
        }
    }

    public void requireSuperAdminOrPlatformAdmin() {
        if (!superAdminOrPlatformAdmin()) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only super admin or platform admin can do this");
        }
    }

    public void requirePlatformStaff() {
        if (!me().platformStaff()) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
    }

    /**
     * Hub admins may view a retailer or distributor in their hub. Changing identity,
     * business, the agreement, status, wallet, or provider is reserved for super admin
     * and platform admin.
     */
    public void forbidHubAdminRetailerApproval(UUID userId) {
        if (userId == null || !me().hubAdmin()) {
            return;
        }
        String type;
        try {
            type = jdbc.queryForObject(
                    "SELECT user_type::text FROM users WHERE id = ?", String.class, userId);
        } catch (EmptyResultDataAccessException e) {
            return;
        }
        if ("RETAILER".equals(type)) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "A hub admin cannot change a retailer");
        }
        if ("MASTER_DISTRIBUTOR".equals(type)) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "A hub admin cannot change a distributor");
        }
    }

    /** null = unrestricted (super admin or platform admin); otherwise assigned hub ids. */
    public List<UUID> hubIdsOrNull() {
        if (superAdminOrPlatformAdmin()) {
            return null;
        }
        if (!me().hubAdmin()) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
        return jdbc.queryForList(
                "SELECT hub_id FROM hub_admin_assignments WHERE user_id = ?",
                UUID.class, me().userId());
    }

    public void assertHub(UUID hubId) {
        List<UUID> hubs = hubIdsOrNull();
        if (hubs == null) {
            return;
        }
        if (hubId == null || !hubs.contains(hubId)) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "This hub is outside your assignment");
        }
    }

    public void assertNetworkUser(UUID userId) {
        if (userId != null && userId.equals(me().userId())) {
            return;
        }
        if (superAdminOrPlatformAdmin()) {
            return;
        }
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap(
                    "SELECT user_type::text AS user_type, hub_id, parent_id FROM users WHERE id = ?", userId);
        } catch (EmptyResultDataAccessException e) {
            throw ApiException.of(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "User does not exist");
        }
        String type = String.valueOf(row.get("user_type"));
        UUID hubId = (UUID) row.get("hub_id");
        UUID parentId = (UUID) row.get("parent_id");
        if ("SUPER_ADMIN".equals(type) || "ADMIN".equals(type) || "HUBADMIN".equals(type) || "AUDITOR".equals(type)) {
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "Not allowed");
        }
        if ("MASTER_DISTRIBUTOR".equals(me().userType())) {
            if (parentId != null && parentId.equals(me().userId())) {
                return;
            }
            throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "This user is outside your network");
        }
        List<UUID> hubs = hubIdsOrNull();
        if (hubs != null && hubId != null && hubs.contains(hubId)) {
            return;
        }
        if (hubs != null && parentId != null) {
            UUID parentHub = jdbc.queryForObject("SELECT hub_id FROM users WHERE id = ?", UUID.class, parentId);
            if (parentHub != null && hubs.contains(parentHub)) {
                return;
            }
        }
        throw ApiException.of(HttpStatus.FORBIDDEN, "FORBIDDEN", "This user is outside your hubs");
    }

    public void appendHubFilter(StringBuilder sql, List<Object> args, String column) {
        List<UUID> hubs = hubIdsOrNull();
        if (hubs == null) {
            return;
        }
        if (hubs.isEmpty()) {
            sql.append(" AND FALSE ");
            return;
        }
        sql.append(" AND ").append(column).append(" IN (");
        for (int i = 0; i < hubs.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            args.add(hubs.get(i));
        }
        sql.append(") ");
    }

    public List<Object> hubArgs() {
        List<UUID> hubs = hubIdsOrNull();
        if (hubs == null) {
            return List.of();
        }
        return new ArrayList<>(hubs);
    }
}
