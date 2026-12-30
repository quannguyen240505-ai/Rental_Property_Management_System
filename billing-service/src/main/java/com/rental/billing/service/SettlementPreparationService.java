package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SettlementPreparationService {
    public enum Readiness { NOT_READY }

    public record InvoiceBalance(UUID invoiceId, long outstandingVnd) {}

    public record Preparation(UUID contractId, Readiness readiness, long recordedOutstandingVnd,
            List<InvoiceBalance> unpaidInvoices) {}

    private final JdbcTemplate jdbc;

    public SettlementPreparationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Reads committed Billing balances only. Final charges still require verified checkout inputs. */
    @Transactional(readOnly = true)
    public Preparation prepare(UUID contractId, Authentication authentication) {
        BillingAccess.owner(authentication);
        if (contractId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CONTRACT_ID_REQUIRED");
        }

        try {
            var balances = jdbc.query("""
                    SELECT id, total_amount - paid_amount AS outstanding
                    FROM invoices
                    WHERE contract_id = ? AND status IN ('ISSUED','PARTIALLY_PAID','OVERDUE')
                        AND total_amount > paid_amount
                    ORDER BY id
                    """, (row, index) -> new InvoiceBalance(UUID.fromString(row.getString("id")),
                    row.getBigDecimal("outstanding").longValueExact()), contractId.toString());
            long total = balances.stream().mapToLong(InvoiceBalance::outstandingVnd).reduce(0L, Math::addExact);
            return new Preparation(contractId, Readiness.NOT_READY, total, List.copyOf(balances));
        } catch (ArithmeticException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SETTLEMENT_OUTSTANDING_OVERFLOW");
        }
    }
}
