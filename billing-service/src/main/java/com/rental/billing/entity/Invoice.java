package com.rental.billing.entity;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import jakarta.persistence.*;

@Entity
@Table(name = "invoices")
public class Invoice {

    private static final int PAYMENT_TERM_DAYS = 5;

    public static LocalDate businessDate() {
        return businessDate(Instant.now());
    }

    public static LocalDate businessDate(Instant instant) {
        return instant.atZone(ZoneId.of("Asia/Ho_Chi_Minh")).toLocalDate();
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "property_id", nullable = false, length = 36)
    private String propertyId;

    @Column(name = "room_id", nullable = false, length = 36)
    private String roomId;

    @Column(name = "contract_id", nullable = false, length = 36)
    private String contractId;

    @Column(name = "tenant_user_id", nullable = false, length = 36)
    private String tenantUserId;

    @Column(name = "billing_period",
            columnDefinition = "CHAR(7)")
    private String billingPeriod;

    @Column(name = "rental_period_number", updatable = false)
    private Integer rentalPeriodNumber;

    @Column(name = "replaces_invoice_id", length = 36, updatable = false)
    private String replacesInvoiceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private InvoiceStatus status = InvoiceStatus.DRAFT;

    @Column(name = "issue_date")
    private LocalDate issueDate;

    @Column(name = "due_date")
    private LocalDate dueDate;

    @Column(name = "original_due_date")
    private LocalDate originalDueDate;

    @Column(name = "cancelled_by", length = 36)
    private String cancelledBy;

    @Column(name = "cancelled_at")
    private LocalDateTime cancelledAt;

    @Column(name = "cancellation_reason", length = 500)
    private String cancellationReason;

    @Column(name = "total_amount", nullable = false)
    private Long totalAmount = 0L;

    @Column(name = "paid_amount", nullable = false)
    private Long paidAmount = 0L;

    @Column(name = "created_by", nullable = false, length = 36)
    private String createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    protected Invoice() {
    }

    public Invoice(
            String propertyId,
            String roomId,
            String contractId,
            String tenantUserId,
            String billingPeriod,
            Long totalAmount,
            String createdBy) {
        this(propertyId, roomId, contractId, tenantUserId, billingPeriod, totalAmount, createdBy, null);
    }

    public Invoice(String propertyId, String roomId, String contractId, String tenantUserId,
            String billingPeriod, Long totalAmount, String createdBy, String replacesInvoiceId) {

        if (totalAmount == null || totalAmount < 0) {
            throw new IllegalArgumentException(
                    "Tổng tiền phải là số không âm");
        }

        this.id = UUID.randomUUID().toString();
        this.propertyId = propertyId;
        this.roomId = roomId;
        this.contractId = contractId;
        this.tenantUserId = tenantUserId;
        this.billingPeriod = billingPeriod;
        this.totalAmount = totalAmount;
        this.createdBy = createdBy;
        this.replacesInvoiceId = replacesInvoiceId;
    }

    public static Invoice rentalDraft(String propertyId, String roomId, String contractId, String tenantUserId,
            int periodNumber, long rentAmount, String createdBy, String replacesInvoiceId) {
        var invoice = new Invoice(propertyId, roomId, contractId, tenantUserId, null, rentAmount, createdBy,
                replacesInvoiceId);
        invoice.rentalPeriodNumber = periodNumber;
        return invoice;
    }

    public Integer getRentalPeriodNumber() {
        return rentalPeriodNumber;
    }

    public String getReplacesInvoiceId() {
        return replacesInvoiceId;
    }
    public void issue(LocalDate date) {
        if (status != InvoiceStatus.DRAFT) {
            throw new IllegalStateException(
                    "Chỉ được phát hành hóa đơn DRAFT");
        }

        if (date == null) {
            throw new IllegalArgumentException(
                    "Ngày phát hành không được để trống");
        }

        this.dueDate = date.plusDays(PAYMENT_TERM_DAYS);
        this.originalDueDate = dueDate;
        this.issueDate = date;
        this.status = InvoiceStatus.ISSUED;
    }

    public void cancel(String actor, String reason) {
        if (status != InvoiceStatus.DRAFT || issueDate != null || paidAmount != 0) {
            throw new IllegalStateException("INVOICE_NOT_CANCELLABLE");
        }
        status = InvoiceStatus.CANCELLED;
        cancelledBy = actor;
        cancelledAt = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        cancellationReason = reason;
    }

    public InvoiceStatus statusOn(LocalDate date) {
        if ((status == InvoiceStatus.ISSUED || status == InvoiceStatus.PARTIALLY_PAID)
                && paidAmount < totalAmount && dueDate != null && dueDate.isBefore(date)) {
            return InvoiceStatus.OVERDUE;
        }
        return status;
    }

    public void applyPayment(long amount) {
        if (status != InvoiceStatus.ISSUED && status != InvoiceStatus.PARTIALLY_PAID && status != InvoiceStatus.OVERDUE)
            throw new IllegalStateException("INVOICE_NOT_PAYABLE");
        if (amount <= 0 || paidAmount < 0 || paidAmount > totalAmount || amount > totalAmount - paidAmount)
            throw new IllegalArgumentException("PAYMENT_EXCEEDS_OUTSTANDING_AMOUNT");
        paidAmount = Math.addExact(paidAmount, amount);
        status = paidAmount.equals(totalAmount) ? InvoiceStatus.PAID : InvoiceStatus.PARTIALLY_PAID;
    }

    @PrePersist
    void beforeInsert() {
        LocalDateTime now = LocalDateTime.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void beforeUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getId() {
        return id;
    }

    public String getPropertyId() {
        return propertyId;
    }

    public String getRoomId() {
        return roomId;
    }

    public String getContractId() {
        return contractId;
    }

    public String getTenantUserId() {
        return tenantUserId;
    }

    public String getBillingPeriod() {
        return billingPeriod;
    }

    public InvoiceStatus getStatus() {
        return status;
    }

    public String getCancelledBy() { return cancelledBy; }

    public LocalDateTime getCancelledAt() { return cancelledAt; }

    public String getCancellationReason() { return cancellationReason; }

    public LocalDate getIssueDate() {
        return issueDate;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public LocalDate getOriginalDueDate() {
        return originalDueDate;
    }

    public boolean hasOutstandingPayment() {
        return (status == InvoiceStatus.ISSUED || status == InvoiceStatus.PARTIALLY_PAID
                || status == InvoiceStatus.OVERDUE) && paidAmount < totalAmount;
    }

    public void extendPaymentDeadline(LocalDate newDueDate) {
        if (!hasOutstandingPayment() || dueDate == null || !newDueDate.isAfter(dueDate)) {
            throw new IllegalStateException("INVALID_EXTENSION_DATE");
        }
        dueDate = newDueDate;
        // Some historical records stored OVERDUE instead of projecting it on read.
        if (status == InvoiceStatus.OVERDUE) {
            status = paidAmount == 0 ? InvoiceStatus.ISSUED : InvoiceStatus.PARTIALLY_PAID;
        }
    }

    public Long getTotalAmount() {
        return totalAmount;
    }

    public Long getPaidAmount() {
        return paidAmount;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}
