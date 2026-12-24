package com.rental.auth.exception;

import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.*;

class AccountConflictHandlerTest {
    @Test
    void staleWriteReturnsConflictWithoutExposingPersistenceDetails() {
        var response = new ApiExceptionHandler().concurrentUpdate(
                new OptimisticLockingFailureException("internal persistence details"));
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("ACCOUNT_CONCURRENT_UPDATE", response.getBody().get("code"));
        assertFalse(response.getBody().toString().contains("internal persistence details"));
    }
}
