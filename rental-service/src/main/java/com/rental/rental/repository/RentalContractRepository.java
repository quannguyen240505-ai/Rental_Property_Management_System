package com.rental.rental.repository;

import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import java.util.Optional;

import java.time.LocalDate;
import java.util.UUID;
import java.util.List;
import java.util.Set;

public interface RentalContractRepository
        extends JpaRepository<RentalContract, UUID> {

    @Query("""
        SELECT COUNT(c) > 0
        FROM RentalContract c
        WHERE c.roomId = :roomId
          AND c.status IN :blockingStatuses
          AND c.startDate < :endDate
          AND c.endDate > :startDate
    """)
    boolean existsOverlappingContract(
            @Param("roomId") UUID roomId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("blockingStatuses")
            java.util.Collection<ContractStatus> blockingStatuses
    );
    Optional<RentalContract> findByRoomIdAndCreationRequestId(UUID roomId, UUID creationRequestId);

    @Query("""
        SELECT COUNT(c) > 0
        FROM RentalContract c
        WHERE c.roomId = :roomId
          AND c.tenantProfile.id = :tenantProfileId
          AND c.status = com.rental.rental.entity.ContractStatus.DRAFT
          AND c.holdId IS NULL
          AND c.startDate = :startDate
          AND c.endDate = :endDate
          AND c.rentAmount = :rentAmount
          AND c.depositRequired = :depositRequired
        """)
    boolean existsMatchingUnheldDraft(
            UUID roomId, UUID tenantProfileId, LocalDate startDate, LocalDate endDate,
            Long rentAmount, Long depositRequired
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM RentalContract c WHERE c.id = :id")
    Optional<RentalContract> findByIdForUpdate(
            @Param("id") UUID id
    );

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT c FROM RentalContract c WHERE c.id = :id")
    Optional<RentalContract> findByIdForHistoricalRecipient(@Param("id") UUID id);

    @Query("""
    SELECT DISTINCT t.userId
    FROM RentalContract c
    JOIN c.tenantProfile t
    LEFT JOIN CheckoutSettlement checkout ON checkout.contract = c
    WHERE c.roomId IN :roomIds
      AND c.status IN :statuses
      AND c.startDate <= :asOf
      AND c.endDate > :asOf
      AND t.userId IS NOT NULL
      AND (checkout.id IS NULL OR checkout.checkoutDate > :asOf
           OR (checkout.checkoutDate = :asOf AND checkout.usedRoomOnCheckoutDate = true))
      AND (
          NOT EXISTS (SELECT i.id FROM ContractOccupancyInterval i
                      WHERE i.contract = c AND i.primary = true)
          OR EXISTS (SELECT i.id FROM ContractOccupancyInterval i
                     WHERE i.contract = c AND i.primary = true AND i.occupantId = t.userId
                       AND i.occupiedFrom <= :asOf
                       AND (i.occupiedToExclusive IS NULL OR i.occupiedToExclusive > :asOf))
      )
      AND (:eventTimeLookup = false OR NOT EXISTS (
          SELECT other.id FROM RentalContract other
          LEFT JOIN CheckoutSettlement exitRecord ON exitRecord.contract = other
          LEFT JOIN ContractOccupancyInterval primaryInterval
                 ON primaryInterval.contract = other AND primaryInterval.primary = true
          WHERE other.roomId = c.roomId AND other.status IN :statuses
            AND (other.startDate = :asOf OR other.endDate = :asOf OR exitRecord.checkoutDate = :asOf
                 OR primaryInterval.occupiedFrom = :asOf OR primaryInterval.occupiedToExclusive = :asOf)
      ))
""")
    List<UUID> findDistinctTenantUserIds(
            @Param("roomIds") List<UUID> roomIds,
            @Param("statuses") Set<ContractStatus> statuses,
            @Param("asOf") LocalDate asOf,
            @Param("eventTimeLookup") boolean eventTimeLookup
    );
}
