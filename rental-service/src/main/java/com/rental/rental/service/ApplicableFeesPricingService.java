package com.rental.rental.service;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.ApplicableFeesPricingSnapshot;
import com.rental.rental.dto.PropertyPricingResponse;
import com.rental.rental.entity.ApplicableFeesStatus;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.integration.RentalPropertyPricingClient;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
@Service
public class ApplicableFeesPricingService {
    private static final String CURRENCY = "VND";

    private final RentalContractRepository contracts;
    private final RentalContractAccessService access;
    private final BillingContextRoomClient rooms;
    private final RentalPropertyPricingClient pricing;
    public ApplicableFeesPricingService(
            RentalContractRepository contracts,
            RentalContractAccessService access,
            BillingContextRoomClient rooms,
            RentalPropertyPricingClient pricing) {
        this.contracts = contracts;
        this.access = access;
        this.rooms = rooms;
        this.pricing = pricing;
    }
    public record Preview(
            UUID contractId,
            UUID propertyId,
            LocalDate startDate,
            String currency,
            List<String> applicableFees,
            Long applicableFeesVersion,
            String applicableFeesFingerprint,
            PropertyPricingResponse.Policy policy,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            ApplicableFeesPricingSnapshot applicableFeesPricingSnapshot) {
    }
    public record Confirmation(
            List<String> applicableFees,
            Long expectedFeesVersion,
            String expectedFeesFingerprint,
            UUID policyId,
            Integer policyVersion) {
    }
    @Transactional(readOnly = true)
    public Preview preview(
            UUID contractId,
            List<String> requestedFees) {
        RentalContract contract = contracts.findById(contractId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "CONTRACT_NOT_FOUND"));
        authorize(contract);
        List<String> fees = canonicalize(requestedFees);
        requireAllowedSelection(contract, fees);
        if (contract.getApplicableFeesStatus() == ApplicableFeesStatus.CONFIRMED) {
            return confirmedPreview(contractId, contract, confirmedSnapshot(contract));
        }
        UUID propertyId =
                rooms.verifiedPropertyId(contract.getRoomId());
        var policy = pricing.read(
                propertyId,
                contract.getStartDate(),
                fees);
        return new Preview(
                contractId,
                propertyId,
                contract.getStartDate(),
                CURRENCY,
                fees,
                contract.getApplicableFeesVersion(),
                ApplicableFeesCanonicalizer.fingerprint(fees),
                policy,
                null);
    }
    @Transactional
    public Preview confirm(
            UUID contractId,
            Confirmation request) {
        if (request == null
                || request.expectedFeesVersion() == null
                || request.expectedFeesFingerprint() == null
                || request.policyId() == null
                || request.policyVersion() == null
                || request.policyVersion() < 1) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PRICING_CONFIRMATION");
        }
        RentalContract contract =
                contracts.findByIdForUpdate(contractId)
                        .orElseThrow(() ->
                                new ResponseStatusException(
                                        HttpStatus.NOT_FOUND,
                                        "CONTRACT_NOT_FOUND"));
        authorize(contract);
        List<String> fees =
                canonicalize(request.applicableFees());
        requireAllowedSelection(contract, fees);
        String fingerprint =
                ApplicableFeesCanonicalizer.fingerprint(fees);
        if (!Objects.equals(
                    contract.getApplicableFeesVersion(),
                    request.expectedFeesVersion())
                || !fingerprint.equals(
                    request.expectedFeesFingerprint())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "APPLICABLE_FEES_PREVIEW_CHANGED");
        }
        if (contract.getApplicableFeesStatus() == ApplicableFeesStatus.CONFIRMED) {
            var snapshot = confirmedSnapshot(contract);
            PropertyPricingValidator.requireUnchanged(snapshot.toPropertyPolicy(), request.policyId(), request.policyVersion());
            return confirmedPreview(contractId, contract, snapshot);
        }

        UUID propertyId = rooms.verifiedPropertyId(contract.getRoomId());
        var policy = pricing.read(propertyId, contract.getStartDate(), fees);
        PropertyPricingValidator.requireUnchanged(
                policy,
                request.policyId(),
                request.policyVersion());
        UUID actor = authenticatedUserId();
        var snapshot = ApplicableFeesPricingSnapshot.from(propertyId, CURRENCY, policy);
        contract.confirmApplicableFees(fees, actor, LocalDateTime.now(ZoneOffset.UTC), snapshot);
        contracts.save(contract);
        return confirmedPreview(contractId, contract, snapshot);
    }

    private ApplicableFeesPricingSnapshot confirmedSnapshot(RentalContract contract) {
        var snapshot = contract.getApplicableFeesPricingSnapshot();
        if (snapshot == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "CONFIRMED_PRICING_SNAPSHOT_UNAVAILABLE");
        }
        return snapshot;
    }

    private Preview confirmedPreview(UUID contractId, RentalContract contract, ApplicableFeesPricingSnapshot snapshot) {
        return new Preview(contractId, snapshot.propertyId(), contract.getStartDate(), snapshot.currency(),
                contract.getApplicableFees(), contract.getApplicableFeesVersion(), contract.getApplicableFeesFingerprint(),
                snapshot.toPropertyPolicy(), snapshot);
    }

    private void authorize(RentalContract contract) {
        access.requireContractAccess(contract);
        if (contract.getStatus() != ContractStatus.DRAFT
                && contract.getStatus() != ContractStatus.ACTIVE) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "CONTRACT_STATUS_NOT_ALLOWED");
        }
        if (contract.getStatus() == ContractStatus.ACTIVE) {
            Authentication auth = SecurityContextHolder
                    .getContext().getAuthentication();
            boolean owner = auth != null
                    && auth.getAuthorities().stream()
                    .anyMatch(a -> "ROLE_OWNER".equals(
                            a.getAuthority()));
            if (!owner) {
                throw new ResponseStatusException(
                        HttpStatus.FORBIDDEN,
                        "HISTORICAL_CONFIRMATION_OWNER_REQUIRED");
            }
        }
    }
    private void requireAllowedSelection(
            RentalContract contract,
            List<String> fees) {
        if (contract.getApplicableFeesStatus()
                == ApplicableFeesStatus.CONFIRMED
                && !Objects.equals(
                        contract.getApplicableFees(), fees)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "CONFIRMED_APPLICABLE_FEES_IMMUTABLE");
        }
    }
    private List<String> canonicalize(List<String> fees) {
        try {
            return ApplicableFeesCanonicalizer
                    .canonicalize(fees);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_APPLICABLE_FEES");
        }
    }
    private UUID authenticatedUserId() {
        Authentication auth = SecurityContextHolder
                .getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "AUTHENTICATION_REQUIRED");
        }
        try {
            return UUID.fromString(auth.getName());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.UNAUTHORIZED,
                    "INVALID_AUTHENTICATED_USER");
        }
    }
}
