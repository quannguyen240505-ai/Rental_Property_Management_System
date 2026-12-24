package com.rental.billing;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.dto.*;
import com.rental.billing.entity.*;
import com.rental.billing.service.ManualInvoicePaymentService;
import com.rental.billing.service.PartialPaymentApprovalService;
import com.rental.billing.service.PaymentExtensionService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real MySQL/JPA/JDBC transactions; the external contract verifier is mocked by test support. */
class ManualInvoicePaymentMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired ManualInvoicePaymentService manual;
    @Autowired PartialPaymentApprovalService approvals;
    @Autowired PaymentExtensionService extensions;
    UUID invoiceId;
    UUID tenantId;
    UUID otherPropertyInvoiceId;
    @Autowired com.rental.billing.service.InvoiceAccountService accounts;
    @BeforeEach void invoiceFixture() {
        tenantId=UUID.randomUUID();
        var request=new InvoiceRequest(UUID.fromString(propertyId),UUID.fromString(roomId),UUID.randomUUID(),tenantId,
                "2026-12",List.of(new InvoiceLineRequest(InvoiceLineType.RENT,"IT rent",BigDecimal.ONE,1000000L)));
        invoiceId=UUID.fromString(seedHistoricalDraft(request,owner).id());issueHistoricalFixture(invoiceId,owner);
    }

    @AfterEach void cleanupOtherPropertyFixture() {
        if (otherPropertyInvoiceId == null || jdbc == null) return;
        deleteInvoiceNotifications(otherPropertyInvoiceId);
        jdbc.update("DELETE FROM manual_payment_request_keys WHERE invoice_id=?", otherPropertyInvoiceId.toString());
        jdbc.update("DELETE FROM payment_applications WHERE invoice_id=?", otherPropertyInvoiceId.toString());
        jdbc.update("DELETE FROM partial_payment_approvals WHERE invoice_id=?", otherPropertyInvoiceId.toString());
        jdbc.update("DELETE FROM invoice_lines WHERE invoice_id=?", otherPropertyInvoiceId.toString());
        jdbc.update("DELETE FROM invoices WHERE id=?", otherPropertyInvoiceId.toString());
    }

    @Test void authenticatedBusinessOwnerCanManageAnInvoiceInAnotherProperty() {
        UUID secondProperty = UUID.randomUUID();
        var secondRequest = new InvoiceRequest(secondProperty, UUID.randomUUID(), UUID.randomUUID(), tenantId,
                "2026-12", List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Other property", BigDecimal.ONE, 1000000L)));
        UUID secondInvoice = UUID.fromString(seedHistoricalDraft(secondRequest, owner).id());
        otherPropertyInvoiceId = secondInvoice;
        issueHistoricalFixture(secondInvoice, owner);
        assertNotEquals(propertyId, jdbc.queryForObject("SELECT property_id FROM invoices WHERE id=?", String.class,
                secondInvoice.toString()));

        UUID approval = approvals.approve(secondInvoice, UUID.randomUUID(),
                new PartialPaymentApprovalService.Request(100L, "Agreement"), owner).id();
        assertEquals(approval, approvals.list(secondInvoice, owner).getFirst().id());
        var result = manual.apply(secondInvoice, approvedReceipt(100L, approval, "second-property"), owner);
        assertEquals(100L, result.paidAmount());
        assertEquals(1L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", secondInvoice.toString()));
    }
    @Test void concurrentSameKeyAppliesMoneyOnlyOnce() throws Exception {
        UUID key=UUID.randomUUID();
        var results=race(()->manual.apply(invoiceId,request(1000000,key,"cash-1"),owner).paidAmount(),
                ()->manual.apply(invoiceId,request(1000000,key,"cash-1"),owner).paidAmount());
        assertEquals(List.of(1000000L,1000000L),results);
        assertEquals(1L,count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?",invoiceId.toString()));
        assertEquals(InvoiceStatus.PAID,invoices.findById(invoiceId,owner).status());
        assertEquals(1, notificationCount(invoiceId, "PAYMENT_SUCCEEDED"));
        assertEquals(1000000L,manual.findApplied(invoiceId,key,owner).paidAmount());
        assertThrows(ResponseStatusException.class,()->manual.findApplied(UUID.randomUUID(),key,owner));
    }
    @Test void concurrentDifferentKeysCannotOverpay() throws Exception {
        var results=race(()->status(1000000,UUID.randomUUID(),"cash-a"),()->status(1000000,UUID.randomUUID(),"cash-b"));
        assertEquals(1L,results.stream().filter("APPLIED"::equals).count());
        assertEquals(1L,results.stream().filter("CONFLICT"::equals).count());
        assertEquals(1000000L,invoices.findById(invoiceId,owner).paidAmount());
        assertEquals(1L,count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE invoice_id=?",invoiceId.toString()));
    }
    @Test void duplicateBankReferenceRollsBackDirtyInvoiceAndLedgerTogether() {
        seedHistoricalManualPayment(invoiceId, 400000, "BANK_TRANSFER", "bank-same");
        assertThrows(ResponseStatusException.class,()->manual.apply(invoiceId,new ManualInvoicePaymentService.Request(400000L,ManualInvoicePaymentService.Method.BANK_TRANSFER,"bank-same",UUID.randomUUID()),owner));
        assertEquals(400000L,invoices.findById(invoiceId,owner).paidAmount());
        assertEquals(1L,count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?",invoiceId.toString()));
    }
    @Test void ledgerInsertFailureRollsBackInvoiceAndRequestKey() {
        UUID key = UUID.randomUUID();
        jdbc.execute("""
                CREATE TRIGGER soa10c_reject_receipt BEFORE INSERT ON payment_applications FOR EACH ROW
                BEGIN
                    IF NEW.invoice_id = '%s' THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'SOA10C_TEST_FAILURE';
                    END IF;
                END
                """.formatted(invoiceId));
        try {
            var failure = assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> manual.apply(invoiceId,request(1000000,key,"failure"),owner));
            assertTrue(failure.getMostSpecificCause().getMessage().contains("SOA10C_TEST_FAILURE"));
            assertEquals(0L, invoices.findById(invoiceId,owner).paidAmount());
            assertEquals(0L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoiceId.toString()));
            assertEquals(0L, count("SELECT COUNT(*) FROM manual_payment_request_keys WHERE idempotency_key=?", key.toString()));
        } finally {
            jdbc.execute("DROP TRIGGER soa10c_reject_receipt");
        }
        assertEquals(InvoiceStatus.PAID, manual.apply(invoiceId, request(1000000,key,"failure"), owner).status());
    }

    @Test void partialReceiptIsDurableAndChangingItsPayloadConflicts() {
        UUID key = UUID.randomUUID();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", assertThrows(ResponseStatusException.class,
                    () -> manual.apply(invoiceId, request(400000,key,"partial"), owner)).getReason());
        }
        assertEquals("IDEMPOTENCY_KEY_REUSED", assertThrows(ResponseStatusException.class,
                () -> manual.apply(invoiceId, request(500000,key,"partial"), owner)).getReason());
        assertEquals(1L, count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE invoice_id=? AND reason='PARTIAL_PAYMENT_APPROVAL_REQUIRED'", invoiceId.toString()));
        assertEquals(0L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoiceId.toString()));
    }

    @Test void approvedReceiptsReduceOnlyTheirAmountsAndPreserveInvoiceHistory() {
        var initial = invoices.findById(invoiceId, owner);
        UUID first = approve(300000);
        UUID second = approve(200000);
        assertEquals(0L, invoices.findById(invoiceId, owner).paidAmount());
        assertEquals(0, count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE invoice_id=?", invoiceId.toString()));
        assertEquals(PartialPaymentApprovalService.Status.AVAILABLE,
                approvals.approve(invoiceId, first, new PartialPaymentApprovalService.Request(300000L, "Installment agreement"), owner).status());
        assertEquals("APPROVAL_ID_REUSED", assertThrows(ResponseStatusException.class,
                () -> approvals.approve(invoiceId, first, new PartialPaymentApprovalService.Request(300000L, "Changed agreement"), owner)).getReason());
        var tenant = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                tenantId.toString(), null, List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_TENANT")));
        var extension = extensions.request(invoiceId, "Need time to settle", initial.dueDate().plusDays(3), tenant);
        var receipt = approvedReceipt(300000, first, "first");
        var partial = manual.apply(invoiceId, receipt, owner);
        assertEquals(PaymentExtensionService.Status.PENDING, extensions.details(invoiceId, tenant).history().getFirst().status());
        assertEquals(InvoiceStatus.PARTIALLY_PAID, partial.status());
        assertEquals(700000, partial.outstandingAmount());
        assertEquals(partial, manual.apply(invoiceId, receipt, owner));
        assertEquals("IDEMPOTENCY_KEY_REUSED", assertThrows(ResponseStatusException.class, () ->
                manual.apply(invoiceId, new ManualInvoicePaymentService.Request(
                        receipt.amount(), receipt.paymentMethod(), receipt.reference(), receipt.idempotencyKey(), second), owner)).getReason());
        assertEquals(500000, manual.apply(invoiceId, approvedReceipt(200000, second, "second"), owner).outstandingAmount());
        var paid = manual.apply(invoiceId, request(500000, UUID.randomUUID(), "final"), owner);
        assertEquals(InvoiceStatus.PAID, paid.status());
        assertEquals(0, paid.outstandingAmount());
        assertEquals(initial.lines(), paid.lines());
        assertEquals(initial.dueDate(), paid.dueDate());
        assertEquals(initial.originalDueDate(), paid.originalDueDate());
        assertEquals(3, accounts.paymentHistory(invoiceId, owner).size());
        assertEquals(PaymentExtensionService.Status.CLOSED_PAID, extensions.history(invoiceId, tenant).stream()
                .filter(row -> row.id().equals(extension.id())).findFirst().orElseThrow().status());
        assertTrue(approvals.list(invoiceId, owner).stream().allMatch(row ->
                row.status() == PartialPaymentApprovalService.Status.USED && row.applicationId() != null));
    }

    @Test void wrongInvoiceAmountOrStaleBalanceRetainsActualReceiptOnly() {
        UUID approval = approve(700000);
        UUID other = UUID.fromString(seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                UUID.randomUUID(), tenantId, "2026-12",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Other rent", BigDecimal.ONE, 1000000L))), owner).id());
        issueHistoricalFixture(other, owner);
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", outcome(other, approvedReceipt(700000, approval, "wrong-invoice")));
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", outcome(invoiceId, approvedReceipt(600000, approval, "wrong-amount")));
        manual.apply(invoiceId, approvedReceipt(400000, approve(400000), "valid-first"), owner);
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", outcome(invoiceId, approvedReceipt(700000, approval, "stale")));
        manual.apply(invoiceId, request(600000, UUID.randomUUID(), "settle"), owner);
        assertEquals("MANUAL_PAYMENT_RECONCILIATION_REQUIRED", outcome(invoiceId, approvedReceipt(700000, approval, "paid")));
        assertEquals(4, count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE requested_approval_id=?", approval.toString()));
        assertEquals(0, count("SELECT COUNT(*) FROM payment_applications WHERE partial_approval_id=?", approval.toString()));
    }

    @Test void twoReceiptsCannotConsumeTheSameApproval() throws Exception {
        UUID approval = approve(300000);
        var results = race(() -> outcome(invoiceId, approvedReceipt(300000, approval, "concurrent-a")),
                () -> outcome(invoiceId, approvedReceipt(300000, approval, "concurrent-b")));
        assertEquals(Set.of("APPLIED", "MANUAL_PAYMENT_RECONCILIATION_REQUIRED"), new HashSet<>(results));
        assertEquals(1, count("SELECT COUNT(*) FROM payment_applications WHERE partial_approval_id=?", approval.toString()));
        assertEquals(1, count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE requested_approval_id=? AND reason='PARTIAL_PAYMENT_APPROVAL_ALREADY_USED'", approval.toString()));
    }

    @Test void lateFailureRollsBackApprovalConsumptionAndSameReceiptCanRetry() {
        UUID approval = approve(300000);
        var receipt = approvedReceipt(300000, approval, "rollback");
        jdbc.execute("""
                CREATE TRIGGER soa10c2_reject_invoice_update BEFORE UPDATE ON invoices FOR EACH ROW
                BEGIN
                    IF NEW.id = '%s' AND NEW.paid_amount > OLD.paid_amount THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'SOA10C2_TEST_FAILURE';
                    END IF;
                END
                """.formatted(invoiceId));
        try {
            assertThrows(RuntimeException.class, () -> manual.apply(invoiceId, receipt, owner));
            assertEquals(0L, invoices.findById(invoiceId, owner).paidAmount());
            assertEquals(0, count("SELECT COUNT(*) FROM manual_payment_request_keys WHERE idempotency_key=?", receipt.idempotencyKey().toString()));
            assertEquals(PartialPaymentApprovalService.Status.AVAILABLE, approvals.list(invoiceId, owner).getFirst().status());
        } finally {
            jdbc.execute("DROP TRIGGER soa10c2_reject_invoice_update");
        }
        assertEquals(300000, manual.apply(invoiceId, receipt, owner).paidAmount());
        assertEquals(PartialPaymentApprovalService.Status.USED, approvals.list(invoiceId, owner).getFirst().status());
    }

    private UUID approve(long amount) {
        return approvals.approve(invoiceId, UUID.randomUUID(),
                new PartialPaymentApprovalService.Request(amount, "Installment agreement"), owner).id();
    }

    private ManualInvoicePaymentService.Request approvedReceipt(long amount, UUID approval, String reference) {
        return new ManualInvoicePaymentService.Request(amount, ManualInvoicePaymentService.Method.CASH,
                reference, UUID.randomUUID(), approval);
    }
    @Test void oneKeyCannotCreateBothLedgerAndReconciliationAcrossInvoices() throws Exception {
        var otherRequest = new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                UUID.randomUUID(), tenantId, "2026-12",
                List.of(new InvoiceLineRequest(InvoiceLineType.RENT, "Other rent", BigDecimal.ONE, 2000000L)));
        UUID other = UUID.fromString(seedHistoricalDraft(otherRequest, owner).id());
        issueHistoricalFixture(other, owner);
        UUID key = UUID.randomUUID();
        var receipt = request(1000000, key, "shared-key");
        var outcomes = race(() -> outcome(invoiceId, receipt), () -> outcome(other, receipt));
        assertTrue(outcomes.contains("IDEMPOTENCY_KEY_REUSED"));
        assertEquals(1L, count("SELECT COUNT(*) FROM payment_applications WHERE idempotency_key=?", key.toString())
                + count("SELECT COUNT(*) FROM manual_payment_reconciliation WHERE idempotency_key=?", key.toString()));
    }

    private String outcome(UUID invoice, ManualInvoicePaymentService.Request receipt) {
        try {
            manual.apply(invoice, receipt, owner);
            return "APPLIED";
        } catch (ResponseStatusException ex) {
            assertEquals(409, ex.getStatusCode().value());
            return ex.getReason();
        }
    }
    @Test void personalDebtTotalsReflectPaymentsAndNeverIncludeAnotherTenant() {
        var tenant=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(tenantId.toString(),null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_TENANT")));
        seedHistoricalManualPayment(invoiceId, 400000, "CASH", "partial");
        var summary=accounts.debts(tenant,true);
        assertEquals(1,summary.invoiceCount());assertEquals(1000000,summary.totalAmount());
        assertEquals(400000,summary.paidAmount());assertEquals(600000,summary.outstandingAmount());
        var other=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(),null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_TENANT")));
        assertEquals(0,accounts.debts(other,true).invoiceCount());
        assertEquals(0,accounts.mine(0,20,other).totalElements());
        assertEquals(1,accounts.mine(0,20,tenant).totalElements());
    }
    @Test void historyUsesLedgerOrderAndKeepsReferencesPrivate() {
        var tenant = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                tenantId.toString(), null, List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_TENANT")));
        assertTrue(accounts.paymentHistory(invoiceId, owner).isEmpty());
        assertTrue(accounts.paymentHistory(invoiceId, tenant).isEmpty());
        seedHistoricalManualPayment(invoiceId, 250000, "CASH", "cash-receipt");
        manual.apply(invoiceId, new ManualInvoicePaymentService.Request(
                750000L, ManualInvoicePaymentService.Method.BANK_TRANSFER, "bank-ref", UUID.randomUUID()), owner);
        jdbc.update("UPDATE payment_applications SET applied_at='2026-12-01 12:00:00' WHERE invoice_id=?",
                invoiceId.toString());

        var ownerRows = accounts.paymentHistory(invoiceId, owner);
        var tenantRows = accounts.paymentHistory(invoiceId, tenant);
        var ids = ownerRows.stream().map(row -> row.id().toString()).toList();
        assertEquals(ids.stream().sorted(Comparator.reverseOrder()).toList(), ids);
        assertEquals(ownerRows.stream().map(row -> row.id()).toList(),
                tenantRows.stream().map(row -> row.id()).toList());
        assertEquals(Set.of("cash-receipt", "bank-ref"),
                Set.copyOf(ownerRows.stream().map(row -> row.reference()).toList()));
        assertEquals(Set.of("CASH", "BANK_TRANSFER"),
                Set.copyOf(tenantRows.stream().map(row -> row.paymentMethod()).toList()));
        assertTrue(tenantRows.stream().allMatch(row -> row.reference() == null));
        assertEquals(1000000L, tenantRows.stream().mapToLong(row -> row.amount()).sum());
        assertEquals(2L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoiceId.toString()));
        assertEquals(1000000L, invoices.findById(invoiceId, owner).paidAmount());
    }

    private ManualInvoicePaymentService.Request request(long amount,UUID key,String reference) {
        return new ManualInvoicePaymentService.Request(amount,ManualInvoicePaymentService.Method.CASH,reference,key);
    }
    private String status(long amount,UUID key,String reference) {
        try { manual.apply(invoiceId,request(amount,key,reference),owner);return "APPLIED"; }
        catch(ResponseStatusException ex) {if(ex.getStatusCode().value()!=409)throw ex;return "CONFLICT";}
    }
    private <T> List<T> race(Callable<T> a,Callable<T> b) throws Exception {
        var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        var x=workers.submit(()->{ready.countDown();awaitSignal(start);return a.call();});
        var y=workers.submit(()->{ready.countDown();awaitSignal(start);return b.call();});
        try {awaitSignal(ready);}finally{start.countDown();}
        return List.of(x.get(30,TimeUnit.SECONDS),y.get(30,TimeUnit.SECONDS));
    }
}
