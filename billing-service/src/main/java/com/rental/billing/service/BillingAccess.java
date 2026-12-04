package com.rental.billing.service;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceStatus;

public final class BillingAccess {
    private BillingAccess() {}
    public static boolean role(Authentication auth,String role) {
        return auth!=null && auth.isAuthenticated() && auth.getAuthorities().stream().anyMatch(a->("ROLE_"+role).equals(a.getAuthority()));
    }
    public static String user(Authentication auth) {
        if(auth==null || !auth.isAuthenticated()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"UNAUTHORIZED");
        try { return UUID.fromString(auth.getName()).toString(); }
        catch(IllegalArgumentException ex) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"UNAUTHORIZED"); }
    }
    public static String owner(Authentication auth) { return require(auth,"OWNER"); }
    public static boolean staffOperator(Authentication auth) {
        user(auth);
        if (role(auth, "OWNER")) return false;
        if (role(auth, "STAFF")) return true;
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
    }
    public static String tenant(Authentication auth) { return require(auth,"TENANT"); }
    public static void requireInvoiceRead(Invoice invoice, Authentication auth, MeterPropertyVerifier property) {
        String subject = user(auth);
        if (!role(auth, "OWNER") && role(auth, "STAFF")) {
            property.verify(invoice.getRoomId(), invoice.getPropertyId());
            return;
        }
        boolean ownPublishedInvoice = role(auth, "TENANT")
                && subject.equals(invoice.getTenantUserId())
                && invoice.getStatus() != InvoiceStatus.DRAFT
                && invoice.getStatus() != InvoiceStatus.CANCELLED;
        if (!role(auth, "OWNER") && !ownPublishedInvoice) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
    }
    private static String require(Authentication auth,String role) {
        String user=user(auth);
        if(!role(auth,role)) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"FORBIDDEN");
        return user;
    }
}
