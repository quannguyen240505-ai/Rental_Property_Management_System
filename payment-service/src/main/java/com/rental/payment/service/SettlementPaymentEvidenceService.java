package com.rental.payment.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Local durable evidence. No payment provider calls and no Billing ledger writes. */
@Service
public class SettlementPaymentEvidenceService {
    public record Plan(UUID settlementId, UUID checkoutId, UUID contractId, long refundDue, long additionalDue) {}
    public enum Obligation { REFUND, ADDITIONAL }
    public enum Status { NOT_REQUIRED, PENDING, CONFIRMED, CANCELLED }
    public record Confirm(UUID operationId, Obligation obligation, Long amount, String method,
            String evidenceReference, Instant actualAt) {}
    public record ConfirmationProof(UUID id, UUID operationId, Obligation obligation, long amount,
            String method, String evidenceReference, Instant actualAt) {}
    public record Verification(UUID settlementId, UUID checkoutId, UUID contractId,
            long refundPaidAmount, long additionalPaidAmount, Status refundStatus, Status additionalPaymentStatus,
            List<String> refundEvidenceReferences, List<String> paymentEvidenceReferences, Instant verifiedAt,
            boolean cancellationFenced, UUID cancellationFenceId, boolean pendingFinancialOperations,
            boolean refundEvidenceFinalized, boolean additionalPaymentEvidenceFinalized,
            ConfirmationProof refundProof, ConfirmationProof additionalPaymentProof) {}
    private record StoredPlan(Plan plan, UUID fenceId, Instant updatedAt) {}
    private record Proof(UUID id, UUID operationId, Obligation obligation, long amount, String method,
            String reference, Instant actualAt, UUID owner) {
        ConfirmationProof confirmation() {
            return new ConfirmationProof(id, operationId, obligation, amount, method, reference, actualAt);
        }
    }
    record Outcome(long paid, Status status, List<String> references, boolean finalized) {}
    private final JdbcTemplate jdbc;

    public SettlementPaymentEvidenceService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** For the future authorized Billing command adapter only; no HTTP write route in Step 03. */
    @Transactional
    public Verification registerTrustedPlan(Plan plan) {
        if (plan == null || plan.settlementId() == null || plan.checkoutId() == null || plan.contractId() == null
                || plan.refundDue() < 0 || plan.additionalDue() < 0
                || (plan.refundDue() > 0 && plan.additionalDue() > 0)) throw bad("INVALID_PAYMENT_PLAN");
        jdbc.update("""
                INSERT INTO settlement_payment_plans(settlement_id,checkout_id,contract_id,refund_due,additional_due)
                VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE settlement_id=settlement_id
                """, plan.settlementId().toString(), plan.checkoutId().toString(), plan.contractId().toString(),
                plan.refundDue(), plan.additionalDue());
        var stored = load(plan.settlementId(), true);
        if (!plan.equals(stored.plan())) throw conflict("PAYMENT_PLAN_MISMATCH");
        return snapshot(stored, proofs(plan.settlementId()));
    }

    /** OWNER records an actual manual transfer/receipt, never a projected amount. */
    @Transactional
    public Verification confirm(UUID settlementId, Confirm request, Authentication actor) {
        UUID owner = DepositReceiptService.requireRole(actor, "OWNER");
        if (request == null || request.operationId() == null || request.obligation() == null
                || request.amount() == null || request.amount() <= 0
                || !("CASH".equals(request.method()) || "BANK_TRANSFER".equals(request.method()))
                || request.evidenceReference() == null || request.evidenceReference().isBlank()
                || request.evidenceReference().length() > 255 || request.actualAt() == null
                || request.actualAt().isAfter(Instant.now()) || request.actualAt().isBefore(Instant.parse("2000-01-01T00:00:00Z"))) {
            throw bad("INVALID_PAYMENT_EVIDENCE");
        }
        String ref = request.evidenceReference().trim();
        Instant actual = request.actualAt().truncatedTo(ChronoUnit.MICROS);
        var stored = load(settlementId, true);
        var existing = proofs(settlementId);
        for (var p : existing) {
            if (p.operationId().equals(request.operationId())) {
                if (p.obligation() != request.obligation() || p.amount() != request.amount()
                        || !p.method().equals(request.method()) || !p.reference().equals(ref)
                        || !p.actualAt().equals(actual) || !p.owner().equals(owner)) throw conflict("OPERATION_ID_REUSED");
                return snapshot(stored, existing);
            }
            if (p.obligation() == request.obligation()) throw conflict("OBLIGATION_ALREADY_CONFIRMED");
        }
        long due = request.obligation() == Obligation.REFUND ? stored.plan().refundDue() : stored.plan().additionalDue();
        if (stored.fenceId() != null || due != request.amount()) throw conflict("PAYMENT_PLAN_FENCED_OR_AMOUNT_MISMATCH");
        try {
            jdbc.update("""
                    INSERT INTO settlement_payment_evidence(id,settlement_id,operation_id,obligation,amount,
                        method,evidence_reference,actual_at,confirmed_by)
                    VALUES (?,?,?,?,?,?,?,?,?)
                    """, UUID.randomUUID().toString(), settlementId.toString(), request.operationId().toString(),
                    request.obligation().name(), due, request.method(), ref, LocalDateTime.ofInstant(actual, ZoneOffset.UTC), owner.toString());
        } catch (DuplicateKeyException ex) { throw conflict("PAYMENT_EVIDENCE_OR_OPERATION_REUSED"); }
        jdbc.update("UPDATE settlement_payment_plans SET updated_at=UTC_TIMESTAMP(6) WHERE settlement_id=?", settlementId.toString());
        return snapshot(load(settlementId, true), proofs(settlementId));
    }

