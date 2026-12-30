package com.rental.property.entity;

import com.rental.property.dto.PricingContract;
import jakarta.persistence.*;

@Embeddable
public class PricingPolicyItem {
    @Column(name = "charge_code", length = 64, nullable = false)
    private String chargeCode;
    @Column(name = "line_type", length = 32, nullable = false)
    private String lineType;
    @Column(length = 255, nullable = false)
    private String description;
    @Column(length = 32, nullable = false)
    private String unit;
    @Column(name = "unit_price", nullable = false)
    private Long unitPrice;

    protected PricingPolicyItem() {}

    public PricingPolicyItem(PricingContract.Item item) {
        this.chargeCode = item.chargeCode();
        this.lineType = item.lineType();
        this.description = item.description();
        this.unit = item.unit();
        this.unitPrice = item.unitPrice();
    }

    public PricingContract.Item toDto() {
        return new PricingContract.Item(chargeCode, lineType, description, unit, unitPrice);
    }
}
