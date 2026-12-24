package com.rental.rental.integration;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.util.UUID;
/*
 * Transport only.
 *
 * Financial evidence must be validated separately.
 * Do not infer finality or cancellation fences solely
 * from an HTTP 200 response.
 */
@Component
@ConditionalOnProperty(
        name = "rental.outbound.finance-enabled",
        havingValue = "true")
public class HttpFinanceVerificationGateway {
    private final RentalWorkloadHttpClient http;
    private final RentalWorkloadTokenClient tokens;
    private final URI billingBaseUrl;
    private final URI paymentBaseUrl;
    private final String billingSecret;
    private final String paymentSecret;
    public HttpFinanceVerificationGateway(
            RentalWorkloadHttpClient http,
            RentalWorkloadTokenClient tokens,
            @Value("${rental.outbound.billing-base-url:}")
                    String billingBaseUrl,
            @Value("${rental.outbound.payment-base-url:}")
                    String paymentBaseUrl,
            @Value("${rental.outbound.billing-client-secret:}")
                    String billingSecret,
            @Value("${rental.outbound.payment-client-secret:}")
                    String paymentSecret) {
        this.http = http;
        this.tokens = tokens;
        this.billingBaseUrl =
                RentalWorkloadHttpClient.checkedBaseUrl(
                        billingBaseUrl);
        this.paymentBaseUrl =
                RentalWorkloadHttpClient.checkedBaseUrl(
                        paymentBaseUrl);
        if (billingSecret.isBlank()
                || paymentSecret.isBlank()) {
            throw new IllegalStateException(
                    "Finance workload secrets are required");
        }
        this.billingSecret = billingSecret;
        this.paymentSecret = paymentSecret;
    }
    public BillingSettlementVerificationResponse billing(
            UUID settlementId) {
        if (settlementId == null) {
            throw new IllegalArgumentException(
                    "Settlement ID is required");
        }
        return tokens.withToken(
                "rental-billing-settlement",
                billingSecret,
                "billing-service",
                "billing.settlements.read",
                token -> http.get(
                        billingBaseUrl.resolve(
                                "/internal/settlements/"
                                + settlementId
                                + "/verification"),
                        token,
                        BillingSettlementVerificationResponse.class)
        );
    }
    public PaymentSettlementVerificationResponse payment(
            UUID settlementId) {
        if (settlementId == null) {
            throw new IllegalArgumentException(
                    "Settlement ID is required");
        }
        return tokens.withToken(
                "rental-payment-settlement",
                paymentSecret,
                "payment-service",
                "payment.settlements.read",
                token -> http.get(
                        paymentBaseUrl.resolve(
                                "/internal/settlements/"
                                + settlementId
                                + "/payment-verification"),
                        token,
                        PaymentSettlementVerificationResponse.class)
        );
    }
}
