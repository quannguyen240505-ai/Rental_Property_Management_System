package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceStatus;

class InvoiceIssueTest {

    private final LocalDate issueDate = LocalDate.of(2026, 12, 4);

    private Invoice draft(long amount) {
        return new Invoice("property", "room", "contract", "tenant", "2026-11", amount, "owner");
    }

    @ParameterizedTest
    @CsvSource({
        "2026-12-04, 2026-12-09",
        "2026-11-28, 2026-12-03",
        "2026-12-29, 2027-01-03",
        "2027-02-24, 2027-03-01",
        "2028-02-24, 2028-02-29"
    })
    void calculatesFiveCalendarDaysAtIssue(LocalDate issued, LocalDate due) {
        Invoice invoice = draft(100L);
        assertNull(invoice.getIssueDate());
        assertNull(invoice.getDueDate());

        invoice.issue(issued);

        assertEquals(issued, invoice.getIssueDate());
        assertEquals(due, invoice.getDueDate());
        assertEquals(100L, invoice.getTotalAmount());
        assertEquals(0L, invoice.getPaidAmount());
    }

    @Test
    void existingDraftStartsItsTermOnlyAtIssue() {
        Invoice invoice = draft(100L);
        ReflectionTestUtils.setField(invoice, "createdAt", issueDate.minusDays(20).atStartOfDay());
        ReflectionTestUtils.setField(invoice, "dueDate", issueDate.minusDays(10));
        assertNull(InvoiceResponse.fromEntity(invoice, List.of()).dueDate());

        invoice.issue(issueDate);
        assertEquals(issueDate.plusDays(5), invoice.getDueDate());
        assertThrows(IllegalStateException.class, () -> invoice.issue(issueDate.plusDays(1)));
        assertEquals(issueDate, invoice.getIssueDate());
        assertEquals(issueDate.plusDays(5), invoice.getDueDate());
    }

    @Test
    void hoChiMinhMidnightChangesTheDueDate() {
        Invoice before = draft(100L);
        before.issue(Invoice.businessDate(Instant.parse("2026-12-04T16:59:59Z")));
        Invoice after = draft(100L);
        after.issue(Invoice.businessDate(Instant.parse("2026-12-04T17:00:00Z")));

        assertEquals(LocalDate.of(2026, 12, 9), before.getDueDate());
        assertEquals(LocalDate.of(2026, 12, 10), after.getDueDate());
    }

    @Test
    void derivesOverdueOnlyAfterDueDateAndOnlyWithDebt() {
        LocalDate dueDate = issueDate.plusDays(5);
        LocalDate after = dueDate.plusDays(1);
        Invoice pending = draft(100L);
        assertEquals(InvoiceStatus.DRAFT, pending.statusOn(after));
        pending.cancel("owner", "Invalid draft");
        assertEquals(InvoiceStatus.CANCELLED, pending.statusOn(after));

        Invoice issued = draft(100L);
        issued.issue(issueDate);
        assertEquals(InvoiceStatus.ISSUED, issued.statusOn(dueDate));
        assertEquals(InvoiceStatus.OVERDUE, issued.statusOn(after));
        issued.applyManualPayment(40L);
        assertEquals(InvoiceStatus.PARTIALLY_PAID, issued.statusOn(dueDate));
        assertEquals(InvoiceStatus.OVERDUE, issued.statusOn(after));
        issued.applyManualPayment(60L);
        assertEquals(InvoiceStatus.PAID, issued.statusOn(after));

        Invoice zeroBalance = draft(0L);
        zeroBalance.issue(issueDate);
        assertEquals(InvoiceStatus.ISSUED, zeroBalance.statusOn(after));
    }
}
