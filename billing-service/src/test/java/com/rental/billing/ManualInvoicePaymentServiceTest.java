package com.rental.billing;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.entity.*;
import com.rental.billing.repository.*;
import com.rental.billing.service.ManualInvoicePaymentService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManualInvoicePaymentServiceTest {
    InvoiceRepository invoices;InvoiceLineRepository lines;JdbcTemplate jdbc;ManualInvoicePaymentService service;
    Invoice invoice;UUID id,key,owner;
    @BeforeEach void setup(){
        invoices=mock(InvoiceRepository.class);lines=mock(InvoiceLineRepository.class);jdbc=mock(JdbcTemplate.class);
        service=new ManualInvoicePaymentService(invoices,lines,jdbc);key=UUID.randomUUID();owner=UUID.randomUUID();
        invoice=new Invoice(UUID.randomUUID().toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),"2026-12",LocalDate.now().plusDays(30),2550000L,owner.toString());
        invoice.issue(LocalDate.now());id=UUID.fromString(invoice.getId());
        when(invoices.findByIdForUpdate(id.toString())).thenReturn(Optional.of(invoice));
        when(lines.findByInvoice_IdOrderByIdAsc(id.toString())).thenReturn(List.of());
    }
    Authentication auth(String role){return new UsernamePasswordAuthenticationToken(owner.toString(),null,List.of(new SimpleGrantedAuthority("ROLE_"+role)));}
    ManualInvoicePaymentService.Request request(long amount){return new ManualInvoicePaymentService.Request(amount,ManualInvoicePaymentService.Method.CASH,"cash-receipt-1",key);}
    @Test void partialAndFullPaymentsUpdateActualOutstanding(){
        var partial=service.apply(id,request(1000000),auth("OWNER"));
        assertEquals(InvoiceStatus.PARTIALLY_PAID,partial.status());assertEquals(1550000L,partial.outstandingAmount());
        var full=service.apply(id,new ManualInvoicePaymentService.Request(1550000L,ManualInvoicePaymentService.Method.BANK_TRANSFER,"bank-2",UUID.randomUUID()),auth("OWNER"));
        assertEquals(InvoiceStatus.PAID,full.status());assertEquals(0L,full.outstandingAmount());assertEquals(2550000L,full.paidAmount());
        verify(invoices,times(2)).findByIdForUpdate(id.toString());verify(invoices,times(2)).flush();
    }
    @Test void sameRetryReturnsCurrentInvoiceWithoutAddingMoneyAgain(){
        invoice.applyManualPayment(1000000);
        when(jdbc.queryForList(anyString(),eq(key.toString()))).thenReturn(List.of(Map.of(
                "invoice_id",id.toString(),"amount",1000000L,"manual_method","CASH","manual_reference","cash-receipt-1","applied_by",owner.toString())));
        assertEquals(1000000L,service.apply(id,request(1000000),auth("OWNER")).paidAmount());
        verify(invoices,never()).flush();verify(jdbc,never()).update(anyString(),any(Object[].class));
    }
    @Test void changedRetryCannotBeReused(){
        when(jdbc.queryForList(anyString(),eq(key.toString()))).thenReturn(List.of(Map.of("invoice_id",id.toString(),"amount",500000L)));
        assertEquals("IDEMPOTENCY_KEY_REUSED",assertThrows(ResponseStatusException.class,
                ()->service.apply(id,request(1000000),auth("OWNER"))).getReason());assertEquals(0L,invoice.getPaidAmount());
    }
    @Test void cannotOverpayOrPayADraft(){
        assertThrows(ResponseStatusException.class,()->service.apply(id,request(2550001),auth("OWNER")));
        assertEquals(0L,invoice.getPaidAmount());
        var draft=new Invoice("p","r","c","t","2026-12",LocalDate.now(),100L,owner.toString());
        when(invoices.findByIdForUpdate(id.toString())).thenReturn(Optional.of(draft));
        assertEquals("INVOICE_NOT_PAYABLE",assertThrows(ResponseStatusException.class,()->service.apply(id,request(1),auth("OWNER"))).getReason());
    }
    @ParameterizedTest @ValueSource(strings={"STAFF","TENANT","CUSTOMER"})
    void onlyOwnerCanRecordManualMoney(String role){
        assertEquals(403,assertThrows(ResponseStatusException.class,()->service.apply(id,request(1),auth(role))).getStatusCode().value());
        verifyNoInteractions(invoices,jdbc,lines);
    }
    @Test void duplicateReferenceFailsTheWholeTransaction(){
        when(jdbc.update(anyString(),any(Object[].class))).thenThrow(new DuplicateKeyException("duplicate"));
        assertEquals("MANUAL_PAYMENT_ALREADY_RECORDED",assertThrows(ResponseStatusException.class,
                ()->service.apply(id,request(1),auth("OWNER"))).getReason());verify(invoices,never()).flush();
    }
    @Test void lostResponseCanBeReconciledOnlyForTheMatchingInvoice() {
        invoice.applyManualPayment(1000000);
        when(jdbc.queryForList(anyString(),eq(key.toString()))).thenReturn(List.of(Map.of("invoice_id",id.toString())));
        when(invoices.findById(id.toString())).thenReturn(Optional.of(invoice));
        assertEquals(1000000L,service.findApplied(id,key,auth("OWNER")).paidAmount());
        assertEquals(404,assertThrows(ResponseStatusException.class,()->service.findApplied(UUID.randomUUID(),key,auth("OWNER"))).getStatusCode().value());
        verify(invoices,never()).flush();
    }
    @Test void tenantCannotReconcileAnOwnersPaymentKey() {
        assertEquals(403,assertThrows(ResponseStatusException.class,()->service.findApplied(id,key,auth("TENANT"))).getStatusCode().value());
        verifyNoInteractions(jdbc);
    }

}
