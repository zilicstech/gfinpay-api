package com.fintech.onboarding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PartnerProgressTest {

    @Test
    void panLockExplainsTheManualQueue() {
        PartnerProgressService.Journey journey = new PartnerProgressService.Journey(
                UUID.randomUUID(), "REVERIFY", "NEEDS_REVIEW", JourneyTracker.AADHAAR_VERIFIED,
                Map.of(JourneyTracker.PAN_VERIFIED, 3), null);
        Map<String, Object> progress = PartnerProgressService.build(
                activeRetailer(false), journey, null, List.of());

        assertEquals(PartnerProgressService.BLOCKED, progress.get("state"));
        assertTrue(String.valueOf(progress.get("headline")).contains("PAN number failed 3 times"));
        assertEquals(PartnerProgressService.DONE, state(progress, JourneyTracker.AADHAAR_VERIFIED));
        assertEquals(PartnerProgressService.BLOCKED, state(progress, JourneyTracker.PAN_VERIFIED));
        assertEquals(PartnerProgressService.LEFT, state(progress, JourneyTracker.SELFIE_VERIFIED));
    }

    @Test
    void openJourneyShowsTheNextPartnerStep() {
        PartnerProgressService.Journey journey = new PartnerProgressService.Journey(
                UUID.randomUUID(), "REVERIFY", "IN_PROGRESS", JourneyTracker.LOCATION_CAPTURED,
                Map.of(), null);
        Map<String, Object> progress = PartnerProgressService.build(
                activeRetailer(false), journey, null, List.of());

        assertEquals(PartnerProgressService.CURRENT, progress.get("state"));
        assertEquals(PartnerProgressService.DONE, state(progress, JourneyTracker.PHONE_VERIFIED));
        assertEquals(PartnerProgressService.DONE, state(progress, JourneyTracker.LOCATION_CAPTURED));
        assertEquals(PartnerProgressService.CURRENT, state(progress, JourneyTracker.AADHAAR_VERIFIED));
        assertTrue(String.valueOf(progress.get("headline")).contains("DigiLocker"));
    }

    @Test
    void requestedReverificationWithNoAttemptSaysTheyHaveNotStarted() {
        Map<String, Object> progress = PartnerProgressService.build(
                facts("ACTIVE", "REVERIFY_REQUIRED", false, "MATCHED", "BUSINESS_VERIFIED", true,
                        "SIGNED", "VERIFIED", true, true, true),
                null, null, List.of());

        assertEquals(PartnerProgressService.CURRENT, progress.get("state"));
        assertTrue(String.valueOf(progress.get("headline")).contains("have not signed in"));
        assertEquals(PartnerProgressService.CURRENT, state(progress, JourneyTracker.PHONE_VERIFIED));
        assertEquals(PartnerProgressService.DONE, state(progress, "ACCOUNT_ACTIVE"));
        assertEquals(PartnerProgressService.DONE, state(progress, "BUSINESS"));
    }

    @Test
    void finishedIdentityWaitsOnFaceReview() {
        Map<String, Object> progress = PartnerProgressService.build(
                facts("ACTIVE", "VERIFIED", false, "PENDING", "NOT_VERIFIED", false,
                        "NOT_SIGNED", "NOT_VERIFIED", true, true, true),
                null, null, List.of());

        assertEquals(PartnerProgressService.WAITING, progress.get("state"));
        assertTrue(String.valueOf(progress.get("headline")).contains("selfie"));
        assertEquals(PartnerProgressService.WAITING, state(progress, "FACE_REVIEW"));
        assertEquals(PartnerProgressService.DONE, state(progress, JourneyTracker.SELFIE_VERIFIED));
    }

    @Test
    void existingRetailerWithNoJourneyShowsWhatIsLeft() {
        Map<String, Object> progress = PartnerProgressService.build(
                facts("PENDING", "NOT_VERIFIED", false, "PENDING", "", false,
                        "", "NOT_VERIFIED", false, false, false),
                null, null, List.of());

        assertEquals(PartnerProgressService.CURRENT, progress.get("state"));
        assertTrue(String.valueOf(progress.get("headline")).contains("has not started"));
        assertEquals(PartnerProgressService.CURRENT, state(progress, JourneyTracker.PHONE_VERIFIED));
        assertEquals(PartnerProgressService.LEFT, state(progress, "BUSINESS"));
    }

    @Test
    void completePartnerHasNothingLeft() {
        Map<String, Object> progress = PartnerProgressService.build(
                facts("ACTIVE", "VERIFIED", true, "MATCHED", "BUSINESS_VERIFIED", true,
                        "SIGNED", "VERIFIED", true, true, true),
                null, null, List.of());

        assertEquals(PartnerProgressService.DONE, progress.get("state"));
        assertEquals("All onboarding steps are complete.", progress.get("headline"));
    }

    private static PartnerProgressService.Facts activeRetailer(boolean personal) {
        return facts("ACTIVE", personal ? "VERIFIED" : "NOT_VERIFIED", personal, "PENDING",
                "NOT_VERIFIED", false, "NOT_SIGNED", "NOT_VERIFIED", false, false, false);
    }

    private static PartnerProgressService.Facts facts(
            String userStatus, String identityStatus, boolean personal, String face,
            String businessStatus, boolean businessVerified, String agreement, String bank,
            boolean aadhaar, boolean pan, boolean selfie) {
        return new PartnerProgressService.Facts(
                userStatus, identityStatus, personal, face, businessStatus, businessVerified,
                agreement, bank, aadhaar, pan, selfie, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private static String state(Map<String, Object> progress, String key) {
        List<Map<String, Object>> steps = (List<Map<String, Object>>) progress.get("steps");
        return steps.stream()
                .filter(step -> key.equals(step.get("key")))
                .map(step -> String.valueOf(step.get("state")))
                .findFirst()
                .orElseThrow();
    }
}
