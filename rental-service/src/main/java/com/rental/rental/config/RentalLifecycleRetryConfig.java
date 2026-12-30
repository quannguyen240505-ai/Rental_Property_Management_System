package com.rental.rental.config;
import com.rental.rental.service.RentalPropertyLifecycleRetryService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(
        name = {
                "rental.outbound.property-enabled",
                "rental.lifecycle.retry-enabled"
        },
        havingValue = "true")
public class RentalLifecycleRetryConfig {
    private final RentalPropertyLifecycleRetryService retries;
    private final int batchSize;
    public RentalLifecycleRetryConfig(
            RentalPropertyLifecycleRetryService retries,
            @Value("${rental.lifecycle.retry-batch-size:10}")
                    int batchSize) {
        if (batchSize < 1 || batchSize > 20) {
            throw new IllegalStateException(
                    "Lifecycle retry batch size must be 1-20");
        }
        this.retries = retries;
        this.batchSize = batchSize;
    }
    @Scheduled(
            initialDelayString =
                    "${rental.lifecycle.retry-initial-delay-ms:15000}",
            fixedDelayString =
                    "${rental.lifecycle.retry-delay-ms:30000}")
    public void retryPendingIntents() {
        retries.runOnce(batchSize);
    }
}
