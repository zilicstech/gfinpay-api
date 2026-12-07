package com.fintech.onboarding;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Turns the onboarding journey and the KYC flags into the steps an admin needs:
 * why a partner is in the manual queue, and which steps are still open.
 */
@Service
public class PartnerProgressService {

    static final String DONE = "DONE";
    static final String CURRENT = "CURRENT";
    static final String LEFT = "LEFT";
    static final String BLOCKED = "BLOCKED";
    static final String WAITING = "WAITING";

    private static final List<String> IDENTITY = List.of(
            JourneyTracker.PHONE_VERIFIED,
            JourneyTracker.LOCATION_CAPTURED,
            JourneyTracker.AADHAAR_VERIFIED,
            JourneyTracker.PAN_VERIFIED,
            JourneyTracker.SELFIE_VERIFIED);

    private static final Set<String> OPEN = Set.of("IN_PROGRESS", "NEEDS_REVIEW", "ABANDONED");

    private static final Set<String> PAST_SELFIE = Set.of(
            JourneyTracker.CREDENTIALS_SET, JourneyTracker.FIRST_LOGIN,
            JourneyTracker.ACTIVATION_SUBMITTED, JourneyTracker.ACTIVATION_APPROVED,
            JourneyTracker.ACTIVATION_REJECTED, JourneyTracker.ACTIVATED,
            JourneyTracker.BANK_VERIFIED, JourneyTracker.BUSINESS_SUBMITTED,
            JourneyTracker.BUSINESS_VERIFIED, JourneyTracker.BUSINESS_REJECTED,
            JourneyTracker.AGREEMENT_GENERATED, JourneyTracker.AGREEMENT_RELEASED,
            JourneyTracker.AGREEMENT_SIGNED);

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public PartnerProgressService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public Map<String, Object> forUser(UUID userId, Boolean aadhaarDoc, Boolean aadhaarPhoto, Boolean panDoc) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT u.status::text AS status,
                       COALESCE(k.identity_status, 'NOT_VERIFIED') AS identity_status,
                       COALESCE(k.personal_identity_verified, FALSE) AS personal_identity_verified,
                       COALESCE(k.business_verified, FALSE) AS business_verified,
                       COALESCE(k.face_review_status, 'PENDING') AS face_review_status,
                       k.business_status, k.agreement_status,
                       COALESCE(k.bank_verification_status, 'NOT_VERIFIED') AS bank_verification_status,
                       k.aadhaar_last4, k.aadhaar_verified_at, k.pan_last4, k.pan_verified_at,
                       k.liveness_passed_at, k.selfie_key
                  FROM users u
                  LEFT JOIN agent_kyc_profiles k ON k.user_id = u.id
                 WHERE u.id = ?
                """, userId);
        if (rows.isEmpty()) {
            return Map.of();
        }
        Journey journey = loadLatestJourney(userId);
        Failure failure = journey == null ? null : loadLatestFailure(journey.id());
        List<Map<String, Object>> events = loadRecentEvents(userId);
        return build(facts(rows.get(0), aadhaarDoc, aadhaarPhoto, panDoc), journey, failure, events);
    }

    public void attachSummaries(List<Map<String, Object>> users) {
        if (users == null || users.isEmpty()) {
            return;
        }
        List<UUID> ids = new ArrayList<>();
        for (Map<String, Object> user : users) {
            String type = String.valueOf(user.get("user_type"));
            if ("RETAILER".equals(type) || "MASTER_DISTRIBUTOR".equals(type)) {
                UUID id = uuid(user.get("id"));
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        Map<UUID, Journey> journeys = loadLatestJourneys(ids);
        List<UUID> reviewIds = new ArrayList<>();
        for (Journey journey : journeys.values()) {
            if (journey != null && "NEEDS_REVIEW".equals(journey.status())) {
                reviewIds.add(journey.id());
            }
        }
        Map<UUID, Failure> failures = loadLatestFailures(reviewIds);
        for (Map<String, Object> user : users) {
            String type = String.valueOf(user.get("user_type"));
            if (!"RETAILER".equals(type) && !"MASTER_DISTRIBUTOR".equals(type)) {
                continue;
            }
            UUID id = uuid(user.get("id"));
            Journey journey = id == null ? null : journeys.get(id);
            Failure failure = journey == null ? null : failures.get(journey.id());
            Map<String, Object> progress = build(facts(user, null, null, null), journey, failure, List.of());
            user.put("progress_headline", progress.get("headline"));
            user.put("progress_state", progress.get("state"));
        }
    }

    static Map<String, Object> build(Facts facts, Journey journey, Failure failure, List<Map<String, Object>> events) {
        boolean open = journey != null && OPEN.contains(journey.status());
        boolean restartPending = "REVERIFY_REQUIRED".equals(facts.identityStatus()) && !open;
        boolean review = open && "NEEDS_REVIEW".equals(journey.status());
        int doneThrough = open ? identityDoneIndex(journey.currentStep()) : -1;
        boolean selfieReached = open && doneThrough >= IDENTITY.indexOf(JourneyTracker.SELFIE_VERIFIED);
        String blockedKey = review ? blockedIdentityStep(journey, failure, doneThrough) : null;

        List<Map<String, Object>> steps = new ArrayList<>();
        if (restartPending) {
            steps.add(step(JourneyTracker.PHONE_VERIFIED, "Phone OTP", CURRENT,
                    "They have not signed in to start re-verification."));
            steps.add(step(JourneyTracker.LOCATION_CAPTURED, "Location", LEFT, null));
            steps.add(step(JourneyTracker.AADHAAR_VERIFIED, "DigiLocker Aadhaar", LEFT, null));
            steps.add(step(JourneyTracker.PAN_VERIFIED, "PAN", LEFT, null));
            steps.add(step(JourneyTracker.SELFIE_VERIFIED, "Live selfie", LEFT, null));
            steps.add(step("FACE_REVIEW", "Admin face review", LEFT, null));
            steps.add(step("DOCUMENTS", "Aadhaar and PAN documents", LEFT, null));
            steps.add(step("PERSONAL_IDENTITY", "Personal identity approval", LEFT, null));
        } else if (open) {
            for (int i = 0; i < IDENTITY.size(); i++) {
                String key = IDENTITY.get(i);
                String state;
                String detail = null;
                if (key.equals(blockedKey)) {
                    state = BLOCKED;
                    detail = blockDetail(key, journey, failure);
                } else if (blockedKey != null && i > IDENTITY.indexOf(blockedKey)) {
                    state = LEFT;
                } else if (i <= doneThrough) {
                    state = DONE;
                } else if (i == doneThrough + 1) {
                    state = CURRENT;
                    detail = partnerAction(key);
                } else {
                    state = LEFT;
                }
                steps.add(step(key, identityLabel(key), state, detail));
            }
            boolean identityOpen = steps.stream().anyMatch(s -> !DONE.equals(s.get("state")));
            steps.add(adminStep("FACE_REVIEW", "Admin face review",
                    identityOpen && !selfieReached, facts, selfieReached || !identityOpen));
            steps.add(documentsStep(identityOpen && !selfieReached, facts));
            steps.add(personalStep(identityOpen && !selfieReached, facts, documentsReady(facts)));
        } else {
            boolean aadhaar = facts.aadhaarCaptured();
            boolean pan = facts.panCaptured();
            boolean selfie = facts.selfieCaptured();
            boolean started = aadhaar || pan || selfie;
            steps.add(step(JourneyTracker.PHONE_VERIFIED, "Phone OTP",
                    started ? DONE : CURRENT,
                    started ? null : "Identity verification has not started."));
            steps.add(step(JourneyTracker.LOCATION_CAPTURED, "Location", started ? DONE : LEFT, null));
            steps.add(step(JourneyTracker.AADHAAR_VERIFIED, "DigiLocker Aadhaar",
                    aadhaar ? DONE : (started ? CURRENT : LEFT),
                    !aadhaar && started ? partnerAction(JourneyTracker.AADHAAR_VERIFIED) : null));
            steps.add(step(JourneyTracker.PAN_VERIFIED, "PAN",
                    pan ? DONE : (aadhaar ? CURRENT : LEFT),
                    !pan && aadhaar ? partnerAction(JourneyTracker.PAN_VERIFIED) : null));
            steps.add(step(JourneyTracker.SELFIE_VERIFIED, "Live selfie",
                    selfie ? DONE : (pan ? CURRENT : LEFT),
                    !selfie && pan ? partnerAction(JourneyTracker.SELFIE_VERIFIED) : null));
            boolean identityOpen = !aadhaar || !pan || !selfie;
            steps.add(adminStep("FACE_REVIEW", "Admin face review", identityOpen && !selfie, facts, selfie));
            steps.add(documentsStep(identityOpen && !selfie, facts));
            steps.add(personalStep(identityOpen && !selfie, facts, documentsReady(facts)));
        }

        steps.add(accountStep(facts));
        steps.add(businessStep(facts));
        steps.add(agreementStep(facts));
        steps.add(bankStep(facts));
        if (!restartPending) {
            for (Map<String, Object> step : steps) {
                if (DONE.equals(step.get("state"))) {
                    continue;
                }
                if (LEFT.equals(step.get("state"))) {
                    step.put("state", CURRENT);
                    if (step.get("detail") == null) {
                        step.put("detail", "Next: " + step.get("label"));
                    }
                }
                break;
            }
        }

        String headline;
        String state;
        if (restartPending) {
            headline = "Re-verification was requested. They have not signed in to start it.";
            state = CURRENT;
        } else {
            Map<String, Object> focus = steps.stream()
                    .filter(s -> !DONE.equals(s.get("state")))
                    .findFirst()
                    .orElse(null);
            if (focus == null) {
                headline = "All onboarding steps are complete.";
                state = DONE;
            } else if (BLOCKED.equals(focus.get("state"))) {
                headline = "Manual queue. " + String.valueOf(focus.get("detail"));
                state = BLOCKED;
            } else if (WAITING.equals(focus.get("state"))) {
                headline = String.valueOf(focus.get("detail"));
                state = WAITING;
            } else {
                Object detail = focus.get("detail");
                headline = detail == null ? "Next: " + focus.get("label") : String.valueOf(detail);
                state = CURRENT;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headline", headline);
        out.put("state", state);
        out.put("steps", steps);
        out.put("journey", journeyView(journey));
        out.put("events", events == null ? List.of() : events);
        return out;
    }

    private Facts facts(Map<String, Object> row, Boolean aadhaarDoc, Boolean aadhaarPhoto, Boolean panDoc) {
        return new Facts(
                text(row.get("status")),
                text(row.get("identity_status")),
                truth(row.get("personal_identity_verified")),
                text(row.get("face_review_status")).isBlank() ? "PENDING" : text(row.get("face_review_status")),
                text(row.get("business_status")),
                truth(row.get("business_verified")) || "BUSINESS_VERIFIED".equals(text(row.get("business_status"))),
                text(row.get("agreement_status")),
                text(row.get("bank_verification_status")).isBlank()
                        ? "NOT_VERIFIED" : text(row.get("bank_verification_status")),
                present(row.get("aadhaar_verified_at")) || last4(row.get("aadhaar_last4")),
                present(row.get("pan_verified_at")) || last4(row.get("pan_last4")),
                present(row.get("liveness_passed_at")) || !text(row.get("selfie_key")).isBlank(),
                aadhaarDoc,
                aadhaarPhoto,
                panDoc);
    }

    private Journey loadLatestJourney(UUID userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, purpose, status, current_step, failure_counts::text AS failure_counts, last_activity_at
                  FROM onboarding_journeys
                 WHERE user_id = ?
                 ORDER BY CASE WHEN status IN ('IN_PROGRESS', 'NEEDS_REVIEW', 'ABANDONED') THEN 0 ELSE 1 END,
                          started_at DESC
                 LIMIT 1
                """, userId);
        if (rows.isEmpty()) {
            return null;
        }
        return journey(rows.get(0));
    }

    private Map<UUID, Journey> loadLatestJourneys(List<UUID> userIds) {
        String sql = """
                SELECT DISTINCT ON (user_id)
                       user_id, id, purpose, status, current_step,
                       failure_counts::text AS failure_counts, last_activity_at
                  FROM onboarding_journeys
                 WHERE user_id IN (%s)
                 ORDER BY user_id,
                          CASE WHEN status IN ('IN_PROGRESS', 'NEEDS_REVIEW', 'ABANDONED') THEN 0 ELSE 1 END,
                          started_at DESC
                """.formatted(placeholders(userIds.size()));
        Map<UUID, Journey> out = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql, userIds.toArray())) {
            Journey journey = journey(row);
            UUID userId = uuid(row.get("user_id"));
            if (userId != null && journey != null) {
                out.put(userId, journey);
            }
        }
        return out;
    }

    private Failure loadLatestFailure(UUID journeyId) {
        Map<UUID, Failure> found = loadLatestFailures(List.of(journeyId));
        return found.get(journeyId);
    }

    private Map<UUID, Failure> loadLatestFailures(List<UUID> journeyIds) {
        if (journeyIds.isEmpty()) {
            return Map.of();
        }
        String sql = """
                SELECT DISTINCT ON (journey_id) journey_id, step, detail::text AS detail
                  FROM onboarding_journey_events
                 WHERE journey_id IN (%s) AND outcome = 'FAILURE'
                 ORDER BY journey_id, created_at DESC
                """.formatted(placeholders(journeyIds.size()));
        Map<UUID, Failure> out = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(sql, journeyIds.toArray())) {
            UUID journeyId = uuid(row.get("journey_id"));
            if (journeyId != null) {
                out.put(journeyId, new Failure(text(row.get("step")), jsonMap(text(row.get("detail")))));
            }
        }
        return out;
    }

    private List<Map<String, Object>> loadRecentEvents(UUID userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT step, outcome, detail::text AS detail, created_at
                  FROM onboarding_journey_events
                 WHERE user_id = ?
                    OR journey_id IN (SELECT id FROM onboarding_journeys WHERE user_id = ?)
                 ORDER BY created_at DESC, id DESC
                 LIMIT 12
                """, userId, userId);
        List<Map<String, Object>> events = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> detail = jsonMap(text(row.get("detail")));
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("step", text(row.get("step")));
            event.put("label", labelFor(text(row.get("step"))));
            event.put("outcome", text(row.get("outcome")));
            event.put("at", row.get("created_at"));
            event.put("note", eventNote(detail));
            events.add(event);
        }
        return events;
    }

    private Journey journey(Map<String, Object> row) {
        UUID id = uuid(row.get("id"));
        if (id == null) {
            return null;
        }
        return new Journey(
                id,
                text(row.get("purpose")),
                text(row.get("status")),
                text(row.get("current_step")),
                failureCounts(text(row.get("failure_counts"))),
                row.get("last_activity_at"));
    }

    private static Map<String, Object> journeyView(Journey journey) {
        if (journey == null) {
            return null;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("purpose", journey.purpose());
        view.put("status", journey.status());
        view.put("currentStep", journey.currentStep());
        view.put("lastActivityAt", journey.lastActivityAt());
        view.put("failureCounts", journey.failures());
        return view;
    }

    private static Map<String, Object> adminStep(String key, String label, boolean held, Facts facts, boolean selfieDone) {
        if (held) {
            return step(key, label, LEFT, null);
        }
        String face = facts.faceReview() == null ? "PENDING" : facts.faceReview();
        if ("MATCHED".equals(face)) {
            return step(key, label, DONE, null);
        }
        if ("MISMATCH".equals(face) && selfieDone) {
            return step(key, label, BLOCKED,
                    "The selfie was marked a mismatch. Use Require re-verification so they can capture a new one.");
        }
        if (selfieDone) {
            return step(key, label, WAITING, "Waiting for an admin to compare the selfie with the Aadhaar photo.");
        }
        return step(key, label, LEFT, null);
    }

    private static Map<String, Object> documentsStep(boolean held, Facts facts) {
        if (held) {
            return step("DOCUMENTS", "Aadhaar and PAN documents", LEFT, null);
        }
        if (facts.personalVerified()) {
            return step("DOCUMENTS", "Aadhaar and PAN documents", DONE, null);
        }
        Boolean ready = documentsReady(facts);
        if (ready == null) {
            if (facts.personalVerified() || facts.selfieCaptured()) {
                return step("DOCUMENTS", "Aadhaar and PAN documents", DONE, null);
            }
            return step("DOCUMENTS", "Aadhaar and PAN documents", LEFT, null);
        }
        if (ready) {
            return step("DOCUMENTS", "Aadhaar and PAN documents", DONE, null);
        }
        boolean selfieDone = facts.selfieCaptured();
        if (selfieDone) {
            return step("DOCUMENTS", "Aadhaar and PAN documents", WAITING,
                    "The Aadhaar or PAN document has not been stored yet.");
        }
        return step("DOCUMENTS", "Aadhaar and PAN documents", LEFT, null);
    }

    private static Map<String, Object> personalStep(boolean held, Facts facts, Boolean documentsReady) {
        if (facts.personalVerified()) {
            return step("PERSONAL_IDENTITY", "Personal identity approval", DONE, null);
        }
        if (held) {
            return step("PERSONAL_IDENTITY", "Personal identity approval", LEFT, null);
        }
        boolean faceMatched = "MATCHED".equals(facts.faceReview());
        boolean docsOk = documentsReady == null || documentsReady;
        if (faceMatched && docsOk) {
            return step("PERSONAL_IDENTITY", "Personal identity approval", WAITING,
                    "Waiting for an admin to approve personal identity.");
        }
        return step("PERSONAL_IDENTITY", "Personal identity approval", LEFT, null);
    }

    private static Map<String, Object> accountStep(Facts facts) {
        if ("ACTIVE".equals(facts.userStatus())) {
            return step("ACCOUNT_ACTIVE", "Account active", DONE, null);
        }
        if ("SUBMITTED".equals(facts.userStatus())) {
            return step("ACCOUNT_ACTIVE", "Account active", WAITING,
                    "The activation payment is waiting for the auditor.");
        }
        return step("ACCOUNT_ACTIVE", "Account active", LEFT, "The account is not active yet.");
    }

    private static Map<String, Object> businessStep(Facts facts) {
        if (facts.businessVerified()) {
            return step("BUSINESS", "Business registration", DONE, null);
        }
        String status = facts.businessStatus();
        if ("UNDER_REVIEW".equals(status) || "DETAILS_CAPTURED".equals(status)) {
            return step("BUSINESS", "Business registration", WAITING,
                    "Waiting for an admin to approve the business.");
        }
        if ("REJECTED".equals(status)) {
            return step("BUSINESS", "Business registration", BLOCKED,
                    "Business registration was rejected.");
        }
        return step("BUSINESS", "Business registration", LEFT, "Business registration has not been submitted.");
    }

    private static Map<String, Object> agreementStep(Facts facts) {
        String status = facts.agreementStatus();
        if ("SIGNED".equals(status)) {
            return step("AGREEMENT", "Agreement", DONE, null);
        }
        if ("UNDER_REVIEW".equals(status)) {
            return step("AGREEMENT", "Agreement", WAITING,
                    "The signed agreement is waiting for an admin.");
        }
        if ("RELEASED".equals(status) || "ESIGN_PENDING".equals(status)) {
            return step("AGREEMENT", "Agreement", CURRENT, "The partner still has to sign the agreement.");
        }
        if ("DRAFT".equals(status)) {
            return step("AGREEMENT", "Agreement", WAITING, "The agreement has been generated and is not released yet.");
        }
        return step("AGREEMENT", "Agreement", LEFT, "The agreement has not been signed.");
    }

    private static Map<String, Object> bankStep(Facts facts) {
        if ("VERIFIED".equals(facts.bankStatus())) {
            return step("BANK", "Settlement bank", DONE, null);
        }
        return step("BANK", "Settlement bank", LEFT, "The settlement bank has not been verified.");
    }

    private static Boolean documentsReady(Facts facts) {
        if (facts.aadhaarDoc() == null || facts.aadhaarPhoto() == null || facts.panDoc() == null) {
            return null;
        }
        return facts.aadhaarDoc() && facts.aadhaarPhoto() && facts.panDoc();
    }

    private static String blockedIdentityStep(Journey journey, Failure failure, int doneThrough) {
        String fromCounts = null;
        for (String key : IDENTITY) {
            if (journey.failures().getOrDefault(key, 0) >= 3) {
                fromCounts = key;
            }
        }
        if (fromCounts != null) {
            return fromCounts;
        }
        if (failure != null && IDENTITY.contains(failure.step())) {
            return failure.step();
        }
        int next = doneThrough + 1;
        return next >= 0 && next < IDENTITY.size() ? IDENTITY.get(next) : JourneyTracker.PAN_VERIFIED;
    }

    private static String blockDetail(String key, Journey journey, Failure failure) {
        int count = journey.failures().getOrDefault(key, 0);
        if (JourneyTracker.PAN_VERIFIED.equals(key) && count >= 3) {
            return "The PAN number failed " + count
                    + " times, so verification is locked. Use Require re-verification to let them try again.";
        }
        String note = failure != null && key.equals(failure.step()) ? eventNote(failure.detail()) : null;
        if (note != null && !note.isBlank()) {
            return identityLabel(key) + " failed. " + note
                    + " Use Require re-verification to let them try again.";
        }
        if (count >= 3) {
            return identityLabel(key) + " failed " + count
                    + " times. Use Require re-verification to let them try again.";
        }
        return identityLabel(key) + " is locked for admin review. Use Require re-verification to let them continue.";
    }

    private static String partnerAction(String key) {
        return switch (key) {
            case JourneyTracker.PHONE_VERIFIED -> "The partner still has to verify their phone.";
            case JourneyTracker.LOCATION_CAPTURED -> "The partner still has to capture their location.";
            case JourneyTracker.AADHAAR_VERIFIED -> "The partner still has to finish DigiLocker.";
            case JourneyTracker.PAN_VERIFIED -> "The partner still has to verify PAN.";
            case JourneyTracker.SELFIE_VERIFIED -> "The partner still has to capture a live selfie.";
            default -> "Next: " + identityLabel(key);
        };
    }

    private static String identityLabel(String key) {
        return switch (key) {
            case JourneyTracker.PHONE_VERIFIED -> "Phone OTP";
            case JourneyTracker.LOCATION_CAPTURED -> "Location";
            case JourneyTracker.AADHAAR_VERIFIED -> "DigiLocker Aadhaar";
            case JourneyTracker.PAN_VERIFIED -> "PAN";
            case JourneyTracker.SELFIE_VERIFIED -> "Live selfie";
            default -> labelFor(key);
        };
    }

    private static String labelFor(String key) {
        return switch (key) {
            case "FACE_REVIEW" -> "Admin face review";
            case "DOCUMENTS" -> "Aadhaar and PAN documents";
            case "PERSONAL_IDENTITY" -> "Personal identity approval";
            case "ACCOUNT_ACTIVE" -> "Account active";
            case "BUSINESS" -> "Business registration";
            case "AGREEMENT" -> "Agreement";
            case "BANK" -> "Settlement bank";
            case "REVERIFY_REQUIRED" -> "Re-verification requested";
            case JourneyTracker.LINK_OPENED -> "Link opened";
            case JourneyTracker.LINK_SENT -> "Link sent";
            default -> identityLabelOrRaw(key);
        };
    }

    private static String identityLabelOrRaw(String key) {
        if (IDENTITY.contains(key)) {
            return identityLabel(key);
        }
        if (key == null || key.isBlank()) {
            return "Step";
        }
        String[] parts = key.toLowerCase().split("_");
        StringBuilder label = new StringBuilder();
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            if (!label.isEmpty()) {
                label.append(' ');
            }
            label.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return label.toString();
    }

    private static int identityDoneIndex(String currentStep) {
        if (currentStep == null || currentStep.isBlank()) {
            return -1;
        }
        int idx = IDENTITY.indexOf(currentStep);
        if (idx >= 0) {
            return idx;
        }
        if (PAST_SELFIE.contains(currentStep)) {
            return IDENTITY.size() - 1;
        }
        return -1;
    }

    private static Map<String, Object> step(String key, String label, String state, String detail) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("key", key);
        step.put("label", label);
        step.put("state", state);
        step.put("detail", detail);
        return step;
    }

    private static String eventNote(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return null;
        }
        Object error = detail.get("error");
        if (error != null && !String.valueOf(error).isBlank() && !"null".equals(String.valueOf(error))) {
            return String.valueOf(error);
        }
        Object reason = detail.get("reason");
        if (reason != null && !String.valueOf(reason).isBlank()) {
            return String.valueOf(reason).replace('_', ' ');
        }
        Object failures = detail.get("failures");
        if (failures instanceof Number n) {
            return n.intValue() + " failed attempt" + (n.intValue() == 1 ? "" : "s");
        }
        Object phase = detail.get("phase");
        if (phase != null && !String.valueOf(phase).isBlank()) {
            return String.valueOf(phase).replace('_', ' ');
        }
        return null;
    }

    private Map<String, Integer> failureCounts(String raw) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : jsonMap(raw).entrySet()) {
            if (entry.getValue() instanceof Number n) {
                counts.put(entry.getKey(), n.intValue());
            }
        }
        return counts;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> jsonMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Object parsed = mapper.readValue(raw, Map.class);
            return parsed instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    private static UUID uuid(Object value) {
        if (value instanceof UUID id) {
            return id;
        }
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(String.valueOf(value));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static boolean truth(Object value) {
        return Boolean.TRUE.equals(value) || "true".equalsIgnoreCase(text(value)) || "t".equalsIgnoreCase(text(value));
    }

    private static boolean present(Object value) {
        return value != null && !text(value).isBlank();
    }

    private static boolean last4(Object value) {
        String raw = text(value).trim();
        return raw.length() == 4 && !"0000".equals(raw);
    }

    record Facts(
            String userStatus,
            String identityStatus,
            boolean personalVerified,
            String faceReview,
            String businessStatus,
            boolean businessVerified,
            String agreementStatus,
            String bankStatus,
            boolean aadhaarCaptured,
            boolean panCaptured,
            boolean selfieCaptured,
            Boolean aadhaarDoc,
            Boolean aadhaarPhoto,
            Boolean panDoc) {
    }

    record Journey(
            UUID id,
            String purpose,
            String status,
            String currentStep,
            Map<String, Integer> failures,
            Object lastActivityAt) {
    }

    record Failure(String step, Map<String, Object> detail) {
    }
}
