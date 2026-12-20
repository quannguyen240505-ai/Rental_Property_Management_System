package com.rental.rental.service;
import com.rental.rental.access.RentalContractAccessService;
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
            PropertyPricingResponse.Policy policy) {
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
                "VND",
                fees,
                contract.getApplicableFeesVersion(),
                ApplicableFeesCanonicalizer.fingerprint(fees),
                policy);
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
        UUID propertyId =
                rooms.verifiedPropertyId(contract.getRoomId());
        var policy = pricing.read(
                propertyId,
                contract.getStartDate(),
                fees);
        PropertyPricingValidator.requireUnchanged(
                policy,
                request.policyId(),
                request.policyVersion());
        UUID actor = authenticatedUserId();
        contract.confirmApplicableFees(
                fees,
                actor,
                LocalDateTime.now(ZoneOffset.UTC));
        contracts.save(contract);
        return new Preview(
                contractId,
                propertyId,
                contract.getStartDate(),
                "VND",
                fees,
                contract.getApplicableFeesVersion(),
                contract.getApplicableFeesFingerprint(),
                policy);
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
