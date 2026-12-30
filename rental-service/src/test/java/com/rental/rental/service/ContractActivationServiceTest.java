package com.rental.rental.service;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.property.*;
import com.rental.rental.repository.RentalContractRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
@ExtendWith(MockitoExtension.class)
class ContractActivationServiceTest {
    @Mock
    private RentalPropertyActivationService lifecycle;
    @Mock
    private RentalContractRepository contracts;
    @Mock
    private ObjectProvider<PropertyLifecycleClient> clients;
    @Mock
    private PropertyLifecycleClient client;
    @InjectMocks
    private ContractActivationService activationService;
    private UUID contractId;
    private UUID roomId;
    private PropertyOccupyRequest request;
    private PropertyLifecycleAck ack;
    private RentalContract contract;
    @BeforeEach
    void setUp() {
        contractId = UUID.randomUUID();
        roomId = UUID.randomUUID();
        request = new PropertyOccupyRequest(
                UUID.randomUUID(),
                contractId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                null
        );
        ack = new PropertyLifecycleAck(
                request.operationId(),
                contractId,
                request.propertyId(),
                roomId,
                request.occupancyId(),
                "OCCUPIED",
                Instant.now()
        );
        contract = new RentalContract();
        contract.setStatus(ContractStatus.ACTIVE);
    }
    private void pendingIntent() {
        when(lifecycle.prepare(contractId))
                .thenReturn(
                        new RentalPropertyActivationService
                                .ActivationIntent(
                                roomId,
                                request,
                                0L,
                                "PENDING")
                );
    }
    @Test
    void activateDispatchesBeforeAcknowledging() {
        pendingIntent();
        when(clients.getIfAvailable()).thenReturn(client);
        when(client.occupy(roomId, request))
                .thenReturn(ack);
        when(lifecycle.acknowledge(contractId, ack))
                .thenReturn(contract);
        assertSame(
                contract,
                activationService.activate(contractId)
        );
        var order = inOrder(lifecycle, client);
        order.verify(lifecycle).prepare(contractId);
        order.verify(client).occupy(roomId, request);
        order.verify(lifecycle).acknowledge(contractId, ack);
    }
    @Test
    void activateRejectsMissingContract() {
        when(lifecycle.prepare(contractId))
                .thenThrow(new ResourceNotFoundException(
                        "Contract not found"));
        assertThrows(
                ResourceNotFoundException.class,
                () -> activationService.activate(contractId)
        );
        verifyNoInteractions(client, clients);
    }
    @Test
    void activateRejectsInvalidContract() {
        when(lifecycle.prepare(contractId))
                .thenThrow(new ContractConflictException(
                        "Invalid contract"));
        assertThrows(
                ContractConflictException.class,
                () -> activationService.activate(contractId)
        );
        verifyNoInteractions(client, clients);
    }
    @Test
    void activateFailsClosedWithoutPropertyClient() {
        pendingIntent();
        when(clients.getIfAvailable()).thenReturn(null);
        assertThrows(
                FinanceEvidenceUnavailableException.class,
                () -> activationService.activate(contractId)
        );
        verifyNoInteractions(client);
        verify(lifecycle, never()).acknowledge(
                any(), any());
    }
    @Test
    void activateDoesNotAcknowledgeAfterTimeout() {
        pendingIntent();
        when(clients.getIfAvailable()).thenReturn(client);
        when(client.occupy(roomId, request))
                .thenThrow(new IllegalStateException(
                        "Simulated timeout"));
        assertThrows(
                IllegalStateException.class,
                () -> activationService.activate(contractId)
        );
        verify(lifecycle, never()).acknowledge(
                any(), any());
    }
    @Test
    void activateRetriesUsingSameRequest() {
        pendingIntent();
        when(clients.getIfAvailable()).thenReturn(client);
        when(client.occupy(roomId, request))
                .thenThrow(new IllegalStateException(
                        "Simulated lost response"))
                .thenReturn(ack);
        when(lifecycle.acknowledge(contractId, ack))
                .thenReturn(contract);
        assertThrows(
                IllegalStateException.class,
                () -> activationService.activate(contractId)
        );
        assertSame(
                contract,
                activationService.activate(contractId)
        );
        verify(client, times(2)).occupy(
                roomId, request);
        verify(lifecycle, times(1)).acknowledge(
                contractId, ack);
    }
    @Test
    void activateAlreadyAcknowledgedDoesNotDispatch() {
        when(lifecycle.prepare(contractId))
                .thenReturn(
                        new RentalPropertyActivationService
                                .ActivationIntent(
                                roomId,
                                request,
                                0L,
                                "ACKNOWLEDGED")
                );
        when(contracts.findById(contractId))
                .thenReturn(Optional.of(contract));
        assertSame(
                contract,
                activationService.activate(contractId)
        );
        verifyNoInteractions(client, clients);
    }
    @Test
    void activatePropagatesInvalidAckConflict() {
        pendingIntent();
        when(clients.getIfAvailable()).thenReturn(client);
        when(client.occupy(roomId, request))
                .thenReturn(ack);
        when(lifecycle.acknowledge(contractId, ack))
                .thenThrow(new ContractConflictException(
                        "Invalid ACK"));
        assertThrows(
                ContractConflictException.class,
                () -> activationService.activate(contractId)
        );
    }
}
