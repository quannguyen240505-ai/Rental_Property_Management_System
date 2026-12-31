package com.rental.rental.entity;

import com.rental.rental.dto.ApplicableFeesPricingSnapshot;
import com.rental.rental.dto.ApplicableFeesPricingSnapshot.SnapshotItem;
import jakarta.persistence.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "rental_contracts")
public class RentalContract {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "room_id", nullable = false)
    private UUID roomId;

    @Column(name = "hold_id", unique = true)
    private UUID holdId;

    @Column(name = "creation_request_id", updatable = false)
    private UUID creationRequestId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "tenant_profile_id", nullable = false)
    private TenantProfile tenantProfile;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ContractStatus status = ContractStatus.DRAFT;

    @Column(name = "start_date", nullable = false)
    private LocalDate startDate;

    @Column(name = "end_date", nullable = false)
    private LocalDate endDate;

    @Column(name = "rent_amount", nullable = false)
    private Long rentAmount;

    @Column(name = "deposit_required", nullable = false)
    private Long depositRequired;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "applicable_fees", columnDefinition = "json")
    private List<String> applicableFees;
    @Enumerated(EnumType.STRING)
    @Column(name = "applicable_fees_status", nullable = false, length = 16)
    private ApplicableFeesStatus applicableFeesStatus =
            ApplicableFeesStatus.UNSPECIFIED;
    @Column(name = "applicable_fees_version", nullable = false)
    private Long applicableFeesVersion = 0L;
    @Column(name = "applicable_fees_fingerprint", columnDefinition = "char(64)")
    private String applicableFeesFingerprint;
    @Column(name = "applicable_fees_confirmed_at")
    private LocalDateTime applicableFeesConfirmedAt;
    @Column(name = "applicable_fees_confirmed_by")
    private UUID applicableFeesConfirmedBy;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "applicable_fees_pricing_snapshot", columnDefinition = "json")
    private ApplicableFeesPricingSnapshot applicableFeesPricingSnapshot;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public RentalContract() {
    }
    public List<String> getApplicableFees() {
        return applicableFees == null
                ? null : List.copyOf(applicableFees);
    }
    public ApplicableFeesStatus getApplicableFeesStatus() {
        return applicableFeesStatus;
    }
    public Long getApplicableFeesVersion() {
        return applicableFeesVersion;
    }
    public String getApplicableFeesFingerprint() {
        return applicableFeesFingerprint;
    }
    public LocalDateTime getApplicableFeesConfirmedAt() {
        return applicableFeesConfirmedAt;
    }
    public UUID getApplicableFeesConfirmedBy() {
        return applicableFeesConfirmedBy;
    }

    public ApplicableFeesPricingSnapshot getApplicableFeesPricingSnapshot() {
        return applicableFeesPricingSnapshot;
    }

    public UUID getId() {
        return id;
    }

    public UUID getRoomId() {
        return roomId;
    }

    public void setRoomId(UUID roomId) {
        this.roomId = roomId;
    }

    public TenantProfile getTenantProfile() {
        return tenantProfile;
    }

    public void setTenantProfile(TenantProfile tenantProfile) {
        this.tenantProfile = tenantProfile;
    }

    public ContractStatus getStatus() {
        return status;
    }

    public void setStatus(ContractStatus status) {
        this.status = status;
    }

    public LocalDate getStartDate() {
        return startDate;
    }

    public void setStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    public LocalDate getEndDate() {
        return endDate;
    }

    public void setEndDate(LocalDate endDate) {
        this.endDate = endDate;
    }

    public Long getRentAmount() {
        return rentAmount;
    }

    public void setRentAmount(Long rentAmount) {
        this.rentAmount = rentAmount;
    }

    public Long getDepositRequired() {
        return depositRequired;
    }

    public void setDepositRequired(Long depositRequired) {
        this.depositRequired = depositRequired;
    }

    public Long getVersion() {
        return version;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public UUID getHoldId() {
        return holdId;
    }

    public void setHoldId(UUID holdId) {
        this.holdId = holdId;
    }
    public UUID getCreationRequestId() {
        return creationRequestId;
    }

    public void setCreationRequestId(UUID creationRequestId) {
        this.creationRequestId = creationRequestId;
    }

    public void confirmApplicableFees(
            List<String> fees,
            UUID confirmedBy,
            LocalDateTime confirmedAt
    ) {
        confirmApplicableFees(fees, confirmedBy, confirmedAt, null);
    }

    public void confirmApplicableFees(
            List<String> fees,
            UUID confirmedBy,
            LocalDateTime confirmedAt,
            ApplicableFeesPricingSnapshot pricingSnapshot
    ) {
        if (confirmedBy == null || confirmedAt == null) {
            throw new IllegalArgumentException(
                    "Confirmation identity and time are required");
        }
        List<String> canonical =
                com.rental.rental.service.ApplicableFeesCanonicalizer
                        .canonicalize(fees);
        String fingerprint =
                com.rental.rental.service.ApplicableFeesCanonicalizer
                        .fingerprint(canonical);
        if (applicableFeesStatus == ApplicableFeesStatus.CONFIRMED) {
            if (canonical.equals(applicableFees)
                    && fingerprint.equals(applicableFeesFingerprint)) {
                return;
            }
            throw new IllegalStateException(
                    "Confirmed applicable fees cannot be changed");
        }
        if (applicableFeesStatus != ApplicableFeesStatus.UNSPECIFIED
                || !Long.valueOf(0L).equals(applicableFeesVersion)
                || applicableFees != null
                || applicableFeesFingerprint != null
                || applicableFeesConfirmedAt != null
                || applicableFeesConfirmedBy != null
                || applicableFeesPricingSnapshot != null) {
            throw new IllegalStateException(
                    "Invalid applicable fees state");
        }
        if (pricingSnapshot != null && !canonical.equals(
                pricingSnapshot.policy().items().stream().map(SnapshotItem::chargeCode).toList())) {
            throw new IllegalArgumentException("Pricing snapshot must match the confirmed fee codes");
        }
        this.applicableFees = List.copyOf(canonical);
        this.applicableFeesStatus = ApplicableFeesStatus.CONFIRMED;
        this.applicableFeesVersion = 1L;
        this.applicableFeesFingerprint = fingerprint;
        this.applicableFeesConfirmedBy = confirmedBy;
        this.applicableFeesConfirmedAt = confirmedAt;
        this.applicableFeesPricingSnapshot = pricingSnapshot;
    }
}
