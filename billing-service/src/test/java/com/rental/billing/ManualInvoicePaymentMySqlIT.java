package com.rental.billing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.dto.*;
import com.rental.billing.entity.*;
import com.rental.billing.service.ManualInvoicePaymentService;
import static org.junit.jupiter.api.Assertions.*;

/** Real MySQL/JPA/JDBC transactions; the external contract verifier is mocked by test support. */
class ManualInvoicePaymentMySqlIT extends MySqlIntegrationTestSupport {
    @Autowired ManualInvoicePaymentService manual;
    UUID invoiceId;
    UUID tenantId;
    @Autowired com.rental.billing.service.InvoiceAccountService accounts;
    @BeforeEach void invoiceFixture() {
        tenantId=UUID.randomUUID();
        var request=new InvoiceRequest(UUID.fromString(propertyId),UUID.fromString(roomId),UUID.randomUUID(),tenantId,
                "2026-12",LocalDate.now().plusDays(30),List.of(new InvoiceLineRequest(InvoiceLineType.RENT,"IT rent",BigDecimal.ONE,1000000L)));
        invoiceId=UUID.fromString(invoices.create(request,owner).id());invoices.issue(invoiceId,owner);
    }
    @Test void concurrentSameKeyAppliesMoneyOnlyOnce() throws Exception {
        UUID key=UUID.randomUUID();
        var results=race(()->manual.apply(invoiceId,request(1000000,key,"cash-1"),owner).paidAmount(),
                ()->manual.apply(invoiceId,request(1000000,key,"cash-1"),owner).paidAmount());
        assertEquals(List.of(1000000L,1000000L),results);
        assertEquals(1L,count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?",invoiceId.toString()));
        assertEquals(InvoiceStatus.PAID,invoices.findById(invoiceId,owner).status());
        assertEquals(1000000L,manual.findApplied(invoiceId,key,owner).paidAmount());
        assertThrows(ResponseStatusException.class,()->manual.findApplied(UUID.randomUUID(),key,owner));
    }
    @Test void concurrentDifferentKeysCannotOverpay() throws Exception {
        var results=race(()->status(700000,UUID.randomUUID(),"cash-a"),()->status(700000,UUID.randomUUID(),"cash-b"));
        assertEquals(1L,results.stream().filter("APPLIED"::equals).count());
        assertEquals(1L,results.stream().filter("CONFLICT"::equals).count());
        assertEquals(700000L,invoices.findById(invoiceId,owner).paidAmount());
    }
    @Test void duplicateBankReferenceRollsBackDirtyInvoiceAndLedgerTogether() {
        manual.apply(invoiceId,new ManualInvoicePaymentService.Request(400000L,ManualInvoicePaymentService.Method.BANK_TRANSFER,"bank-same",UUID.randomUUID()),owner);
        assertThrows(ResponseStatusException.class,()->manual.apply(invoiceId,new ManualInvoicePaymentService.Request(400000L,ManualInvoicePaymentService.Method.BANK_TRANSFER,"bank-same",UUID.randomUUID()),owner));
        assertEquals(400000L,invoices.findById(invoiceId,owner).paidAmount());
        assertEquals(1L,count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?",invoiceId.toString()));
    }
    @Test void personalDebtTotalsReflectPaymentsAndNeverIncludeAnotherTenant() {
        var tenant=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(tenantId.toString(),null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_TENANT")));
        manual.apply(invoiceId,request(400000,UUID.randomUUID(),"partial"),owner);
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
        manual.apply(invoiceId, request(250000, UUID.randomUUID(), "cash-receipt"), owner);
        manual.apply(invoiceId, new ManualInvoicePaymentService.Request(
                400000L, ManualInvoicePaymentService.Method.BANK_TRANSFER, "bank-ref", UUID.randomUUID()), owner);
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
        assertEquals(650000L, tenantRows.stream().mapToLong(row -> row.amount()).sum());
        assertEquals(2L, count("SELECT COUNT(*) FROM payment_applications WHERE invoice_id=?", invoiceId.toString()));
        assertEquals(650000L, invoices.findById(invoiceId, owner).paidAmount());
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
