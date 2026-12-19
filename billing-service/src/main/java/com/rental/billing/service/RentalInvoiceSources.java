
package com.rental.billing.service;

import static com.rental.billing.service.RentalMeterService.conflict;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.entity.Invoice;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
class RentalInvoiceSources {
    static final JsonMapper JSON = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;
    private final RentalBillingContextClient rental;
    private final PropertyPricingClient pricing;
    private final RentalUtilityCharges utilities;
    private final RentalMeterService meters;

    RentalInvoiceSources(JdbcTemplate jdbc, RentalBillingContextClient rental, PropertyPricingClient pricing,
            RentalUtilityCharges utilities, RentalMeterService meters) {
        this.jdbc = jdbc;
        this.rental = rental;
        this.pricing = pricing;
        this.utilities = utilities;
        this.meters = meters;
    }

    List<RentalUtilityCharges.Charge> charges(ContractBillingContext context, PropertyPricingClient.Policy policy) {
        meters.lockRoom(context.roomId());
        return utilities.calculate(context, policy);
    }

    static String utilityRevision(List<RentalUtilityCharges.Charge> charges) {
        // Each source reading and physical meter is immutable for as long as it remains verified and current.
        return charges.stream().flatMap(charge -> charge.segments().stream())
                .map(segment -> segment.meter().id() + "/" + segment.opening().id() + "/" + segment.closing().id())
                .collect(java.util.stream.Collectors.joining(","));
    }

    void fenceNewInvoice(String contractId) {
        SettlementInvoiceFence.lockContract(jdbc, contractId);
        SettlementInvoiceFence.requireOpen(jdbc, contractId);
    }

    void requireSettlementOpen(String contractId) {
        SettlementInvoiceFence.requireOpen(jdbc, contractId);
    }

    void validateForIssue(Invoice invoice, Authentication actor) {
        var snapshots = jdbc.queryForList("""
                SELECT context_body FROM billing_rental_context_snapshots WHERE invoice_id = ?
                """, String.class, invoice.getId());
        if (snapshots.isEmpty()) {
            throw conflict("RENTAL_DRAFT_REPLACEMENT_REQUIRED");
        }
        var snapshot = JSON.readTree(snapshots.getFirst());
        if (!snapshot.hasNonNull("utilityRevision") || !snapshot.hasNonNull("applicableFees")
                || !snapshot.hasNonNull("applicableFeesStatus") || !snapshot.hasNonNull("applicableFeesVersion")
                || !snapshot.hasNonNull("applicableFeesFingerprint")) {
            throw conflict("RENTAL_DRAFT_REPLACEMENT_REQUIRED");
        }
        UUID roomId = UUID.fromString(invoice.getRoomId());
        meters.lockRoom(roomId);
        var context = rental.fetch(UUID.fromString(invoice.getContractId()), roomId,
                UUID.fromString(invoice.getPropertyId()), invoice.getRentalPeriodNumber(), actor);
        var canonicalFees = ApplicableFeeSet.requireConfirmed(context);
        if (!context.contextFingerprint().equals(snapshot.path("contextFingerprint").asString())
                || !JSON.valueToTree(canonicalFees).equals(snapshot.path("applicableFees"))
                || !context.applicableFeesStatus().equals(snapshot.path("applicableFeesStatus").asString())
                || context.applicableFeesVersion() != snapshot.path("applicableFeesVersion").asLong()
                || !context.applicableFeesFingerprint().equals(snapshot.path("applicableFeesFingerprint").asString())) {
            throw conflict("RENTAL_DRAFT_SOURCE_CHANGED");
        }
        var policy = pricing.atPeriodStart(context.propertyId(), context.periodStart(), actor);
        var previousPolicy = snapshot.path("pricingPolicy");
        if (!policy.policyId().toString().equals(previousPolicy.path("policyId").asString())
                || policy.version() != previousPolicy.path("version").asInt()) {
            throw conflict("RENTAL_DRAFT_SOURCE_CHANGED");
        }
        if (!utilityRevision(utilities.calculate(context, policy)).equals(snapshot.path("utilityRevision").asString())) {
            throw conflict("RENTAL_DRAFT_SOURCE_CHANGED");
        }
    }
}
