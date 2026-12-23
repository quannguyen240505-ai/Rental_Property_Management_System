package com.rental.rental.dto;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
public record ApplyDepositRequest(@NotNull UUID receiptId) {}
