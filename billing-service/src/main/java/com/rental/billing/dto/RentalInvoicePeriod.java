package com.rental.billing.dto;

import java.util.List;

public record RentalInvoicePeriod(ContractBillingContext context, List<InvoiceResponse> invoices) {}
