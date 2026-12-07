package com.fintech.onboarding;

/**
 * The account name is the PAN name when Income Tax returns one, and the Aadhaar name when it does not.
 * The name typed by a distributor at invite time is not kept as the account name.
 */
public final class IdName {

    public static final String PAN = "PAN";
    public static final String AADHAAR = "AADHAAR";

    private IdName() {
    }

    public record Resolved(String name, String source) {
    }

    public static Resolved resolve(String panName, String aadhaarName, String fallback) {
        String pan = clean(panName);
        if (!pan.isEmpty()) {
            return new Resolved(pan, PAN);
        }
        String aadhaar = clean(aadhaarName);
        if (!aadhaar.isEmpty()) {
            return new Resolved(aadhaar, AADHAAR);
        }
        return new Resolved(clean(fallback), null);
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return "null".equalsIgnoreCase(trimmed) ? "" : trimmed;
    }
}
