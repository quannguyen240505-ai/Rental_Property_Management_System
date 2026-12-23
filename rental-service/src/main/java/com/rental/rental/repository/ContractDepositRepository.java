package com.rental.rental.repository;

import com.rental.rental.entity.ContractDeposit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;
import java.util.List;
import java.util.Optional;

public interface ContractDepositRepository
        extends JpaRepository<ContractDeposit, UUID> {

    boolean existsBySourceReceiptId(UUID sourceReceiptId);
    Optional<ContractDeposit> findBySourceReceiptId(UUID sourceReceiptId);
    List<ContractDeposit> findByContract_IdOrderByCreatedAtAsc(UUID contractId);

    @Query("""
        SELECT COALESCE(SUM(d.appliedAmount), 0)
        FROM ContractDeposit d
        WHERE d.contract.id = :contractId
    """)
    Long sumAppliedAmountByContractId(
            @Param("contractId") UUID contractId
    );

    @org.springframework.data.jpa.repository.Modifying(
            flushAutomatically = true)
    @Query(value = """
            INSERT INTO rental_deposit_balances
                (contract_id, balance_version,
                 consumed_amount, refunded_amount)
            VALUES (:contractId, 1, 0, 0)
            ON DUPLICATE KEY UPDATE
                balance_version = balance_version + 1
            """, nativeQuery = true)
    int incrementBalanceVersion(
            @Param("contractId") byte[] contractId);
}
