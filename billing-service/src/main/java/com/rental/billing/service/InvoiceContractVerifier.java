package com.rental.billing.service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.entity.Invoice;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;

/** Billing validates the actual contract instead of trusting a hand-crafted invoice payload. */
@Component
public class InvoiceContractVerifier {
    private final RestTemplate http;
    private final String rentalUrl;
    private final String propertyUrl;
    public InvoiceContractVerifier(@Value("${rental.base-url:http://localhost:8083}") String rentalUrl,
            @Value("${property.base-url:http://localhost:8082}") String propertyUrl) {
        this.rentalUrl=rentalUrl;this.propertyUrl=propertyUrl;
        var factory=new SimpleClientHttpRequestFactory();factory.setConnectTimeout(3000);factory.setReadTimeout(5000);
        http=new RestTemplate(factory);
    }
    @JsonIgnoreProperties(ignoreUnknown=true)
    public record Contract(UUID id,UUID roomId,UUID tenantProfileId,String status,LocalDate startDate,LocalDate endDate) {}
    @JsonIgnoreProperties(ignoreUnknown=true)
    public record Tenant(UUID id,UUID userId) {}
    @JsonIgnoreProperties(ignoreUnknown=true)
    public record Room(UUID id,UUID propertyId) {}
    public void verify(InvoiceRequest request) {
        verify(request.contractId(),request.roomId(),request.propertyId(),request.tenantUserId(),request.billingPeriod());
    }
    public void verify(Invoice invoice) {
        verify(UUID.fromString(invoice.getContractId()),UUID.fromString(invoice.getRoomId()),
                UUID.fromString(invoice.getPropertyId()),UUID.fromString(invoice.getTenantUserId()),invoice.getBillingPeriod());
    }
    private void verify(UUID id,UUID roomId,UUID propertyId,UUID userId,String period) {
        Contract c=get(rentalUrl+"/api/contracts/"+id,Contract.class);
        if(c==null || !id.equals(c.id()) || c.roomId()==null || c.tenantProfileId()==null
                || c.status()==null || c.startDate()==null || c.endDate()==null || c.endDate().isBefore(c.startDate())) throw invalid();
        if(!"ACTIVE".equals(c.status())) throw new ResponseStatusException(HttpStatus.CONFLICT,"ACTIVE_CONTRACT_REQUIRED");
        if(!roomId.equals(c.roomId())) throw mismatch();
        Tenant t=get(rentalUrl+"/api/tenant-profiles/"+c.tenantProfileId(),Tenant.class);
        Room r=get(propertyUrl+"/api/rooms/"+roomId,Room.class);
        if(t==null || !c.tenantProfileId().equals(t.id()) || t.userId()==null
                || r==null || !roomId.equals(r.id()) || r.propertyId()==null) throw invalid();
        if(!userId.equals(t.userId()) || !propertyId.equals(r.propertyId())) throw mismatch();
        YearMonth month;
        try { month=YearMonth.parse(period); }
        catch(java.time.DateTimeException ex) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_BILLING_PERIOD"); }
        if(month.atEndOfMonth().isBefore(c.startDate()) || month.atDay(1).isAfter(c.endDate()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"BILLING_PERIOD_OUTSIDE_CONTRACT");
    }
    private <T> T get(String url,Class<T> type) {
        if(!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"HTTP_REQUEST_REQUIRED");
        String bearer=attrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        if(bearer==null || !bearer.startsWith("Bearer ") || bearer.substring(7).isBlank())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"BEARER_REQUIRED");
        var headers=new HttpHeaders();headers.set(HttpHeaders.AUTHORIZATION,bearer);
        try { return http.exchange(url,HttpMethod.GET,new HttpEntity<>(headers),type).getBody(); }
        catch(HttpClientErrorException ex) {
            int code=ex.getStatusCode().value();
            if(code==401 || code==403 || code==404 || code==409)
                throw new ResponseStatusException(HttpStatus.valueOf(code),"CONTRACT_CONTEXT_REJECTED",ex);
            throw invalid();
        } catch(RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"CONTRACT_CONTEXT_UNAVAILABLE",ex);
        }
    }
    private ResponseStatusException invalid(){return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"INVALID_CONTRACT_CONTEXT");}
    private ResponseStatusException mismatch(){return new ResponseStatusException(HttpStatus.CONFLICT,"INVOICE_CONTRACT_MISMATCH");}
}
