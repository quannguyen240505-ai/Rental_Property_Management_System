package com.rental.rental.service;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.property.PropertyLifecycleClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;
@Service
public class RentalPropertyReleaseDispatcher {
    private final RentalPropertyReleaseService releases;
    private final ObjectProvider<PropertyLifecycleClient> clients;
    public RentalPropertyReleaseDispatcher(
            RentalPropertyReleaseService releases,
            ObjectProvider<PropertyLifecycleClient> clients) {
        this.releases = releases;
        this.clients = clients;
    }
    @Transactional(propagation = Propagation.NEVER)
    public void dispatch(UUID contractId) {
        var intent = releases.prepare(contractId);
        if ("ACKNOWLEDGED".equals(intent.status())) {
            return;
        }
        var client = clients.getIfAvailable();
        if (client == null) {
            throw new FinanceEvidenceUnavailableException(
                    "Property lifecycle client is not configured");
        }
        var ack = client.release(
                intent.roomId(),
                intent.request()
        );
        releases.acknowledge(contractId, ack);
    }
}
