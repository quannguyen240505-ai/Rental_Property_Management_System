package com.rental.billing.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLine;
import com.rental.billing.entity.InvoiceStatus;

public record InvoiceResponse(
        String id,
        String propertyId,
        String roomId,
        String contractId,
        String tenantUserId,
        String billingPeriod,
        Integer rentalPeriodNumber,
        String replacesInvoiceId,
        InvoiceStatus status,
        LocalDate issueDate,
        LocalDate dueDate,
        LocalDate originalDueDate,
        Long totalAmount,
        Long paidAmount,
        Long outstandingAmount,
        String createdBy,
        LocalDateTime createdAt,
        String cancelledBy,
        java.time.Instant cancelledAt,
        String cancellationReason,
        List<InvoiceLineResponse> lines
) {

    public static InvoiceResponse fromEntity(
            Invoice invoice,
            List<InvoiceLine> lines) {

        return new InvoiceResponse(
                invoice.getId(),
                invoice.getPropertyId(),
                invoice.getRoomId(),
                invoice.getContractId(),
                invoice.getTenantUserId(),
                invoice.getBillingPeriod(),
                invoice.getRentalPeriodNumber(),
                invoice.getReplacesInvoiceId(),
                invoice.statusOn(Invoice.businessDate()),
                invoice.getIssueDate(),
                invoice.getStatus() == InvoiceStatus.DRAFT ? null : invoice.getDueDate(),
                invoice.getStatus() == InvoiceStatus.DRAFT ? null : invoice.getOriginalDueDate(),
                invoice.getTotalAmount(),
                invoice.getPaidAmount(),
                invoice.getStatus() == InvoiceStatus.CANCELLED ? 0L : invoice.getTotalAmount() - invoice.getPaidAmount(),
                invoice.getCreatedBy(),
                invoice.getCreatedAt(),
                invoice.getCancelledBy(),
                invoice.getCancelledAt() == null ? null : invoice.getCancelledAt().toInstant(java.time.ZoneOffset.UTC),
                invoice.getCancellationReason(),
                lines.stream()
                        .map(InvoiceLineResponse::fromEntity)
                        .toList());
    }
}
