package com.rental.billing.service;

import java.math.BigInteger;

/** Estimates from confirmed amounts. Execution and proof of refund belong to the settlement workflow. */
public record SettlementAmounts(long projectedRefundVnd, long additionalCollectionVnd) {
    public static SettlementAmounts estimate(long finalOutstandingVnd, long confirmedDeductionVnd,
            long eligibleDepositVnd) {
        if (finalOutstandingVnd < 0 || confirmedDeductionVnd < 0 || eligibleDepositVnd < 0) {
            throw new IllegalArgumentException("Settlement inputs must be nonnegative VND amounts");
        }
        var difference = BigInteger.valueOf(eligibleDepositVnd)
                .subtract(BigInteger.valueOf(finalOutstandingVnd))
                .subtract(BigInteger.valueOf(confirmedDeductionVnd));
        return difference.signum() >= 0
                ? new SettlementAmounts(difference.longValueExact(), 0)
                : new SettlementAmounts(0, difference.negate().longValueExact());
    }
}
