package com.rental.billing.service;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import com.rental.billing.dto.ContractBillingContext;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SettlementApprovalServiceTest {
    @Test void refundUsesDepositAfterDebtAndDeductions() {
        assertEquals(new SettlementApprovalService.Amounts(800,200,2000,0),
                SettlementApprovalService.allocate(800,200,3000));
    }
    @Test void shortfallIsCollectedAfterDepositOffset() {
        assertEquals(new SettlementApprovalService.Amounts(1000,0,0,700),
                SettlementApprovalService.allocate(1500,200,1000));
    }
    @Test void depositPaysDebtFirstThenDeductions() {
        assertEquals(new SettlementApprovalService.Amounts(800,200,0,100),
                SettlementApprovalService.allocate(800,300,1000));
    }
    @Test void pendingStaffCashBlocksApprovalWithoutDemandingNewCollection() {
        checkReceipt(false, false, false);
    }
    @Test void wrongBaseReceiptCustomerCannotBeApproved() { checkReceipt(false, true, true); }
    @Test void wrongTopupCustomerCannotBeApproved() { checkReceipt(true, true, true); }
    @Test void matchingBaseReceiptCustomerCanBePreviewed() { checkReceipt(false, false, true); }
    @Test void matchingTopupCustomerCanBePreviewed() { checkReceipt(true, false, true); }
    private void checkReceipt(boolean topup, boolean wrongCustomer, boolean eligible) {
        var drafts = mock(SettlementDraftStore.class);
        var store = mock(SettlementApprovalStore.class);
        var rental = mock(RentalSettlementClient.class);
        var payment = mock(PaymentSettlementClient.class);
        var contexts = mock(RentalBillingContextClient.class);
        var owner = UUID.randomUUID(); var tenant = UUID.randomUUID();
        var contract = UUID.randomUUID(); var checkout = UUID.randomUUID();
        var property = UUID.randomUUID(); var room = UUID.randomUUID();
        var settlement = UUID.randomUUID(); var invoice = UUID.randomUUID(); var receipt = UUID.randomUUID();
        var date = LocalDate.of(2026,12,14);
        var actor = new TestingAuthenticationToken(owner.toString(), "", "ROLE_OWNER");
        var draft = new SettlementDraftService.Draft(settlement,contract,checkout,room,property,tenant,date,"DRAFT",
                1,4,800,3000,0,List.of(),"PENDING");
        when(drafts.get(checkout)).thenReturn(draft);
        when(rental.checkout(contract)).thenReturn(new RentalSettlementClient.CheckoutContext(checkout,contract,room,property,
                tenant,date.toString(),false,"ACTIVE","2026-12-14T09:00:00"));
        when(store.invoices(contract,false)).thenReturn(List.of(new SettlementApprovalStore.InvoiceBalance(invoice,"ISSUED",
                property,room,tenant,1,800,0,"fingerprint")));
        when(contexts.fetch(contract,room,property,1,actor)).thenReturn(new ContractBillingContext(contract,property,room,tenant,
                "ACTIVE",date.minusDays(13),date.plusMonths(1),1,date.minusDays(13),date.plusDays(17),date,800L,1,List.of(),"fingerprint"));
        when(rental.balance(contract)).thenReturn(new RentalSettlementClient.DepositBalance(contract,4L,"VND",3000L,0L,0L,0L,3000L,
                List.of(new RentalSettlementClient.ReceiptBalance(receipt,3000L,3000L))));
        when(payment.deposit(receipt)).thenReturn(new PaymentSettlementClient.Evidence(receipt,topup?contract:null,UUID.randomUUID(),room,property,
                wrongCustomer?UUID.randomUUID():tenant,3000L,"OWNER_VERIFIED",eligible,eligible?null:"WAITING_CASH_HANDOVER"));
        var service = new SettlementApprovalService(drafts,store,rental,payment,contexts);
        if (wrongCustomer) {
            var rejected = assertThrows(ResponseStatusException.class, () -> service.preview(checkout,invoice,actor));
            assertEquals(org.springframework.http.HttpStatus.CONFLICT, rejected.getStatusCode());
            assertEquals("DEPOSIT_EVIDENCE_MISMATCH", rejected.getReason());
            var approvalRejected = assertThrows(ResponseStatusException.class, () -> service.approve(
                    new SettlementApprovalService.ApprovalRequest(checkout,invoice,1L,"ignored",true),actor));
            assertEquals("DEPOSIT_EVIDENCE_MISMATCH", approvalRejected.getReason());
            verify(store,never()).approve(any(),anyString());
            return;
        }
        var preview = service.preview(checkout,invoice,actor);
        if (eligible) {
            assertTrue(preview.approvalAllowed());
            assertEquals(3000L, preview.plan().eligibleDepositAmount());
            assertEquals(List.of(new RentalSettlementClient.ReceiptAllocation(receipt,3000)), preview.plan().receipts());
            assertTrue(preview.plan().blockedReceipts().isEmpty());
            return;
        }
        assertFalse(preview.approvalAllowed());
        assertEquals(0,preview.plan().eligibleDepositAmount());
        assertEquals("WAITING_CASH_HANDOVER",preview.plan().blockedReceipts().getFirst().reason());
        assertThrows(ResponseStatusException.class, () -> service.approve(new SettlementApprovalService.ApprovalRequest(
                checkout,invoice,1L,preview.planFingerprint(),true),actor));
        verify(store,never()).approve(any(),anyString());
    }
    @Test void noDepositAndInvalidAmounts() {
        assertEquals(new SettlementApprovalService.Amounts(0,0,0,500),
                SettlementApprovalService.allocate(500,0,0));
        assertThrows(IllegalArgumentException.class, () -> SettlementApprovalService.allocate(1,2,-1));
    }
}