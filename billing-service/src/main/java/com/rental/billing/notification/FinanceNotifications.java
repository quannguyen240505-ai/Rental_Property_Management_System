package com.rental.billing.notification;

import com.rental.billing.entity.Invoice;
import com.rental.billing.service.PaymentExtensionService.Extension;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class FinanceNotifications {
    private final NotificationOutbox outbox;

    public FinanceNotifications(NotificationOutbox outbox) {
        this.outbox = outbox;
    }

    public void invoiceIssued(Invoice invoice) {
        enqueue(invoice, BillingNotification.EventType.INVOICE_ISSUED, "invoice:" + invoice.getId(),
                "Hóa đơn mới", "Hóa đơn tiền thuê của bạn đã được phát hành.");
    }

    public void paymentApplied(Invoice invoice, String paymentSource, UUID paymentId) {
        enqueue(invoice, BillingNotification.EventType.PAYMENT_SUCCEEDED, paymentSource + ":" + paymentId,
                "Đã ghi nhận thanh toán", "Khoản thanh toán của bạn đã được ghi nhận vào hóa đơn.");
    }

    public void extensionRequested(Invoice invoice, Extension extension, UUID ownerId) {
        enqueueExtension(invoice, extension, BillingNotification.EventType.INVOICE_EXTENSION_REQUESTED,
                ownerId, extension.createdAt());
    }

    public void extensionResolved(Invoice invoice, Extension extension) {
        enqueueExtension(invoice, extension, BillingNotification.EventType.INVOICE_EXTENSION_RESOLVED,
                extension.tenantUserId(), extension.reviewedAt());
    }

    private void enqueueExtension(Invoice invoice, Extension extension, BillingNotification.EventType type,
            UUID recipient, Instant occurredAt) {
        var payload = new BillingNotification.ExtensionPayload(extension.id(), extension.status().name(),
                invoice.getOriginalDueDate(), extension.dueDateBeforeRequest(), extension.requestedDueDate(),
                invoice.getDueDate(), extension.createdAt().toString(),
                extension.reviewedAt() == null ? null : extension.reviewedAt().toString());
        enqueue(extension.invoiceId(), type, "extension:" + extension.id(), recipient, occurredAt, payload);
    }

    private void enqueue(Invoice invoice, BillingNotification.EventType type, String source, String title,
            String message) {
        String tenantUserId = invoice.getTenantUserId();
        if (tenantUserId == null || !tenantUserId.matches(
                "(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) {
            // Some legacy invoices have no Auth account UUID. Their financial operations still apply.
            return;
        }
        UUID recipient = UUID.fromString(tenantUserId);
        enqueue(UUID.fromString(invoice.getId()), type, source, recipient, Instant.now(),
                new BillingNotification.Payload(title, message));
    }

    private void enqueue(UUID invoiceId, BillingNotification.EventType type, String source,
            UUID recipient, Instant occurredAt, BillingNotification.EventPayload payload) {
        UUID eventId = UUID.nameUUIDFromBytes(("billing:v1:" + type + ":" + invoiceId + ":" + source
                + ":" + recipient).getBytes(StandardCharsets.UTF_8));
        outbox.enqueue(new BillingNotification(1, eventId, type, occurredAt, recipient, invoiceId, payload));
    }
}
