package com.rental.payment.service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.rental.payment.integration.DepositHoldVerifier;
import com.rental.payment.repository.CashHandoverRepository;
import com.rental.payment.repository.CashHandoverRepository.Handover;
import com.rental.payment.repository.CashHandoverRepository.Item;
import com.rental.payment.repository.DepositReceiptRepository;

@Service
public class CashHandoverService {
    private final CashHandoverRepository handovers;
    private final DepositReceiptRepository receipts;
    private final DepositHoldVerifier property;

    public record HandoverDetails(Handover handover, List<Item> items) {}

    public CashHandoverService(CashHandoverRepository handovers, DepositReceiptRepository receipts,
                              DepositHoldVerifier property) {
        this.handovers = handovers;
        this.receipts = receipts;
        this.property = property;
    }

    public List<Item> available(Authentication actor) {
        UUID staff = staffOrOwner(actor);
        return handovers.available(staff).stream()
                .filter(item -> staff == null || visible(item, actor)).toList();
    }

    public List<HandoverDetails> list(Authentication actor) {
        UUID staff = staffOrOwner(actor);
        var result = new ArrayList<HandoverDetails>();
        for (var handover : handovers.list(staff)) {
            var items = handovers.byHandover(handover.id());
            if (staff == null || (!items.isEmpty() && visible(items.getFirst(), actor))) {
                result.add(new HandoverDetails(handover, items));
            }
        }
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HandoverDetails create(List<UUID> receiptIds, Authentication actor) {
        UUID staff = DepositReceiptService.requireRole(actor, "STAFF");
        if (receiptIds == null || receiptIds.isEmpty() || receiptIds.size() > 50
                || receiptIds.stream().anyMatch(java.util.Objects::isNull)
                || receiptIds.stream().distinct().count() != receiptIds.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_HANDOVER_ITEMS");
        }
        var items = new ArrayList<Item>();
        long total = 0;
        for (UUID id : receiptIds.stream().sorted().toList()) {
            var item = handovers.lockAvailable(id, staff).orElseThrow(CashHandoverService::unavailableReceipt);
            requireScope(item, actor);
            if (!items.isEmpty() && !items.getFirst().propertyId().equals(item.propertyId())) {
                throw unavailableReceipt();
            }
            items.add(item);
            try {
                total = Math.addExact(total, item.amount());
            } catch (ArithmeticException ex) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "HANDOVER_AMOUNT_OVERFLOW");
            }
        }
        UUID id = UUID.randomUUID();
        try {
            handovers.insert(id, items.getFirst().propertyId(), staff, total, items);
        } catch (DuplicateKeyException ex) {
            throw unavailableReceipt();
        }
        for (var item : items) {
            receipts.insertAudit(item.receiptId(), staff, "CASH_HANDOVER_REQUESTED", "", id.toString());
        }
        return new HandoverDetails(requireHandover(id, false), items);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HandoverDetails reconcile(UUID id, Authentication actor) {
        UUID owner = DepositReceiptService.requireRole(actor, "OWNER");
        var handover = requireHandover(id, true);
        var items = handovers.byHandover(id);
        if ("RECEIVED".equals(handover.status())) return new HandoverDetails(handover, items);
        if (!"PENDING".equals(handover.status()) || items.isEmpty() || owner.equals(handover.staffId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "HANDOVER_NOT_RECONCILABLE");
        }
        handovers.receive(id, owner);
        for (var item : items) {
            receipts.insertAudit(item.receiptId(), owner, "CASH_HANDOVER_RECEIVED", "PENDING", id.toString());
        }
        return new HandoverDetails(requireHandover(id, false), items);
    }

    private UUID staffOrOwner(Authentication actor) {
        if (DepositReceiptService.hasRole(actor, "OWNER")) {
            DepositReceiptService.requireRole(actor, "OWNER");
            return null;
        }
        return DepositReceiptService.requireRole(actor, "STAFF");
    }

    private boolean visible(Item item, Authentication actor) {
        try {
            requireScope(item, actor);
            return true;
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode() == HttpStatus.FORBIDDEN || ex.getStatusCode() == HttpStatus.NOT_FOUND) return false;
            throw ex;
        }
    }

    private void requireScope(Item item, Authentication actor) {
        var hold = property.verifyForCollection(item.holdId(), actor);
        if (!item.propertyId().equals(hold.propertyId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "PROPERTY_FORBIDDEN");
        }
    }

    private Handover requireHandover(UUID id, boolean lock) {
        return handovers.find(id, lock).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "HANDOVER_NOT_FOUND"));
    }

    private static ResponseStatusException unavailableReceipt() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "HANDOVER_RECEIPT_NOT_AVAILABLE");
    }
}
