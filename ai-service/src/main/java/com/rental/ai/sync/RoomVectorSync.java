package com.rental.ai.sync;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.rental.ai.exception.AiException;
import com.rental.ai.exception.RoomSnapshotFailure;
import com.rental.ai.integration.RoomEmbeddingClient;
import com.rental.ai.integration.RoomSnapshotClient;
import com.rental.ai.repository.RoomVectorStore;
import com.rental.ai.util.RoomText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
class RoomVectorSync {
    private static final Logger LOG = LoggerFactory.getLogger(RoomVectorSync.class);
    private static final int BATCH_SIZE = 16;
    private final AtomicBoolean running = new AtomicBoolean();
    private final RoomSnapshotClient source;
    private final RoomEmbeddingClient embeddings;
    private final RoomVectorStore store;
    private final long budgetNanos;

    RoomVectorSync(RoomSnapshotClient source, RoomEmbeddingClient embeddings, RoomVectorStore store,
            @Value("${app.ai.rooms.sync-budget-ms}") long budgetMs) {
        if (budgetMs < 10000 || budgetMs > 300000) throw new IllegalStateException("Room sync budget must be 10000..300000 ms");
        this.source = source;
        this.embeddings = embeddings;
        this.store = store;
        this.budgetNanos = Duration.ofMillis(budgetMs).toNanos();
    }

    enum Outcome { COMPLETE, EMPTY_PROTECTED, ALREADY_RUNNING, FAILED }

    Outcome sync() {
        if (!running.compareAndSet(false, true)) return Outcome.ALREADY_RUNNING;
        long deadline = System.nanoTime() + budgetNanos;
        String lease = null;
        try {
            // The lease outlives the local deadline and every bounded in-flight network call.
            lease = store.acquireLease(Duration.ofNanos(budgetNanos).plusSeconds(20));
            if (lease == null) return Outcome.ALREADY_RUNNING;
            checkBudget(deadline);
            var rooms = source.read();
            if (rooms.isEmpty()) {
                LOG.warn("Room vector sync skipped (empty snapshot protected)");
                return Outcome.EMPTY_PROTECTED;
            }
            checkBudget(deadline);
            store.ensureSchema();
            String model = embeddings.modelVersion();
            int indexed = 0;
            for (int start = 0; start < rooms.size(); start += BATCH_SIZE) {
                checkBudget(deadline);
                var batch = rooms.subList(start, Math.min(start + BATCH_SIZE, rooms.size()));
                var existing = store.metadata(batch.stream().map(RoomText::roomId).toList());
                var changes = new ArrayList<RoomVectorStore.Vector>();
                for (var room : batch) {
                    String hash = room.contentHash();
                    var previous = existing.get(room.roomId());
                    if (previous != null && hash.equals(previous.hash()) && model.equals(previous.model())) continue;
                    checkBudget(deadline);
                    changes.add(new RoomVectorStore.Vector(room.roomId(), hash, model, embeddings.passage(room)));
                }
                checkBudget(deadline);
                if (!changes.isEmpty()) store.upsert(lease, changes);
                indexed += changes.size();
            }
            checkBudget(deadline);
            List<String> ids = rooms.stream().map(RoomText::roomId).toList();
            store.prune(lease, ids);
            LOG.info("Room vector sync complete ({} rooms, {} embeddings updated)", ids.size(), indexed);
            return Outcome.COMPLETE;
        } catch (RoomSnapshotFailure error) {
            LOG.warn("Room vector sync failed ({})", error.getMessage());
            return Outcome.FAILED;
        } catch (AiException error) {
            LOG.warn("Room vector sync failed ({})", error.code());
            return Outcome.FAILED;
        } finally {
            try {
                if (lease != null) store.releaseLease(lease);
            } catch (AiException error) {
                // The lease expires even if the graph is unavailable during release.
                LOG.warn("Room vector sync lease release failed ({})", error.code());
            } finally {
                running.set(false);
            }
        }
    }

    private static void checkBudget(long deadline) {
        if (System.nanoTime() - deadline >= 0 || Thread.currentThread().isInterrupted()) {
            throw new RoomSnapshotFailure("ROOM_SYNC_BUDGET_EXCEEDED");
        }
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "app.ai.rooms.sync-enabled", havingValue = "true")
@EnableScheduling
class RoomVectorSyncSchedule {
    private final RoomVectorSync sync;

    RoomVectorSyncSchedule(RoomVectorSync sync, @Value("${app.ai.rooms.sync-interval-ms}") long intervalMs) {
        if (intervalMs < 1000 || intervalMs > 3600000) throw new IllegalStateException("Room sync interval must be 1000..3600000 ms");
        this.sync = sync;
    }

    @Scheduled(fixedDelayString = "${app.ai.rooms.sync-interval-ms}", initialDelayString = "${app.ai.rooms.sync-interval-ms}")
    void schedule() {
        sync.sync();
    }
}
