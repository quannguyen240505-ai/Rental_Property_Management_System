package com.rental.payment.service;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Verifies Payment receipt custody only; Rental owns applied/remaining amounts. */
@Service
public class SettlementDepositEvidenceService {
    public record Evidence(UUID sourceReceiptId, UUID contractId, UUID holdId, UUID roomId,
            UUID propertyId, UUID customerId, long amount, String status,
            boolean eligible, String reason) {}

    public record HoldApprovalEvidence(UUID receiptId, String receiptReference, UUID holdId,
            UUID propertyId, UUID roomId, UUID customerId, long amount, String status,
            boolean eligible, HoldReason reasonCode) {}

    public enum HoldReason {
        ELIGIBLE, RECEIPT_NOT_OWNER_VERIFIED, CUSTOMER_CONFIRMATION_REQUIRED,
        CASH_HANDOVER_REQUIRED, CASH_HANDOVER_NOT_RECONCILED, UNKNOWN_COLLECTOR_ROLE, RECEIPT_NOT_USABLE
    }

    private static final String BASE_RECEIPT_EVIDENCE = """
        SELECT r.id, r.receipt_code, r.hold_id, r.room_id, r.property_id, r.customer_id, r.amount,
               r.status, r.collected_as, r.payment_method,
               r.customer_confirmed_at IS NOT NULL AS customer_confirmed,
               EXISTS (SELECT 1 FROM deposit_allocations a WHERE a.receipt_id = r.id) AS allocated,
               r.owner_verified_at IS NOT NULL AND r.owner_verified_by IS NOT NULL AS verified,
               (SELECT CASE WHEN h.status = 'RECEIVED' AND h.owner_id IS NOT NULL
                                 AND h.reconciled_at IS NOT NULL THEN 'RECEIVED' ELSE 'PENDING' END
                FROM cash_handover_items i JOIN cash_handovers h ON h.id = i.handover_id
                WHERE i.receipt_id = r.id AND i.amount = r.amount
                  AND h.property_id = r.property_id AND h.staff_id = r.collected_by) AS cash_handover
        FROM deposit_receipts r
        """;

    private final JdbcTemplate jdbc;

    public SettlementDepositEvidenceService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(readOnly = true)
    public Evidence verify(UUID receiptId) {
        var base = jdbc.query(BASE_RECEIPT_EVIDENCE + " WHERE r.id = ?", (r, n) -> {
            String reason = reason(r.getString("status"), r.getBoolean("verified"),
                    r.getString("collected_as"), r.getString("payment_method"), "RECEIVED".equals(r.getString("cash_handover")));
            return new Evidence(receiptId, null, uuid(r.getString("hold_id")), uuid(r.getString("room_id")),
                    uuid(r.getString("property_id")), uuid(r.getString("customer_id")),
                    r.getLong("amount"), r.getString("status"), reason == null, reason);
        }, receiptId.toString());
        var topup = jdbc.query("""
                SELECT * FROM contract_deposit_topups WHERE id = ?
                """, (r, n) -> {
                    boolean verified = "OWNER_VERIFIED".equals(r.getString("status"))
                            && r.getTimestamp("verified_at") != null && r.getString("verified_by") != null;
                    // Existing top-up API is OWNER-only; no STAFF top-up workflow exists.
                    return new Evidence(receiptId, uuid(r.getString("contract_id")), uuid(r.getString("hold_id")),
                            uuid(r.getString("room_id")), uuid(r.getString("property_id")),
                            uuid(r.getString("customer_id")), r.getLong("amount"), r.getString("status"),
                            verified, verified ? null : "NOT_OWNER_VERIFIED");
                }, receiptId.toString());
        if (base.size() + topup.size() != 1) {
            throw new ResponseStatusException(base.isEmpty() && topup.isEmpty() ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT,
                    "DEPOSIT_RECEIPT_NOT_UNIQUE_OR_MISSING");
        }
        return base.isEmpty() ? topup.getFirst() : base.getFirst();
    }

    @Transactional(readOnly = true)
    public HoldApprovalEvidence forHoldApproval(UUID holdId) {
        // Fetch the base receipt, customer confirmation, custody and allocation in one snapshot.
        // Contract top-ups are deliberately outside this query.
        return jdbc.query(BASE_RECEIPT_EVIDENCE + " WHERE r.hold_id = ?", (r, n) -> {
            String status = r.getString("status");
            String method = r.getString("payment_method");
            long amount = r.getLong("amount");
            String reference = r.getString("receipt_code");
            var reason = approvalReason(status, r.getBoolean("verified"), r.getString("collected_as"), method,
                    r.getBoolean("customer_confirmed"), r.getString("cash_handover"),
                    r.getBoolean("allocated"), amount, reference);
            return new HoldApprovalEvidence(uuid(r.getString("id")), reference,
                    uuid(r.getString("hold_id")), uuid(r.getString("property_id")), uuid(r.getString("room_id")),
                    uuid(r.getString("customer_id")), amount, status, reason == HoldReason.ELIGIBLE, reason);
        }, holdId.toString()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "HOLD_DEPOSIT_NOT_FOUND"));
    }

    private static HoldReason approvalReason(String status, boolean verified, String role, String method,
                                             boolean customerConfirmed, String custody, boolean allocated,
                                             long amount, String reference) {
        if (amount <= 0 || allocated || reference == null || reference.isBlank()
                || !reference.equals(reference.trim()) || reference.length() > 100
                || !("CASH".equals(method) || "BANK_TRANSFER".equals(method))
                || !("OWNER_VERIFIED".equals(status) || "REPORTED".equals(status) || "CUSTOMER_CONFIRMED".equals(status))) {
            return HoldReason.RECEIPT_NOT_USABLE;
        }
        if (!"OWNER_VERIFIED".equals(status) || !verified) return HoldReason.RECEIPT_NOT_OWNER_VERIFIED;
        if (!("OWNER".equals(role) || "STAFF".equals(role))) return HoldReason.UNKNOWN_COLLECTOR_ROLE;
        if ("CASH".equals(method)) {
            if (!customerConfirmed) return HoldReason.CUSTOMER_CONFIRMATION_REQUIRED;
            if ("STAFF".equals(role)) {
                if (custody == null) return HoldReason.CASH_HANDOVER_REQUIRED;
                if (!"RECEIVED".equals(custody)) return HoldReason.CASH_HANDOVER_NOT_RECONCILED;
            }
        }
        return HoldReason.ELIGIBLE;
    }

    static String reason(String status, boolean verified, String role, String method, boolean handedOver) {
        if (!"OWNER_VERIFIED".equals(status) || !verified) return "NOT_OWNER_VERIFIED";
        if (!("OWNER".equals(role) || "STAFF".equals(role))) return "UNKNOWN_COLLECTOR_ROLE";
        if (!("CASH".equals(method) || "BANK_TRANSFER".equals(method))) return "UNKNOWN_PAYMENT_METHOD";
        if ("STAFF".equals(role) && "CASH".equals(method) && !handedOver) return "WAITING_CASH_HANDOVER";
        return null;
    }

    private static UUID uuid(String value) { return value == null ? null : UUID.fromString(value); }
}