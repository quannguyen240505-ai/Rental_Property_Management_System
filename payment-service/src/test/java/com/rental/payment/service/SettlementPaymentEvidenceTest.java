package com.rental.payment.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SettlementPaymentEvidenceTest {
    @Test void staffCashRequiresOwnerReceiptAndHandover() {
        assertEquals("WAITING_CASH_HANDOVER", SettlementDepositEvidenceService.reason("OWNER_VERIFIED",true,"STAFF","CASH",false));
        assertNull(SettlementDepositEvidenceService.reason("OWNER_VERIFIED",true,"STAFF","CASH",true));
        assertEquals("NOT_OWNER_VERIFIED", SettlementDepositEvidenceService.reason("REPORTED",false,"STAFF","CASH",true));
        assertEquals("UNKNOWN_COLLECTOR_ROLE", SettlementDepositEvidenceService.reason("OWNER_VERIFIED",true,null,"CASH",true));
    }
    @Test void ownerCashAndVerifiedBankTransferDoNotRequireCashHandover() {
        assertNull(SettlementDepositEvidenceService.reason("OWNER_VERIFIED",true,"OWNER","CASH",false));
        assertNull(SettlementDepositEvidenceService.reason("OWNER_VERIFIED",true,"STAFF","BANK_TRANSFER",false));
    }
    @Test void missingProofIsNeverConfirmed() {
        var o = SettlementPaymentEvidenceService.outcome(100,false,null,null);
        assertEquals(SettlementPaymentEvidenceService.Status.PENDING,o.status());
        assertFalse(o.finalized()); assertEquals(0,o.paid());
    }
    @Test void zeroObligationAndCommittedCancellationAreFinal() {
        var z = SettlementPaymentEvidenceService.outcome(0,false,null,null);
        assertEquals(SettlementPaymentEvidenceService.Status.NOT_REQUIRED,z.status()); assertTrue(z.finalized());
        var c = SettlementPaymentEvidenceService.outcome(100,true,null,null);
        assertEquals(SettlementPaymentEvidenceService.Status.CANCELLED,c.status()); assertTrue(c.finalized());
    }
    @Test void proofMustMatchEntireManualObligationAndCannotBeFenced() {
        var r = SettlementPaymentEvidenceService.outcome(100,false,100L,"evidence-id");
        assertEquals(SettlementPaymentEvidenceService.Status.CONFIRMED,r.status()); assertTrue(r.finalized());
        assertThrows(RuntimeException.class,() -> SettlementPaymentEvidenceService.outcome(100,false,99L,"evidence-id"));
        assertThrows(RuntimeException.class,() -> SettlementPaymentEvidenceService.outcome(100,true,100L,"evidence-id"));
    }
}