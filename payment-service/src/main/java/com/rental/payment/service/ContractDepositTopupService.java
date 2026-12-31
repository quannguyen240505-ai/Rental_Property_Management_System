package com.rental.payment.service;

import java.util.*;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.dto.response.DepositReceiptResponse;
import com.rental.payment.entity.*;
import com.rental.payment.integration.ContractDepositContextClient;
import com.rental.payment.integration.ContractDepositContextClient.Context;
import com.rental.payment.repository.*;
import com.rental.payment.repository.ContractDepositTopupRepository.Receipt;
import com.rental.payment.repository.ContractDepositTopupRepository.PersonalReceipt;
import com.rental.payment.service.DepositReceiptService.CustomerReceipt;

@Service
public class ContractDepositTopupService {
    public record Request(@NotNull @Positive Long amount, @NotNull DepositPaymentMethod paymentMethod,
            @Size(max=500) String evidenceUrl, @NotNull UUID idempotencyKey) {}
    public record Eligibility(UUID receiptId, UUID contractId, UUID holdId, UUID roomId, UUID customerId,
            long amount, String status, boolean verified, boolean eligible) {}
    private final ContractDepositTopupRepository repo;
    private final DepositReceiptRepository holds;
    private final ContractDepositContextClient contexts;
    public ContractDepositTopupService(ContractDepositTopupRepository repo, DepositReceiptRepository holds,
            ContractDepositContextClient contexts) { this.repo=repo; this.holds=holds; this.contexts=contexts; }

    public List<Receipt> list(UUID contractId, Authentication auth) {
        owner(auth);
        Context context=contexts.load(contractId,false);
        List<Receipt> rows=repo.list(contractId);
        rows.forEach(r -> matching(r,context));
        return rows;
    }