    /** Atomically create a cancelled plan when no Payment plan has been registered yet. */
    @Transactional
    public Verification fenceTrustedPlan(Plan plan,UUID fenceId) {
        if(plan==null||plan.settlementId()==null||plan.checkoutId()==null||plan.contractId()==null||fenceId==null
                ||plan.refundDue()<0||plan.additionalDue()<0||(plan.refundDue()>0&&plan.additionalDue()>0))throw bad("INVALID_PAYMENT_PLAN");
        jdbc.update("""
                INSERT INTO settlement_payment_plans(settlement_id,checkout_id,contract_id,refund_due,additional_due,cancellation_fence_id)
                VALUES (?,?,?,?,?,?) ON DUPLICATE KEY UPDATE settlement_id=settlement_id
                """,plan.settlementId().toString(),plan.checkoutId().toString(),plan.contractId().toString(),plan.refundDue(),plan.additionalDue(),fenceId.toString());
        if(!plan.equals(load(plan.settlementId(),true).plan()))throw conflict("PAYMENT_PLAN_MISMATCH");
        return fenceTrustedCancellation(plan.settlementId(),fenceId);
    }

    /** A trusted Billing command must provide the shared fence ID. */
    @Transactional
    public Verification fenceTrustedCancellation(UUID settlementId, UUID fenceId) {
        if (fenceId == null) throw bad("CANCELLATION_FENCE_REQUIRED");
        var stored = load(settlementId, true);
        if (stored.fenceId() != null && !fenceId.equals(stored.fenceId())) throw conflict("FENCE_ID_MISMATCH");
        if (!proofs(settlementId).isEmpty()) throw conflict("PAYMENT_ALREADY_CONFIRMED");
        if (stored.fenceId() == null) {
            jdbc.update("UPDATE settlement_payment_plans SET cancellation_fence_id=?, updated_at=UTC_TIMESTAMP(6) WHERE settlement_id=?",
                    fenceId.toString(), settlementId.toString());
        }
        return snapshot(load(settlementId, true), List.of());
    }

    @Transactional(readOnly = true)
    public Verification verification(UUID settlementId) { return snapshot(load(settlementId, false), proofs(settlementId)); }

    private StoredPlan load(UUID id, boolean lock) {
        if (id == null) throw bad("SETTLEMENT_ID_REQUIRED");
        return jdbc.query("SELECT * FROM settlement_payment_plans WHERE settlement_id=?" + (lock ? " FOR UPDATE" : ""),
                (r,n) -> new StoredPlan(new Plan(id, UUID.fromString(r.getString("checkout_id")),
                        UUID.fromString(r.getString("contract_id")), r.getLong("refund_due"), r.getLong("additional_due")),
                        r.getString("cancellation_fence_id") == null ? null : UUID.fromString(r.getString("cancellation_fence_id")),
                        r.getObject("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)), id.toString())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "PAYMENT_PLAN_NOT_FOUND"));
    }

    private List<Proof> proofs(UUID id) {
        return jdbc.query("SELECT * FROM settlement_payment_evidence WHERE settlement_id=? ORDER BY obligation", (r,n) ->
                new Proof(UUID.fromString(r.getString("id")), UUID.fromString(r.getString("operation_id")),
                        Obligation.valueOf(r.getString("obligation")), r.getLong("amount"), r.getString("method"),
                        r.getString("evidence_reference"), r.getObject("actual_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        UUID.fromString(r.getString("confirmed_by"))), id.toString());
    }

    private Verification snapshot(StoredPlan stored, List<Proof> proofs) {
        var plan = stored.plan();
        var refund = proofs.stream().filter(p -> p.obligation() == Obligation.REFUND).findFirst().orElse(null);
        var additional = proofs.stream().filter(p -> p.obligation() == Obligation.ADDITIONAL).findFirst().orElse(null);
        var r = outcome(plan.refundDue(), stored.fenceId() != null, refund == null ? null : refund.amount(),
                refund == null ? null : refund.id().toString());
        var a = outcome(plan.additionalDue(), stored.fenceId() != null, additional == null ? null : additional.amount(),
                additional == null ? null : additional.id().toString());
        // This MVP stores only synchronous manual proof commits. There are no asynchronous
        // settlement Payment operations yet. Do not reuse this flag for future payOS operations.
        return new Verification(plan.settlementId(), plan.checkoutId(), plan.contractId(), r.paid(), a.paid(),
                r.status(), a.status(), r.references(), a.references(), stored.updatedAt(),
                stored.fenceId() != null, stored.fenceId(), false, r.finalized(), a.finalized(),
                refund == null ? null : refund.confirmation(), additional == null ? null : additional.confirmation());
    }

    static Outcome outcome(long due, boolean fenced, Long paid, String reference) {
        if (due < 0 || (paid == null) != (reference == null)) throw conflict("INVALID_STORED_PAYMENT_EVIDENCE");
        if (paid != null) {
            if (fenced || due <= 0 || paid != due || reference.isBlank()) throw conflict("INVALID_STORED_PAYMENT_EVIDENCE");
            return new Outcome(paid, Status.CONFIRMED, List.of(reference), true);
        }
        if (due == 0) return new Outcome(0, Status.NOT_REQUIRED, List.of(), true);
        if (fenced) return new Outcome(0, Status.CANCELLED, List.of(), true);
        return new Outcome(0, Status.PENDING, List.of(), false);
    }
    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason); }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
}
