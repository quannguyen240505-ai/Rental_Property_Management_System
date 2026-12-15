package com.rental.billing.service;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLine;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceLineRepository;
import com.rental.billing.repository.InvoiceRepository;
import com.rental.billing.notification.FinanceNotifications;

@Service
public class InvoiceService {

    private final InvoiceRepository invoiceRepository;
    private final InvoiceLineRepository lineRepository;
    private final InvoiceContractVerifier contractVerifier;

    private final MeterPropertyVerifier property;
    private final FinanceNotifications notifications;
    private final RentalInvoiceSources rentalSources;

    public InvoiceService(
            InvoiceRepository invoiceRepository,
            InvoiceLineRepository lineRepository, InvoiceContractVerifier contractVerifier,
            MeterPropertyVerifier property, FinanceNotifications notifications, RentalInvoiceSources rentalSources) {

        this.invoiceRepository = invoiceRepository;
        this.lineRepository = lineRepository;
        this.contractVerifier = contractVerifier;
        this.property = property;
        this.notifications = notifications;
        this.rentalSources = rentalSources;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InvoiceResponse create(
            InvoiceRequest request,
            Authentication authentication) {

        requireOwner(authentication);

        String createdBy = authentication.getName();

        try {
            UUID.fromString(createdBy);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "Token phải có sub là UUID người dùng");
        }

        String contractId = request.contractId().toString();

        UUID replacementSource = request.replacesInvoiceId();
        if (replacementSource != null) {
            verifyReplacementSource(replacementSource, contractId,
                    source -> request.billingPeriod().equals(source.getBillingPeriod()));
        }
        if (invoiceRepository.existsByContractIdAndBillingPeriodAndStatusNot(
                contractId, request.billingPeriod(), InvoiceStatus.CANCELLED)) {
            throw duplicateInvoice();
        }
        if (replacementSource == null
                && invoiceRepository.existsByContractIdAndBillingPeriod(contractId, request.billingPeriod())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "REPLACEMENT_SOURCE_REQUIRED");
        }

        contractVerifier.verify(request);

        Invoice invoice;
        List<InvoiceLine> lines;

