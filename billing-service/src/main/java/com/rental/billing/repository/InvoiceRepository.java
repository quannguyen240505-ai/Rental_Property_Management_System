package com.rental.billing.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceStatus;

import jakarta.persistence.LockModeType;

public interface InvoiceRepository
        extends JpaRepository<Invoice, String> {

    java.util.List<Invoice> findByContractIdAndBillingPeriodOrderByCreatedAtDesc(String contractId, String billingPeriod);

    java.util.List<Invoice> findByContractIdAndBillingPeriodAndPropertyIdInOrderByCreatedAtDesc(
            String contractId, String billingPeriod, java.util.Collection<String> propertyIds);

    java.util.List<Invoice> findByRoomIdAndBillingPeriodAndPropertyIdOrderByCreatedAtDesc(
            String roomId, String billingPeriod, String propertyId);

    org.springframework.data.domain.Page<Invoice> findByTenantUserIdAndStatusNotInOrderByCreatedAtDescIdDesc(
            String tenantUserId, java.util.Collection<com.rental.billing.entity.InvoiceStatus> statuses, org.springframework.data.domain.Pageable pageable);

    boolean existsByContractIdAndBillingPeriod(
            String contractId,
            String billingPeriod);

    boolean existsByContractIdAndBillingPeriodAndStatusNot(String contractId, String billingPeriod, InvoiceStatus status);

    List<Invoice> findByContractIdAndRoomIdAndPropertyIdAndRentalPeriodNumberOrderByCreatedAtDesc(
            String contractId, String roomId, String propertyId, Integer rentalPeriodNumber);

    boolean existsByContractIdAndRentalPeriodNumber(String contractId, Integer rentalPeriodNumber);
    boolean existsByContractIdAndRentalPeriodNumberAndStatusNot(String contractId, Integer rentalPeriodNumber,
            InvoiceStatus status);
    boolean existsByReplacesInvoiceId(String replacesInvoiceId);

    @Query(value = "SELECT COUNT(*) FROM payment_applications WHERE invoice_id = :id", nativeQuery = true)
    long countPaymentApplications(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Invoice i where i.id = :id")
    Optional<Invoice> findByIdForUpdate(@Param("id") String id);
}
