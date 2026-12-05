package com.rental.rental.entity;

import jakarta.persistence.*;
import java.util.UUID;
import java.time.LocalDate;

@Entity
@Table(name = "billing_period_snapshots", uniqueConstraints =
        @UniqueConstraint(name = "uq_billing_period_contract_number", columnNames = {"contract_id", "period_number"}))
public class BillingPeriodSnapshot {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "contract_id", nullable = false)
    private RentalContract contract;

    @Column(name = "period_number", nullable = false)
    private Integer periodNumber;

    @Column(name = "rent_amount", nullable = false)
    private Long rentAmount;

    @Column(name = "terms_version", nullable = false)
    private Integer termsVersion;

    @Column(name = "occupancy_certified", nullable = false)
    private Boolean occupancyCertified;


    @Column(name = "period_start")
    private LocalDate periodStart;

    @Column(name = "period_end_exclusive")
    private LocalDate periodEndExclusive;

    public LocalDate getPeriodStart() {
        return periodStart;
    }

    public void setPeriodStart(LocalDate periodStart) {
        this.periodStart = periodStart;
    }

    public LocalDate getPeriodEndExclusive() {
        return periodEndExclusive;
    }

    public void setPeriodEndExclusive(LocalDate periodEndExclusive) {
        this.periodEndExclusive = periodEndExclusive;
    }


    public UUID getId() { return id; }
    public RentalContract getContract() { return contract; }
    public void setContract(RentalContract contract) { this.contract = contract; }
    public Integer getPeriodNumber() { return periodNumber; }
    public void setPeriodNumber(Integer periodNumber) { this.periodNumber = periodNumber; }
    public Long getRentAmount() { return rentAmount; }
    public void setRentAmount(Long rentAmount) { this.rentAmount = rentAmount; }
    public Integer getTermsVersion() { return termsVersion; }
    public void setTermsVersion(Integer termsVersion) { this.termsVersion = termsVersion; }
    public Boolean getOccupancyCertified() { return occupancyCertified; }
    public void setOccupancyCertified(Boolean occupancyCertified) { this.occupancyCertified = occupancyCertified; }

}
