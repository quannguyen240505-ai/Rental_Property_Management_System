package com.rental.payment;

import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.entity.DepositPaymentMethod;
import com.rental.payment.integration.ContractDepositContextClient;
import com.rental.payment.integration.ContractDepositContextClient.Context;
import com.rental.payment.repository.*;
import com.rental.payment.service.ContractDepositTopupService;
import com.rental.payment.service.SettlementDepositEvidenceService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicit opt-in; an isolated local rental_payment_it_* database is mandatory. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ContractDepositTopupMySqlIT {
    private static DataSource source;
    private AnnotationConfigApplicationContext beans;
    private JdbcTemplate jdbc;
    private ContractDepositTopupService service;
    private ContractDepositContextClient contexts;
    private UUID contract;
    private Authentication owner;

    @BeforeAll void initialize() {
        String url=required("PAYMENT_IT_DB_URL");
        if(!url.matches("jdbc:mysql://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?/rental_payment_it_[A-Za-z0-9_]+(\\?.*)?"))
            throw new IllegalArgumentException("Only a local rental_payment_it_* database is permitted");
        source=new DriverManagerDataSource(url,required("PAYMENT_IT_DB_USER"),required("PAYMENT_IT_DB_PASSWORD"));
        jdbc=new JdbcTemplate(source);
        assertTrue(jdbc.queryForObject("SELECT DATABASE()",String.class).startsWith("rental_payment_it_"));
        Flyway.configure().dataSource(source).locations("classpath:db/migration").cleanDisabled(true).load().migrate();
        beans=new AnnotationConfigApplicationContext(Config.class);
        service=beans.getBean(ContractDepositTopupService.class); contexts=beans.getBean(ContractDepositContextClient.class);
        assertTrue(AopUtils.isAopProxy(service));
    }
    @BeforeEach void fixture() {
        reset(contexts);contract=UUID.randomUUID();
        owner=new UsernamePasswordAuthenticationToken(UUID.randomUUID().toString(),null,List.of(new SimpleGrantedAuthority("ROLE_OWNER")));
        Context context=new Context(contract,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),null,1000000L,"DRAFT");
        when(contexts.load(contract,true)).thenReturn(context);when(contexts.load(contract,false)).thenReturn(context);
    }
    @Test void concurrentSameKeyCreatesOneReceiptAndOneAudit() throws Exception {
        UUID key=UUID.randomUUID();
        var results=race(()->service.collect(contract,request(1000000,key),owner).id().toString(),
                         ()->service.collect(contract,request(1000000,key),owner).id().toString());
        assertEquals(results.get(0),results.get(1));
        assertEquals(1L,count("contract_deposit_topups"));
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM contract_deposit_topup_audit WHERE receipt_id=?",Long.class,results.get(0)));
    }
    @Test void concurrentDifferentKeysCannotExceedRemainingDeposit() throws Exception {
        var results=race(()->collectOrConflict(700000),()->collectOrConflict(700000));
        assertEquals(1L,results.stream().filter("CREATED"::equals).count());
        assertEquals(1L,results.stream().filter("CONFLICT"::equals).count());
        assertEquals(700000L,jdbc.queryForObject("SELECT SUM(amount) FROM contract_deposit_topups WHERE contract_id=?",Long.class,contract.toString()));
    }
    @Test void concurrentOwnerVerificationWritesExactlyOneVerificationAudit() throws Exception {
        var receipt = service.collect(contract,request(1000000,UUID.randomUUID()),owner);
        UUID id = receipt.id();
        service.confirmCash(id, identity(receipt.customerId(), "CUSTOMER"));
        var results=race(()->service.verify(contract,id,owner).status(),()->service.verify(contract,id,owner).status());
        assertEquals(List.of("OWNER_VERIFIED","OWNER_VERIFIED"),results);
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM contract_deposit_topup_audit WHERE receipt_id=? AND event_type='OWNER_VERIFIED'",Long.class,id.toString()));
    }
    @Test void concurrentCustomerConfirmationKeepsOneReceiptAndOneAudit() throws Exception {
        var receipt = service.collect(contract, request(1000000, UUID.randomUUID()), owner);
        UUID id = receipt.id();
        var customer = identity(receipt.customerId(), "CUSTOMER");
        var tenant = identity(receipt.customerId(), "TENANT");
        var stranger = identity(UUID.randomUUID(), "CUSTOMER");
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> service.confirmCash(id, stranger)).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.confirmCash(id, tenant)).getStatusCode().value());
        assertTrue(service.mine(stranger).isEmpty());
        assertFalse(service.mine(tenant).getFirst().customerConfirmed());
        var results = race(() -> service.confirmCash(id, customer).customerConfirmed() + "",
                () -> service.confirmCash(id, customer).customerConfirmed() + "");
        assertEquals(List.of("true", "true"), results);
        var personal = service.mine(tenant).getFirst();
        assertEquals(id, personal.receipt().id());
        assertEquals(contract, personal.contractId());
        assertTrue(personal.customerConfirmed());
        assertEquals(1_000_000, personal.receipt().amount());
        assertEquals(1L, count("contract_deposit_topups"));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM contract_deposit_topup_audit
                WHERE receipt_id=? AND event_type='CUSTOMER_CONFIRMATION' AND changed_by=?
                """, Long.class, id.toString(), receipt.customerId().toString()));
        assertFalse(service.eligibility(contract, id, owner).eligible());
    }

    private Authentication identity(UUID user, String role) {
        return new UsernamePasswordAuthenticationToken(user.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }
    @Test void verifiedTopupForSameHoldIsNotHoldApprovalEvidence() {
        UUID hold = UUID.randomUUID();
        var context = new Context(contract, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                hold, 100L, "DRAFT");
        when(contexts.load(contract, true)).thenReturn(context);
        when(contexts.load(contract, false)).thenReturn(context);
        UUID base = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO deposit_receipts
                    (id, receipt_code, property_id, room_id, hold_id, customer_id, collected_by,
                     amount, payment_method, status, collected_as, owner_verified_by, owner_verified_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'BANK_TRANSFER', 'OWNER_VERIFIED', 'OWNER', ?, UTC_TIMESTAMP())
                """, base.toString(), "DC-" + base, context.propertyId().toString(), context.roomId().toString(),
                hold.toString(), context.customerId().toString(), owner.getName(), owner.getName());
        try {
            UUID topup = service.collect(contract, request(1L, UUID.randomUUID()), owner).id();
            service.confirmCash(topup, identity(context.customerId(), "CUSTOMER"));
            service.verify(contract, topup, owner);

            var evidence = new SettlementDepositEvidenceService(jdbc);
            assertTrue(evidence.verify(topup).eligible());
            assertEquals(base, evidence.forHoldApproval(hold).receiptId());
            assertTrue(evidence.forHoldApproval(hold).eligible());
            jdbc.update("UPDATE deposit_receipts SET status = 'CANCELLED' WHERE id = ?", base.toString());
            assertEquals(base, evidence.forHoldApproval(hold).receiptId());
            assertFalse(evidence.forHoldApproval(hold).eligible());
            assertTrue(evidence.verify(topup).eligible());
            assertEquals(1L, count("contract_deposit_topups"));
            assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM contract_deposit_topup_audit WHERE receipt_id=?",
                    Long.class, topup.toString()));
        } finally {
            jdbc.update("DELETE FROM deposit_receipts WHERE id = ?", base.toString());
        }
    }

    @Test void dependencyFailureRollsBackNewLockAndMoney() {
        when(contexts.load(contract,true)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        assertThrows(ResponseStatusException.class,()->service.collect(contract,request(1000000,UUID.randomUUID()),owner));
        assertEquals(0L,count("contract_deposit_topups"));assertEquals(0L,count("contract_deposit_topup_locks"));
    }
    private long count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE contract_id=?",Long.class,contract.toString());
    }
    private String collectOrConflict(long amount) {
        try { service.collect(contract,request(amount,UUID.randomUUID()),owner);return "CREATED"; }
        catch(ResponseStatusException ex) { if(ex.getStatusCode().value()!=409) throw ex; return "CONFLICT"; }
    }
    private ContractDepositTopupService.Request request(long amount,UUID key) {
        return new ContractDepositTopupService.Request(amount,DepositPaymentMethod.CASH,null,key);
    }
    private List<String> race(Callable<String> a,Callable<String> b) throws Exception {
        var pool=Executors.newFixedThreadPool(2);var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try {
            Callable<String> x=()->{ready.countDown();if(!start.await(10,TimeUnit.SECONDS))throw new TimeoutException();return a.call();};
            Callable<String> y=()->{ready.countDown();if(!start.await(10,TimeUnit.SECONDS))throw new TimeoutException();return b.call();};
            var f1=pool.submit(x);var f2=pool.submit(y);assertTrue(ready.await(10,TimeUnit.SECONDS));start.countDown();
            return List.of(f1.get(30,TimeUnit.SECONDS),f2.get(30,TimeUnit.SECONDS));
        } finally { start.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS)); }
    }
    @AfterEach void cleanup() {
        if(jdbc!=null && contract!=null) {
            jdbc.update("DELETE FROM contract_deposit_topup_audit WHERE receipt_id IN (SELECT id FROM contract_deposit_topups WHERE contract_id=?)",contract.toString());
            jdbc.update("DELETE FROM contract_deposit_topups WHERE contract_id=?",contract.toString());
            jdbc.update("DELETE FROM contract_deposit_topup_locks WHERE contract_id=?",contract.toString());
        }
    }
    @AfterAll void close() { if(beans!=null) beans.close(); }
    private String required(String key) {
        String value=System.getenv(key);if(value==null || value.isBlank())throw new IllegalStateException("Set "+key);return value;
    }
    @Configuration @EnableTransactionManagement
    static class Config {
        @Bean DataSource dataSource(){return source;}
        @Bean PlatformTransactionManager transactionManager(DataSource s){return new DataSourceTransactionManager(s);}
        @Bean ContractDepositContextClient contexts(){return mock(ContractDepositContextClient.class);}
        @Bean ContractDepositTopupRepository repository(DataSource s){return new ContractDepositTopupRepository(new JdbcTemplate(s));}
        @Bean DepositReceiptRepository holds(DataSource s){return new DepositReceiptRepository(new JdbcTemplate(s));}
        @Bean ContractDepositTopupService service(ContractDepositTopupRepository r,DepositReceiptRepository h,ContractDepositContextClient c){return new ContractDepositTopupService(r,h,c);}
    }
}
