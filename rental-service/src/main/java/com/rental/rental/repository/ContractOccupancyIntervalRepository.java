package com.rental.rental.repository;

import com.rental.rental.entity.ContractOccupancyInterval;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.UUID;

public interface ContractOccupancyIntervalRepository extends JpaRepository<ContractOccupancyInterval, UUID> {
    List<ContractOccupancyInterval> findByContract_IdOrderByOccupiedFromAsc(UUID contractId);
}
