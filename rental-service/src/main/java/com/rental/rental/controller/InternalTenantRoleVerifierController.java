package com.rental.rental.controller;

import com.rental.rental.service.TenantRoleVerifier;
import com.rental.rental.service.TenantRoleVerifier.Verification;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
public class InternalTenantRoleVerifierController {
    public static final String PATH = "/internal/tenant-role/verify";
    private static final UUID ZERO_UUID = new UUID(0, 0);
    private static final String UUID_PATTERN =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    private final TenantRoleVerifier verifier;
    private final boolean enabled;

    public InternalTenantRoleVerifierController(TenantRoleVerifier verifier,
            @Value("${rental.tenant-role-verifier.enabled:false}") boolean enabled) {
        this.verifier = verifier;
        this.enabled = enabled;
    }

    @PostMapping(PATH)
    public ResponseEntity<?> verify(@Valid @RequestBody VerifyRequest request) {
        UUID targetUserId = UUID.fromString(request.targetUserId());
        UUID contractId = UUID.fromString(request.contractId());
        if (ZERO_UUID.equals(targetUserId) || ZERO_UUID.equals(contractId)) {
            return invalidRequest();
        }
        if (!enabled) {
            return unavailable();
        }
        Verification result = verifier.verify(targetUserId, contractId);
        if (result.reasonCode() == TenantRoleVerifier.ReasonCode.OCCUPANCY_EVIDENCE_CONFLICT) {
            return error(HttpStatus.CONFLICT, result.reasonCode().name());
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<Map<String, String>> unavailable() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE");
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            HttpMediaTypeNotSupportedException.class})
    ResponseEntity<Map<String, String>> invalidRequest() {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
    }

    private ResponseEntity<Map<String, String>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code));
    }

    public record VerifyRequest(@NotNull @Pattern(regexp = UUID_PATTERN) String targetUserId,
                                @NotNull @Pattern(regexp = UUID_PATTERN) String contractId) {}
}
