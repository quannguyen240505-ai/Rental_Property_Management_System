package com.rental.rental.service;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.exception.ResourceNotFoundException;
import com.rental.rental.property.PropertyLifecycleClient;
import com.rental.rental.repository.RentalContractRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
@Service
public class ContractActivationService {
    private final RentalPropertyActivationService lifecycle;
    private final RentalContractRepository contracts;
    private final ObjectProvider<PropertyLifecycleClient> clients;
    public ContractActivationService(
            RentalPropertyActivationService lifecycle,
            RentalContractRepository contracts,
            ObjectProvider<PropertyLifecycleClient> clients) {
        this.lifecycle = lifecycle;
        this.contracts = contracts;
        this.clients = clients;
    }
    /*
     * The intent must commit before calling Property.
     * Never wrap both services in one local transaction.
     */
    @Transactional(propagation = Propagation.NEVER)
    public RentalContract activate(UUID contractId) {
        var intent = lifecycle.prepare(contractId);
        if ("ACKNOWLEDGED".equals(intent.status())) {
            return contracts.findById(contractId)
                    .orElseThrow(() ->
                            new ResourceNotFoundException(
                                    "Rental contract not found"));
        }
        var client = clients.getIfAvailable();
        if (client == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Property lifecycle client is not configured");
        }
        var ack = client.occupy(
                intent.roomId(),
                intent.request()
        );
        return lifecycle.acknowledge(
                contractId,
                ack
        );
    }
}
