package com.rental.rental.service;

import com.rental.rental.dto.AppliedDepositsResponse;
import com.rental.rental.dto.AppliedDepositsResponse.AppliedReceipt;
import com.rental.rental.dto.AppliedDepositsResponse.SourceType;
import com.rental.rental.service.ContractDepositService.AppliedDepositSnapshot;
import com.rental.rental.service.PaymentReceiptClient.ReceiptMetadata;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class AppliedContractDepositQuery {
    private final ContractDepositService deposits;
    private final PaymentReceiptClient payment;

    public AppliedContractDepositQuery(ContractDepositService deposits, PaymentReceiptClient payment) {
        this.deposits = deposits;
        this.payment = payment;
    }

    public AppliedDepositsResponse get(UUID contractId) {
        var snapshot = deposits.getAppliedDepositSnapshot(contractId);
        if (snapshot.receipts().stream().noneMatch(row -> row.receiptId() != null)) {
            return new AppliedDepositsResponse(snapshot.summary(), snapshot.receipts());
        }

        // The ledger snapshot has already been read. Payment only enriches receipt labels.
        var holds = snapshot.holdId() == null ? List.<ReceiptMetadata>of()
                : metadata(() -> payment.listHoldReceipts(snapshot.holdId()));
        var topups = metadata(() -> payment.listTopupReceipts(contractId));
        var receipts = snapshot.receipts().stream()
                .map(row -> enrich(row, snapshot, holds, topups))
                .toList();
        return new AppliedDepositsResponse(snapshot.summary(), receipts);
    }

    private AppliedReceipt enrich(AppliedReceipt row, AppliedDepositSnapshot snapshot,
                                  List<ReceiptMetadata> holds, List<ReceiptMetadata> topups) {
        if (row.receiptId() == null) return row;
        var hold = holds.stream()
                .filter(receipt -> matches(row, snapshot, receipt))
                .toList();
        var topup = topups.stream()
                .filter(receipt -> matches(row, snapshot, receipt)
                        && snapshot.summary().contractId().equals(receipt.contractId()))
                .toList();
        if (hold.size() == 1 && topup.isEmpty()) {
            String code = hold.getFirst().receiptCode();
            return new AppliedReceipt(row.depositId(), row.receiptId(),
                    code == null || code.isBlank() ? row.receiptCode() : code,
                    SourceType.HOLD, row.appliedAmount(), row.status());
        }
        if (topup.size() == 1 && hold.isEmpty()) {
            return new AppliedReceipt(row.depositId(), row.receiptId(), row.receiptCode(),
                    SourceType.TOPUP, row.appliedAmount(), row.status());
        }
        return row;
    }

    private boolean matches(AppliedReceipt row, AppliedDepositSnapshot snapshot, ReceiptMetadata receipt) {
        return row.receiptId().equals(receipt.id())
                && snapshot.roomId().equals(receipt.roomId())
                && Objects.equals(snapshot.holdId(), receipt.holdId())
                && snapshot.customerId() != null && snapshot.customerId().equals(receipt.customerId());
    }

    private List<ReceiptMetadata> metadata(Supplier<List<ReceiptMetadata>> source) {
        try {
            return source.get();
        } catch (ResponseStatusException failure) {
            // Do not lose proof of application if receipt metadata cannot be resolved.
            return List.of();
        }
    }
}
