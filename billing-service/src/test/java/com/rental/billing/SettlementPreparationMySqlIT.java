package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.SettlementPreparationService;
import com.rental.billing.service.SettlementPreparationService.InvoiceBalance;
import com.rental.billing.service.SettlementPreparationService.Readiness;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

class SettlementPreparationMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired SettlementPreparationService settlement;
    @Autowired ManualInvoicePaymentService manual;
    private final UUID contract = UUID.randomUUID();

    @Test
    void readsOnlyPublishedUnpaidBalancesOfTheContract() {
        var partial = invoice(contract, "2026-01", "PARTIALLY_PAID", 1000, 400);
        var overdue = invoice(contract, "2026-02", "OVERDUE", 100, 0);
        invoice(contract, "2026-03", "PAID", 900, 900);
        invoice(contract, "2026-04", "DRAFT", 400, 0);
        invoice(contract, "2026-05", "CANCELLED", 400, 0);
        invoice(UUID.randomUUID(), "2026-01", "ISSUED", 500, 0);

        var snapshot = settlement.prepare(contract, owner);
        assertEquals(Readiness.NOT_READY, snapshot.readiness());
        assertEquals(700, snapshot.recordedOutstandingVnd());
        assertEquals(2, snapshot.unpaidInvoices().size());
        assertTrue(snapshot.unpaidInvoices().containsAll(
                List.of(new InvoiceBalance(partial, 600), new InvoiceBalance(overdue, 100))));
        assertEquals(snapshot, settlement.prepare(contract, owner));
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id IN (?, ?)",
                partial.toString(), overdue.toString()));
    }

    @Test
    void zeroRecordedBalanceDoesNotAuthorizeSettlementAndStaffCannotReadIt() {
        var snapshot = settlement.prepare(contract, owner);
        assertEquals(0, snapshot.recordedOutstandingVnd());
        assertEquals(Readiness.NOT_READY, snapshot.readiness());
        var staff = new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_STAFF")));
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> settlement.prepare(contract, staff)).getStatusCode().value());
    }

    @Test
    void readsTheExistingLedgerBalanceAndRespectsPaymentRollback() {
        var id = invoice(contract, "2026-01", "ISSUED", 1000, 0);
        var payment = new ManualInvoicePaymentService.Request(1000L, ManualInvoicePaymentService.Method.CASH,
                "settlement-fixture", UUID.randomUUID());
        newTransaction().executeWithoutResult(status -> {
            manual.apply(id, payment, owner);
            assertEquals(0, settlement.prepare(contract, owner).recordedOutstandingVnd());
            status.setRollbackOnly();
        });
        assertEquals(1000, settlement.prepare(contract, owner).recordedOutstandingVnd());
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", id.toString()));

        manual.apply(id, payment, owner);
        assertEquals(0, settlement.prepare(contract, owner).recordedOutstandingVnd());
        assertEquals(1, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", id.toString()));
    }

    private UUID invoice(UUID contractId, String period, String status, long total, long paid) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO invoices(id,property_id,room_id,contract_id,tenant_user_id,billing_period,status,
                                     total_amount,paid_amount,created_by)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, id.toString(), propertyId, roomId, contractId.toString(), UUID.randomUUID().toString(), period,
                status, total, paid, owner.getName());
        return id;
    }
}
