
package com.rental.rental.repository;

import com.rental.rental.entity.BillingPeriodSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BillingPeriodSnapshotRepository
        extends JpaRepository<BillingPeriodSnapshot, UUID> {

    boolean existsByContract_IdAndOccupancyCertifiedTrue(
            UUID contractId);

    Optional<BillingPeriodSnapshot> findByContract_IdAndPeriodNumber(
            UUID contractId, Integer periodNumber);

    List<BillingPeriodSnapshot>
    findByContract_IdAndOccupancyCertifiedTrue(
            UUID contractId);

    List<BillingPeriodSnapshot>
    findByContract_IdOrderByPeriodNumberAsc(UUID contractId);
}