    @Transactional(readOnly = true)
    public List<CustomerReceipt> mine(Authentication auth) {
        String role = DepositReceiptService.hasRole(auth, "TENANT") ? "TENANT" : "CUSTOMER";
        UUID customer = DepositReceiptService.requireRole(auth, role);
        return repo.byCustomer(customer).stream().map(this::personalResponse).toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CustomerReceipt confirmCash(UUID receiptId, Authentication auth) {
        UUID customer = DepositReceiptService.requireRole(auth, "CUSTOMER");
        PersonalReceipt personal = repo.lockForCustomer(receiptId, customer)
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "TOPUP_NOT_FOUND"));
        Receipt receipt = personal.receipt();
        if (receipt.customerConfirmedAt() != null) return personalResponse(personal);
        if (receipt.paymentMethod() != DepositPaymentMethod.CASH || !"REPORTED".equals(receipt.status())) {
            throw error(HttpStatus.CONFLICT, "TOPUP_NOT_CONFIRMABLE");
        }
        repo.confirmCash(receiptId);
        repo.audit(receiptId, customer, "CUSTOMER_CONFIRMATION");
        return personalResponse(repo.lockForCustomer(receiptId, customer).orElseThrow());
    }

    private CustomerReceipt personalResponse(PersonalReceipt personal) {
        Receipt r = personal.receipt();
        return new CustomerReceipt(new DepositReceiptResponse(r.id(), null, r.propertyId(), r.roomId(),
                r.holdId(), r.customerId(), null, r.amount(), r.paymentMethod(),
                DepositReceiptStatus.valueOf(r.status()), null, personal.createdAt(), null, r.customerConfirmedAt(), null),
                r.customerConfirmedAt() != null, r.contractId());
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Receipt collect(UUID contractId, Request request, Authentication auth) {
        UUID owner=owner(auth);
        if(request==null || request.amount()==null || request.amount()<=0 || request.paymentMethod()==null
                || request.idempotencyKey()==null || (request.evidenceUrl()!=null && request.evidenceUrl().length()>500))
            throw error(HttpStatus.BAD_REQUEST,"INVALID_TOPUP");
        repo.lock(contractId);
        Context context=contexts.load(contractId,true);
        List<Receipt> rows=repo.list(contractId);
        for(Receipt r: rows) {
            matching(r,context);
            if(r.idempotencyKey().equals(request.idempotencyKey())) {
                if(r.amount()!=request.amount() || r.paymentMethod()!=request.paymentMethod()
                        || !Objects.equals(r.evidenceUrl(),request.evidenceUrl()) || !r.collectedBy().equals(owner))
                    throw error(HttpStatus.CONFLICT,"IDEMPOTENCY_KEY_REUSED");
                return r;
            }
        }
        long remaining=remaining(context,rows);
        if(request.amount()>remaining) throw error(HttpStatus.CONFLICT,"TOPUP_EXCEEDS_UNCOLLECTED_DEPOSIT");
        Receipt receipt=new Receipt(UUID.randomUUID(),contractId,context.propertyId(),context.roomId(),
                context.customerId(),context.holdId(),owner,request.amount(),request.paymentMethod(),
                request.evidenceUrl(),request.idempotencyKey(),"REPORTED");
        repo.insert(receipt);
        repo.audit(receipt.id(),owner,"COLLECTED");
        return receipt;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Receipt verify(UUID contractId, UUID receiptId, Authentication auth) {
        UUID owner=owner(auth);
        repo.lock(contractId);
        Context context=contexts.load(contractId,false);
        List<Receipt> rows=repo.list(contractId);
        Receipt r=find(rows,receiptId);
        matching(r,context);
        if("OWNER_VERIFIED".equals(r.status())) return r;
        if (r.paymentMethod() == DepositPaymentMethod.CASH && r.customerConfirmedAt() == null) {
            throw error(HttpStatus.CONFLICT, "TOPUP_CASH_CONFIRMATION_REQUIRED");
        }
        Context current=contexts.load(contractId,true);
        matching(r,current);
        remaining(current,rows); // Fail closed if the requirement changed below already collected money.
        repo.verify(receiptId,owner);
        repo.audit(receiptId,owner,"OWNER_VERIFIED");
        return new Receipt(r.id(),r.contractId(),r.propertyId(),r.roomId(),r.customerId(),r.holdId(),
                r.collectedBy(),r.amount(),r.paymentMethod(),r.evidenceUrl(),r.idempotencyKey(),"OWNER_VERIFIED",
                r.customerConfirmedAt());
    }

    public Eligibility eligibility(UUID contractId, UUID receiptId, Authentication auth) {
        owner(auth);
        Context context=contexts.load(contractId,false);
        Receipt r=find(repo.list(contractId),receiptId);
        matching(r,context);
        boolean verified="OWNER_VERIFIED".equals(r.status());
        boolean draft="DRAFT".equals(context.status());
        if(draft) matching(r,contexts.load(contractId,true));
        return new Eligibility(r.id(),contractId,r.holdId(),r.roomId(),r.customerId(),r.amount(),r.status(),verified,verified && draft);
    }

    private long remaining(Context context,List<Receipt> rows) {
        long collected=0;
        if(context.holdId()!=null) {
            var base=holds.findByHoldId(context.holdId()).orElseThrow(() -> error(HttpStatus.CONFLICT,"VERIFIED_HOLD_RECEIPT_REQUIRED"));
            if(base.status()!=DepositReceiptStatus.OWNER_VERIFIED || !base.roomId().equals(context.roomId())
                    || !base.propertyId().equals(context.propertyId()) || !base.customerId().equals(context.customerId()))
                throw error(HttpStatus.CONFLICT,"VERIFIED_HOLD_RECEIPT_REQUIRED");
            collected=base.amount();
        }
        try {
            for(Receipt r:rows) { matching(r,context); collected=Math.addExact(collected,r.amount()); }
        } catch(ArithmeticException ex) { throw error(HttpStatus.CONFLICT,"INVALID_DEPOSIT_BALANCE"); }
        if(collected<0 || collected>context.depositRequired()) throw error(HttpStatus.CONFLICT,"INVALID_DEPOSIT_BALANCE");
        return context.depositRequired()-collected;
    }
    private Receipt find(List<Receipt> rows,UUID id) {
        return rows.stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow(() -> error(HttpStatus.NOT_FOUND,"TOPUP_NOT_FOUND"));
    }
    private void matching(Receipt r,Context c) {
        if(!r.contractId().equals(c.contractId()) || !r.propertyId().equals(c.propertyId())
                || !r.roomId().equals(c.roomId()) || !r.customerId().equals(c.customerId()) || !Objects.equals(r.holdId(),c.holdId()))
            throw error(HttpStatus.CONFLICT,"TOPUP_CONTRACT_MISMATCH");
    }
    private UUID owner(Authentication auth) {
        if(auth==null || !auth.isAuthenticated()) throw error(HttpStatus.UNAUTHORIZED,"UNAUTHORIZED");
        if(auth.getAuthorities().stream().noneMatch(a -> "ROLE_OWNER".equals(a.getAuthority())))
            throw error(HttpStatus.FORBIDDEN,"FORBIDDEN");
        try { return UUID.fromString(auth.getName()); }
        catch(IllegalArgumentException ex) { throw error(HttpStatus.UNAUTHORIZED,"UNAUTHORIZED"); }
    }
    private ResponseStatusException error(HttpStatus status,String reason) { return new ResponseStatusException(status,reason); }
}