        try {
            long totalAmount = 0;

            for (var line : request.lines()) {
                long amount = line.quantity()
                        .multiply(java.math.BigDecimal.valueOf(
                                line.unitPrice()))
                        .longValueExact();

                totalAmount = Math.addExact(totalAmount, amount);
            }

            invoice = new Invoice(
                    request.propertyId().toString(),
                    request.roomId().toString(),
                    contractId,
                    request.tenantUserId().toString(),
                    request.billingPeriod(),
                    totalAmount,
                    createdBy,
                    replacementSource == null ? null : replacementSource.toString());

            lines = request.lines().stream()
                    .map(line -> new InvoiceLine(
                            invoice,
                            line.lineType(),
                            line.description(),
                            line.quantity(),
                            line.unitPrice()))
                    .toList();

        } catch (ArithmeticException | IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Khoản thu không hợp lệ: thành tiền phải là "
                    + "số nguyên VND và không vượt giới hạn lưu trữ",
                    ex);
        }

        return persistDraft(invoice, lines);
    }

    InvoiceResponse persistDraft(Invoice invoice, List<InvoiceLine> lines) {
        rentalSources.fenceNewInvoice(invoice.getContractId());
        try {
            invoiceRepository.saveAndFlush(invoice);
            lineRepository.saveAllAndFlush(lines);

        } catch (DataIntegrityViolationException ex) {
            Throwable cause = ex;

            while (cause != null) {
                if (cause instanceof SQLException sql
                        && sql.getErrorCode() == 1062
                        && sql.getMessage() != null) {
                    if (sql.getMessage().contains("uk_invoice_active_contract_period")
                            || sql.getMessage().contains("uk_invoice_active_rental_period")) {
                        throw duplicateInvoice();
                    }
                    if (sql.getMessage().contains("uk_invoice_replaces")) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "REPLACEMENT_SOURCE_ALREADY_USED", ex);
                    }
                }

                cause = cause.getCause();
            }

            throw ex;
        }

        return InvoiceResponse.fromEntity(invoice, lines);
    }

    void verifyReplacementSource(UUID id, String contractId, Predicate<Invoice> matchesPeriod) {
        Invoice source = lockInvoice(id);
        if (!contractId.equals(source.getContractId()) || !matchesPeriod.test(source)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "REPLACEMENT_SOURCE_MISMATCH");
        }
        if (source.getStatus() != InvoiceStatus.CANCELLED || source.getIssueDate() != null
                || source.getPaidAmount() != 0 || invoiceRepository.countPaymentApplications(source.getId()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "REPLACEMENT_SOURCE_NOT_ELIGIBLE");
        }
        if (invoiceRepository.existsByReplacesInvoiceId(source.getId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "REPLACEMENT_SOURCE_ALREADY_USED");
        }
    }

    @Transactional(readOnly = true)
    public InvoiceResponse findById(
            UUID id,
            Authentication authentication) {

        BillingAccess.user(authentication);

        Invoice invoice = invoiceRepository.findById(id.toString())
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Không tìm thấy hóa đơn"));

        BillingAccess.requireInvoiceRead(invoice, authentication, property);

        List<InvoiceLine> lines =
                lineRepository.findByInvoice_IdOrderByIdAsc(
                        invoice.getId());

        return InvoiceResponse.fromEntity(invoice, lines);
    }
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public InvoiceResponse cancel(UUID id, String reason, Authentication authentication) {
        String actor = BillingAccess.owner(authentication);
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_CANCELLATION_REASON");
        }
        String normalizedReason = reason.strip();
        Invoice invoice = lockInvoice(id);
        if (invoice.getStatus() == InvoiceStatus.CANCELLED) {
            if (!actor.equals(invoice.getCancelledBy()) || !normalizedReason.equals(invoice.getCancellationReason())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "INVOICE_ALREADY_CANCELLED");
            }
        } else {
            rentalSources.requireSettlementOpen(invoice.getContractId());
            requireDraft(invoice, "INVOICE_NOT_CANCELLABLE");
            if (invoiceRepository.countPaymentApplications(invoice.getId()) > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "INVOICE_HAS_PAYMENTS");
            }
            try {
                invoice.cancel(actor, normalizedReason);
            } catch (IllegalStateException ex) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
            }
            invoiceRepository.flush();
        }
        return InvoiceResponse.fromEntity(invoice, lineRepository.findByInvoice_IdOrderByIdAsc(invoice.getId()));
    }

    private Invoice lockInvoice(UUID id) {
        return invoiceRepository.findByIdForUpdate(id.toString())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"));
    }

    private void requireDraft(Invoice invoice, String error) {
        if (invoice.getStatus() != InvoiceStatus.DRAFT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, error);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public InvoiceResponse issue(
            UUID id,
            Authentication authentication) {

        requireOwner(authentication);

        Invoice invoice = lockInvoice(id);
        rentalSources.requireSettlementOpen(invoice.getContractId());
        requireDraft(invoice, "INVOICE_NOT_ISSUABLE");


        List<InvoiceLine> lines =
                lineRepository.findByInvoice_IdOrderByIdAsc(
                        invoice.getId());

        if (lines.isEmpty()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Hóa đơn phải có ít nhất một khoản thu");
        }

        if (invoice.getRentalPeriodNumber() == null) {
            contractVerifier.verify(invoice);
        } else {
            rentalSources.validateForIssue(invoice, authentication);
        }

        try {
            invoice.issue(Invoice.businessDate());
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, ex.getMessage(), ex);
        }

        invoiceRepository.flush();
        notifications.invoiceIssued(invoice);

        return InvoiceResponse.fromEntity(invoice, lines);
    }
    @Transactional(readOnly = true)
    public List<InvoiceResponse> list(UUID contractId, String period, Authentication authentication) {
        boolean staff = BillingAccess.staffOperator(authentication);
        validatePeriod(period);
        List<Invoice> invoices;
        if (staff) {
            var propertyIds = property.assignedProperties();
            if (propertyIds.isEmpty()) return List.of();
            invoices = invoiceRepository.findByContractIdAndBillingPeriodAndPropertyIdInOrderByCreatedAtDesc(
                    contractId.toString(), period, propertyIds);
        } else {
            invoices = invoiceRepository.findByContractIdAndBillingPeriodOrderByCreatedAtDesc(contractId.toString(), period);
        }
        return responses(invoices);
    }

    @Transactional(readOnly = true)
    public List<InvoiceResponse> listByRoom(UUID roomId, String period, Authentication authentication) {
        BillingAccess.staffOperator(authentication);
        validatePeriod(period);
        String propertyId = property.propertyForRoom(roomId.toString());
        property.requireProperty(propertyId);
        return responses(invoiceRepository.findByRoomIdAndBillingPeriodAndPropertyIdOrderByCreatedAtDesc(
                roomId.toString(), period, propertyId));
    }

    List<InvoiceResponse> responses(List<Invoice> invoices) {
        return invoices.stream()
                .map(invoice -> InvoiceResponse.fromEntity(invoice, lineRepository.findByInvoice_IdOrderByIdAsc(invoice.getId())))
                .toList();
    }

    private void validatePeriod(String period) {
        if (period == null || !period.matches("[0-9]{4}-(0[1-9]|1[0-2])")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_BILLING_PERIOD");
        }
    }

    private void requireOwner(Authentication authentication) {
        boolean owner = authentication != null
                && authentication.getAuthorities().stream()
                        .anyMatch(authority ->
                                "ROLE_OWNER".equals(
                                        authority.getAuthority()));

        if (!owner) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "API này hiện chỉ cho phép OWNER");
        }
    }

    static ResponseStatusException duplicateInvoice() {
        return new ResponseStatusException(
                HttpStatus.CONFLICT,
                "Hợp đồng đã có hóa đơn trong kỳ");
    }
}
