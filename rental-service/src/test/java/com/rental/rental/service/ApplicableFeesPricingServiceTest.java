package com.rental.rental.service;
import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.PropertyPricingResponse;
import com.rental.rental.entity.ApplicableFeesStatus;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.integration.RentalPropertyPricingClient;
import com.rental.rental.repository.RentalContractRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class ApplicableFeesPricingServiceTest {
    private final RentalContractRepository contracts =
            mock(RentalContractRepository.class);
    private final RentalContractAccessService access =
            mock(RentalContractAccessService.class);
    private final BillingContextRoomClient rooms =
            mock(BillingContextRoomClient.class);
    private final RentalPropertyPricingClient pricing =
            mock(RentalPropertyPricingClient.class);
    private final ApplicableFeesPricingService service =
            new ApplicableFeesPricingService(
                    contracts, access, rooms, pricing);
    private final UUID contractId = UUID.randomUUID();
    private final UUID roomId = UUID.randomUUID();
    private final UUID propertyId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();
    private final UUID actor = UUID.randomUUID();
    private final LocalDate startDate =
            LocalDate.of(2026, 12, 1);
    private final List<String> fees = List.of("WATER");
    private final RentalContract contract =
            new RentalContract();
    private PropertyPricingResponse.Policy policy;
    @BeforeEach
    void setup() {
        contract.setRoomId(roomId);
        contract.setStartDate(startDate);
        contract.setStatus(ContractStatus.DRAFT);
        policy = new PropertyPricingResponse.Policy(
                policyId,
                1,
                startDate,
                null,
                List.of(new PropertyPricingResponse.Item(
                        "WATER", "WATER", "Water", "M3", 10000L)),
                "Initial pricing");
        when(contracts.findById(contractId))
                .thenReturn(Optional.of(contract));
        when(contracts.findByIdForUpdate(contractId))
                .thenReturn(Optional.of(contract));
        when(rooms.verifiedPropertyId(roomId))
                .thenReturn(propertyId);
        when(pricing.read(propertyId, startDate, fees))
                .thenReturn(policy);
        authenticate("OWNER");
    }
    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }
    private void authenticate(String role) {
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new UsernamePasswordAuthenticationToken(
                                actor.toString(),
                                null,
                                List.of(new SimpleGrantedAuthority(
                                        "ROLE_" + role))));
    }
    private ApplicableFeesPricingService.Confirmation request(
            long version, UUID expectedPolicy, int policyVersion) {
        return new ApplicableFeesPricingService.Confirmation(
                fees,
                version,
                ApplicableFeesCanonicalizer.fingerprint(fees),
                expectedPolicy,
                policyVersion);
    }
    @Test
    void previewUsesAuthorizedPersistedContext() {
        var result = service.preview(contractId, fees);
        assertEquals(contractId, result.contractId());
        assertEquals(propertyId, result.propertyId());
        assertEquals(startDate, result.startDate());
        assertEquals("VND", result.currency());
        assertEquals(fees, result.applicableFees());
        assertEquals(0L, result.applicableFeesVersion());
        assertEquals(policy, result.policy());
        verify(access).requireContractAccess(contract);
        verify(pricing).read(propertyId, startDate, fees);
        verify(contracts, never()).save(any());
    }
    @Test
    void confirmsAuthoritativePricing() {
        var result = service.confirm(
                contractId, request(0L, policyId, 1));
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                contract.getApplicableFeesStatus());
        assertEquals(fees, contract.getApplicableFees());
        assertEquals(1L, result.applicableFeesVersion());
        assertEquals(
                ApplicableFeesCanonicalizer.fingerprint(fees),
                result.applicableFeesFingerprint());
        verify(contracts).findByIdForUpdate(contractId);
        verify(contracts).save(contract);
    }
    @Test
    void rejectsChangedPolicyVersion() {
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.confirm(
                        contractId, request(0L, policyId, 2)));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals(ApplicableFeesStatus.UNSPECIFIED,
                contract.getApplicableFeesStatus());
        verify(contracts, never()).save(any());
    }
    @Test
    void rejectsChangedPolicyIdentity() {
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.confirm(
                        contractId,
                        request(0L, UUID.randomUUID(), 1)));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verify(contracts, never()).save(any());
    }
    @Test
    void rejectsStaleFeesVersion() {
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.confirm(
                        contractId, request(1L, policyId, 1)));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        verifyNoInteractions(pricing);
        verify(contracts, never()).save(any());
    }
    @Test
    void rejectsDuplicateFeeCodes() {
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.preview(
                        contractId, List.of("WATER", "WATER")));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        verifyNoInteractions(pricing);
    }
    @Test
    void rejectsUnauthorizedContract() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN))
                .when(access).requireContractAccess(contract);
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.preview(contractId, fees));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verifyNoInteractions(rooms, pricing);
    }
    @Test
    void rejectsStaffHistoricalConfirmation() {
        authenticate("STAFF");
        contract.setStatus(ContractStatus.ACTIVE);
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.confirm(
                        contractId, request(0L, policyId, 1)));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        verifyNoInteractions(pricing);
        verify(contracts, never()).save(any());
    }
    @Test
    void permitsStaffDraftConfirmation() {
        authenticate("STAFF");
        service.confirm(contractId, request(0L, policyId, 1));
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                contract.getApplicableFeesStatus());
    }
    @Test
    void permitsOwnerHistoricalConfirmation() {
        contract.setStatus(ContractStatus.ACTIVE);
        service.confirm(contractId, request(0L, policyId, 1));
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                contract.getApplicableFeesStatus());
    }
    @Test
    void rejectsUnavailablePricingWithoutMutation() {
        when(pricing.read(propertyId, startDate, fees))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE));
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.confirm(
                        contractId, request(0L, policyId, 1)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                error.getStatusCode());
        assertEquals(ApplicableFeesStatus.UNSPECIFIED,
                contract.getApplicableFeesStatus());
        verify(contracts, never()).save(any());
    }
    @Test
    void rejectsMissingConfirmationFields() {
        var error = assertThrows(
                ResponseStatusException.class,
                () -> service.confirm(
                        contractId,
                        new ApplicableFeesPricingService.Confirmation(
                                fees, 0L, null, policyId, 1)));
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        verifyNoInteractions(pricing);
    }
}
