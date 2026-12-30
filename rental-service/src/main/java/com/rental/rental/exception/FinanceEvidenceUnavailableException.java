package com.rental.rental.exception;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;
@ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
public class FinanceEvidenceUnavailableException
        extends RuntimeException {
    public FinanceEvidenceUnavailableException(String message) {
        super(message);
    }
}
