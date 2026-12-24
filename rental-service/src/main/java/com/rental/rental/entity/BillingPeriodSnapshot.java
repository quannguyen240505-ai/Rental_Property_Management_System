package com.rental.rental.entity;

import jakarta.persistence.*;
import java.util.UUID;
import java.time.LocalDate;
import java.time.LocalDateTime;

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

    @Column(name = "certified_by")
    private UUID certifiedBy;

    @Column(name = "certified_at")
    private LocalDateTime certifiedAt;

    @Column(name = "certification_note", length = 1000)
    private String certificationNote;

    public UUID getCertifiedBy() {
        return certifiedBy;
    }

    public void setCertifiedBy(UUID certifiedBy) {
        this.certifiedBy = certifiedBy;
    }

    public LocalDateTime getCertifiedAt() {
        return certifiedAt;
    }

    public void setCertifiedAt(LocalDateTime certifiedAt) {
        this.certifiedAt = certifiedAt;
    }

    public String getCertificationNote() {
        return certificationNote;
    }

    public void setCertificationNote(String certificationNote) {
        this.certificationNote = certificationNote;
    }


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

    @org.hibernate.annotations.JdbcTypeCode(
            org.hibernate.type.SqlTypes.JSON)
    @Column(name = "applicable_fees",
            columnDefinition = "json")
    private java.util.List<String> applicableFees;
    @Enumerated(EnumType.STRING)
    @Column(name = "applicable_fees_status",
            nullable = false, length = 16)
    private ApplicableFeesStatus applicableFeesStatus =
            ApplicableFeesStatus.UNSPECIFIED;
    @Column(name = "applicable_fees_version",
            nullable = false)
    private Long applicableFeesVersion = 0L;
    @Column(name = "applicable_fees_fingerprint",
            columnDefinition = "char(64)")
    private String applicableFeesFingerprint;
    public java.util.List<String> getApplicableFees() {
        return applicableFees == null
                ? null : java.util.List.copyOf(applicableFees);
    }
    public ApplicableFeesStatus getApplicableFeesStatus() {
        return applicableFeesStatus;
    }
    public Long getApplicableFeesVersion() {
        return applicableFeesVersion;
    }
    public String getApplicableFeesFingerprint() {
        return applicableFeesFingerprint;
    }    public void captureApplicableFees(RentalContract source) {
        if (source == null || source != contract) {
            throw new IllegalArgumentException(
                    "Snapshot contract mismatch");
        }
        if (id != null) {
            throw new IllegalStateException(
                    "Persisted snapshot cannot be changed");
        }
        if (applicableFeesStatus == ApplicableFeesStatus.CONFIRMED) {
            throw new IllegalStateException(
                    "Snapshot fees already captured");
        }
        if (source.getApplicableFeesStatus()
                == ApplicableFeesStatus.UNSPECIFIED) {
            return;
        }
        if (source.getApplicableFeesStatus()
                != ApplicableFeesStatus.CONFIRMED
                || source.getApplicableFeesVersion() == null
                || source.getApplicableFeesVersion() < 1
                || source.getApplicableFees() == null) {
            throw new IllegalStateException(
                    "Invalid contract fee state");
        }
        java.util.List<String> canonical =
                com.rental.rental.service.ApplicableFeesCanonicalizer
                        .canonicalize(source.getApplicableFees());
        String fingerprint =
                com.rental.rental.service.ApplicableFeesCanonicalizer
                        .fingerprint(canonical);
        if (!fingerprint.equals(
                source.getApplicableFeesFingerprint())) {
            throw new IllegalStateException(
                    "Contract fee fingerprint mismatch");
        }
        this.applicableFees = java.util.List.copyOf(canonical);
        this.applicableFeesStatus = ApplicableFeesStatus.CONFIRMED;
        this.applicableFeesVersion = source.getApplicableFeesVersion();
        this.applicableFeesFingerprint = fingerprint;
    }}
