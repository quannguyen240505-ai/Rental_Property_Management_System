package com.rental.payment.controller;

import java.io.IOException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.integration.PayOSPaymentProvider;
import com.rental.payment.integration.PayOSReconciliationService;
import com.rental.payment.integration.PaymentProvider;

@RestController
@ConditionalOnProperty(name = "PAYOS_WEBHOOK_ENABLED", havingValue = "true")
public class PayOSWebhookController {
    public static final String PATH = "/api/payments/provider/payos/webhook";

    private final ObjectProvider<PayOSPaymentProvider> provider;
    private final PayOSReconciliationService reconciliation;

    public PayOSWebhookController(ObjectProvider<PayOSPaymentProvider> provider, PayOSReconciliationService reconciliation) {
        this.provider = provider;
        this.reconciliation = reconciliation;
    }

    @PostMapping(value = PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void webhook(HttpServletRequest request) {
        var adapter = provider.getIfUnique();
        if (adapter == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PAYOS_UNAVAILABLE");
        int max = PayOSReconciliationService.MAX_WEBHOOK_BYTES;
        if (request.getContentLengthLong() > max) throw tooLarge();
        try {
            byte[] body = request.getInputStream().readNBytes(max + 1);
            if (body.length > max) throw tooLarge();
            reconciliation.receive(adapter, body);
        } catch (PaymentProvider.InvalidCallback | IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PAYOS_WEBHOOK");
        } catch (PayOSReconciliationService.UnknownOrder ex) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "UNKNOWN_PAYOS_ORDER");
        } catch (DataAccessException | TransactionException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_STORAGE_UNAVAILABLE");
        }
    }

    private ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "PAYOS_WEBHOOK_TOO_LARGE");
    }
}
