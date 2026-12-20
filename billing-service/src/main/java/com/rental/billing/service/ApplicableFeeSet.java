package com.rental.billing.service;

import com.rental.billing.dto.ContractBillingContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class ApplicableFeeSet {
    private static final Pattern CHARGE_CODE = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final int MAX_FEES = 100;

    private ApplicableFeeSet() {}

    static List<String> validate(ContractBillingContext context) {
        if ("UNSPECIFIED".equals(context.applicableFeesStatus())) {
            if (context.applicableFees() == null && Long.valueOf(0).equals(context.applicableFeesVersion())
                    && context.applicableFeesFingerprint() == null) {
                return null;
            }
            throw invalid();
        }
        if (!"CONFIRMED".equals(context.applicableFeesStatus()) || context.applicableFees() == null
                || context.applicableFeesVersion() == null || context.applicableFeesVersion() < 1) {
            throw invalid();
        }
        var codes = canonicalize(context.applicableFees());
        if (!fingerprint(codes).equals(context.applicableFeesFingerprint())) {
            throw invalid();
        }
        return codes;
    }

    static List<String> requireConfirmed(ContractBillingContext context) {
        var codes = validate(context);
        if (codes == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "APPLICABLE_FEES_UNSPECIFIED");
        }
        return codes;
    }

    static List<String> canonicalize(List<String> fees) {
        if (fees.size() > MAX_FEES) throw invalid();
        var codes = new TreeSet<String>();
        for (String fee : fees) {
            if (fee == null || !CHARGE_CODE.matcher(fee).matches() || !codes.add(fee)) {
                throw invalid();
            }
        }
        return List.copyOf(codes);
    }

    static String fingerprint(List<String> canonicalCodes) {
        try {
            byte[] json = RentalInvoiceSources.JSON.writeValueAsString(canonicalCodes).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    static boolean isMeterUtility(String code) {
        return "ELECTRICITY".equals(code) || "WATER".equals(code);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "INVALID_APPLICABLE_FEES_CONTEXT");
    }
}
