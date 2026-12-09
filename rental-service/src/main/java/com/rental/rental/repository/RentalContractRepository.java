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
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM RentalContract c WHERE c.id = :id")
    Optional<RentalContract> findByIdForUpdate(
            @Param("id") UUID id
    );

    @Query("""
    SELECT DISTINCT t.userId
    FROM RentalContract c
    JOIN c.tenantProfile t
    WHERE c.roomId IN :roomIds
      AND c.status = :status
      AND c.startDate <= :asOf
      AND c.endDate > :asOf
      AND t.userId IS NOT NULL
""")
    List<UUID> findDistinctTenantUserIds(
            @Param("roomIds") List<UUID> roomIds,
            @Param("status") ContractStatus status,
            @Param("asOf") LocalDate asOf
    );
}
