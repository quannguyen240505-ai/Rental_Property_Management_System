package com.rental.rental.entity;

import jakarta.persistence.*;
import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "contract_occupancy_intervals")
public class ContractOccupancyInterval {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "contract_id", nullable = false)
    private RentalContract contract;

    @Column(name = "occupant_id", nullable = false)
    private UUID occupantId;

    @Column(name = "is_primary", nullable = false)
    private Boolean primary;

    @Column(name = "occupied_from", nullable = false)
    private LocalDate occupiedFrom;

    @Column(name = "occupied_to_exclusive")
    private LocalDate occupiedToExclusive;

    public UUID getId() { return id; }
    public RentalContract getContract() { return contract; }
    public void setContract(RentalContract contract) { this.contract = contract; }
    public UUID getOccupantId() { return occupantId; }
    public void setOccupantId(UUID occupantId) { this.occupantId = occupantId; }
    public Boolean getPrimary() { return primary; }
    public void setPrimary(Boolean primary) { this.primary = primary; }
    public LocalDate getOccupiedFrom() { return occupiedFrom; }
    public void setOccupiedFrom(LocalDate occupiedFrom) { this.occupiedFrom = occupiedFrom; }
    public LocalDate getOccupiedToExclusive() { return occupiedToExclusive; }
    public void setOccupiedToExclusive(LocalDate occupiedToExclusive) { this.occupiedToExclusive = occupiedToExclusive; }
}
