package com.rental.property.entity;

import com.rental.property.dto.PricingContract;
import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

@Entity
@Table(name = "pricing_policies")
public class PricingPolicy {
    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "property_id", nullable = false)
    private Property property;
    @Column(nullable = false)
    private int version;
    @Column(name = "effective_from", nullable = false)
    private LocalDate effectiveFrom;
    @Column(name = "effective_to")
    private LocalDate effectiveTo;
    @Column(name = "created_by", nullable = false, updatable = false)
    private UUID createdBy;
    @Column(name = "change_reason", length = 500, updatable = false)
    private String changeReason;
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
    @ElementCollection
    @CollectionTable(name = "pricing_policy_items", joinColumns = @JoinColumn(name = "policy_id"))
    @OrderBy("chargeCode ASC")
    private List<PricingPolicyItem> items = new ArrayList<>();

    protected PricingPolicy() {}
    public PricingPolicy(Property property, int version, LocalDate from,
                         UUID actor, List<PricingContract.Item> items) {
        this(property, version, from, actor, items, null);
    }
    public PricingPolicy(Property property, int version, LocalDate from,
                         UUID actor, List<PricingContract.Item> items, String changeReason) {
        this.property = property;
        this.changeReason = changeReason;
        this.version = version;
        this.effectiveFrom = from;
        this.createdBy = actor;
        items.forEach(i -> this.items.add(new PricingPolicyItem(i)));
    }
    public int getVersion() { return version; }
    public LocalDate getEffectiveFrom() { return effectiveFrom; }
    public LocalDate getEffectiveTo() { return effectiveTo; }
    public void closeAt(LocalDate end) {
        if (effectiveTo != null || !end.isAfter(effectiveFrom)) {
            throw new IllegalStateException("Cannot close pricing policy at this date");
        }
        effectiveTo = end;
    }
    public PricingContract.Policy toDto() {
        return new PricingContract.Policy(id, version, effectiveFrom, effectiveTo,
                items.stream().map(PricingPolicyItem::toDto)
                        .sorted(Comparator.comparing(PricingContract.Item::chargeCode)).toList(), changeReason);
    }
}
