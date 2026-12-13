package com.rental.property.repository;

import com.rental.property.entity.PricingPolicy;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.LocalDate;
import java.util.*;

public interface PricingPolicyRepository extends JpaRepository<PricingPolicy, UUID> {
    Optional<PricingPolicy> findFirstByProperty_IdOrderByEffectiveFromDesc(UUID propertyId);

    @Query("""
            select distinct p from PricingPolicy p left join fetch p.items
            where p.property.id = :propertyId and p.effectiveFrom < :to
            and (p.effectiveTo is null or p.effectiveTo > :from)
            order by p.effectiveFrom asc, p.version asc
            """)
    List<PricingPolicy> findOverlapping(@Param("propertyId") UUID propertyId,
            @Param("from") LocalDate from, @Param("to") LocalDate to);
}
