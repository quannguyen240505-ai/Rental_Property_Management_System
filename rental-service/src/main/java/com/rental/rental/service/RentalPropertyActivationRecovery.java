package com.rental.rental.service;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.property.PropertyLifecycleClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
@Service
public class RentalPropertyActivationRecovery {
    private final RentalPropertyActivationService activations;
    private final ObjectProvider<PropertyLifecycleClient> clients;
    public RentalPropertyActivationRecovery(
            RentalPropertyActivationService activations,
            ObjectProvider<PropertyLifecycleClient> clients) {
        this.activations = activations;
        this.clients = clients;
    }
    @Transactional(propagation = Propagation.NEVER)
    public void recover(UUID contractId) {
        var intent = activations.prepareRecovery(contractId);
        if ("ACKNOWLEDGED".equals(intent.status())) {
            return;
        }
        PropertyLifecycleClient client =
                clients.getIfAvailable();
        if (client == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Property lifecycle client is not configured");
        }
        var ack = client.occupy(
                intent.roomId(),
                intent.request());
        activations.acknowledge(
                contractId,
                ack);
    }
}
