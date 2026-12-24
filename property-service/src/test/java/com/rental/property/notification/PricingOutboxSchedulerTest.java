package com.rental.property.notification;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PricingOutboxSchedulerTest {
    private final PricingRecipientWorker worker = mock(PricingRecipientWorker.class);
    private final PricingDispatchJob dispatch = mock(PricingDispatchJob.class);
    private final PricingOutboxScheduler scheduler = new PricingOutboxScheduler(worker, dispatch);

    @Test void recipientBatchIsBounded() {
        when(worker.resolveOne()).thenReturn(PricingRecipientWorker.Result.RESOLVED);
        scheduler.resolveTick();
        verify(worker, times(5)).resolveOne();
        verifyNoInteractions(dispatch);
    }

    @Test void dispatchBatchIsBounded() {
        when(dispatch.dispatchOne()).thenReturn(true);
        scheduler.dispatchTick();
        verify(dispatch, times(5)).dispatchOne();
        verifyNoInteractions(worker);
    }

    @Test void emptyQueuesStopEarly() {
        when(worker.resolveOne()).thenReturn(PricingRecipientWorker.Result.NO_WORK);
        when(dispatch.dispatchOne()).thenReturn(false);
        scheduler.resolveTick();
        scheduler.dispatchTick();
        verify(worker).resolveOne();
        verify(dispatch).dispatchOne();
    }

    @Test void recordsFailedAndStaleAttemptsWithinSameBudget() {
        when(worker.resolveOne()).thenReturn(PricingRecipientWorker.Result.FAILURE_RECORDED,
                PricingRecipientWorker.Result.LEASE_LOST, PricingRecipientWorker.Result.NO_WORK);
        scheduler.resolveTick();
        verify(worker, times(3)).resolveOne();
    }

    @Test void recipientExceptionStopsBatchAndNextTickCanRecover() {
        when(worker.resolveOne()).thenThrow(new IllegalStateException("QA only"))
                .thenReturn(PricingRecipientWorker.Result.NO_WORK);
        assertDoesNotThrow(scheduler::resolveTick);
        verify(worker).resolveOne();
        scheduler.resolveTick();
        verify(worker, times(2)).resolveOne();
    }

    @Test void dispatchExceptionStopsBatchAndNextTickCanRecover() {
        when(dispatch.dispatchOne()).thenThrow(new IllegalStateException("QA only")).thenReturn(false);
        assertDoesNotThrow(scheduler::dispatchTick);
        verify(dispatch).dispatchOne();
        scheduler.dispatchTick();
        verify(dispatch, times(2)).dispatchOne();
    }

    @Test void interruptionPreventsMoreWorkAndPreservesFlag() {
        when(worker.resolveOne()).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            return PricingRecipientWorker.Result.RESOLVED;
        });
        try {
            scheduler.resolveTick();
            assertTrue(Thread.currentThread().isInterrupted());
            scheduler.dispatchTick();
            verify(worker).resolveOne();
            verifyNoInteractions(dispatch);
        } finally {
            Thread.interrupted();
        }
    }

    @Test void rejectsTransactionalCaller() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThrows(IllegalStateException.class, scheduler::resolveTick);
            assertThrows(IllegalStateException.class, scheduler::dispatchTick);
            verifyNoInteractions(worker, dispatch);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test void concurrentRecipientTicksDoNotOverlapButDispatchIsIndependent() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(worker.resolveOne()).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("QA timeout");
            return PricingRecipientWorker.Result.NO_WORK;
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(scheduler::resolveTick);
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                var second = pool.submit(scheduler::resolveTick);
                second.get(2, TimeUnit.SECONDS);
                pool.submit(scheduler::dispatchTick).get(2, TimeUnit.SECONDS);
                verify(worker).resolveOne();
                verify(dispatch).dispatchOne();
            } finally {
                release.countDown();
            }
            first.get(3, TimeUnit.SECONDS);
        }
    }

    @Test void concurrentDispatchTicksDoNotOverlapButRecipientIsIndependent() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(dispatch.dispatchOne()).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("QA timeout");
            return false;
        });
        when(worker.resolveOne()).thenReturn(PricingRecipientWorker.Result.NO_WORK);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(scheduler::dispatchTick);
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                pool.submit(scheduler::dispatchTick).get(2, TimeUnit.SECONDS);
                pool.submit(scheduler::resolveTick).get(2, TimeUnit.SECONDS);
                verify(dispatch).dispatchOne();
                verify(worker).resolveOne();
            } finally {
                release.countDown();
            }
            first.get(3, TimeUnit.SECONDS);
        }
    }
}
