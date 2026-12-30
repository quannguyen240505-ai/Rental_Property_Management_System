package com.rental.billing.service;

import org.springframework.jdbc.core.JdbcTemplate;

/** Serialize new invoice creation against settlement start. Existing invoice writers share invoice row locks. */
final class SettlementInvoiceFence {
    private SettlementInvoiceFence() {}
    static void lockContract(JdbcTemplate jdbc, String contractId) {
        jdbc.update("INSERT INTO billing_settlement_contract_locks(contract_id) VALUES (?) ON DUPLICATE KEY UPDATE contract_id=contract_id", contractId);
    }
    static boolean active(JdbcTemplate jdbc, String contractId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM billing_settlements WHERE contract_id=?
                AND (status IN ('PROCESSING','READY_FOR_COMPLETION','COMPLETED') OR EXISTS
                    (SELECT 1 FROM billing_settlement_terminal_operations t WHERE t.settlement_id=billing_settlements.id
                        AND t.kind='CANCEL' AND t.finished_at IS NULL)))
                """, Boolean.class, contractId));
    }
    static void requireOpen(JdbcTemplate jdbc, String contractId) {
        if (active(jdbc, contractId)) throw SettlementDraftService.conflict("CONTRACT_SETTLEMENT_IN_PROGRESS");
    }
    static void requireNoPending(JdbcTemplate jdbc, String id) {
        if (pending(jdbc,id)) throw SettlementDraftService.conflict("INVOICE_RECONCILIATION_REQUIRED");
    }
    static boolean pending(JdbcTemplate jdbc,String id) {
        return InvoicePaymentReservationService.activeReservation(jdbc, id).isPresent() || Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM invoice_payment_collections WHERE invoice_id=? AND status<>'APPLIED')
                    OR EXISTS(SELECT 1 FROM manual_payment_reconciliation WHERE invoice_id=?)
                    OR EXISTS(SELECT 1 FROM billing_online_payment_reconciliation WHERE invoice_id=? AND status='OPEN')
                """, Boolean.class, id,id,id));
    }
}