package com.pulsestream.processor.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.kafka.common.TopicPartition;
import org.springframework.stereotype.Component;

/**
 * Holds the state of the single in-flight DLQ replay run (#125).
 * <p>
 * A DLQ replay is <em>selective</em>: an operator triggers it with an explicit set of
 * {@code eventId}s (per the event replay strategy, "replay targets specific failed events by
 * {@code eventId}"). This session is the shared handoff between {@code DlqReplayService} (which
 * records the selection when a replay is triggered) and
 * {@code com.pulsestream.processor.consumer.DeadLetterEventConsumer} (which republishes only the
 * selected records and skips everything else). It also holds the inclusive/exclusive partition
 * ranges captured at trigger time, ensuring records appended during replay cannot extend the run.
 * When no replay is active the selection is empty, so the listener republishes nothing even if it
 * happens to be running.
 */
@Component
public class DlqReplaySession {

    private final AtomicReference<Set<String>> selectedEventIds = new AtomicReference<>(Set.of());

    private final AtomicReference<Map<TopicPartition, DlqReplayPartitionRange>> partitionRanges =
            new AtomicReference<>(Map.of());

    private final ConcurrentMap<TopicPartition, Long> scannedOffsets = new ConcurrentHashMap<>();

    /**
     * Partitions whose consumer child has gone idle before reaching its trigger-time end offset.
     * Tracked per partition so the idle fallback stops the run only once <em>every</em> partition is
     * settled, rather than the moment a single concurrent child idles while a sibling still scans.
     */
    private final Set<TopicPartition> idlePartitions = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean completionClaimed = new AtomicBoolean();
    // Guarded by the session monitor together with begin, clear and completion claims.
    private boolean terminalRecorded;
    private final Counter started;
    private final Counter completed;
    private final Counter failed;
    private final Counter cancelled;
    private final Counter startFailed;
    private final Counter selected;
    private final Counter published;

    public DlqReplaySession(MeterRegistry registry) {
        started = runCounter(registry, "started");
        completed = runCounter(registry, "completed");
        failed = runCounter(registry, "failed");
        cancelled = runCounter(registry, "cancelled");
        startFailed = runCounter(registry, "start_failed");
        selected = selectedCounter(registry, "attempted");
        published = selectedCounter(registry, "published");
    }

    private static Counter runCounter(MeterRegistry registry, String outcome) {
        return Counter.builder("pulsestream.replay.runs").description("DLQ replay lifecycle outcomes")
                .tag("outcome", outcome).register(registry);
    }

    private static Counter selectedCounter(MeterRegistry registry, String outcome) {
        return Counter.builder("pulsestream.replay.selected.records").description("Selected DLQ replay records")
                .tag("outcome", outcome).register(registry);
    }

    public void recordStartFailure() {
        startFailed.increment();
    }

    public void recordSelected() {
        selected.increment();
    }

    public void recordPublished() {
        published.increment();
    }

    public synchronized void recordFailure(long expectedRunId) {
        if (runId.get() == expectedRunId) recordTerminal(failed);
    }

    synchronized void recordCancellation() {
        recordTerminal(cancelled);
    }

    private void recordTerminal(Counter counter) {
        if (!terminalRecorded && !selectedEventIds.get().isEmpty()) {
            terminalRecorded = true;
            counter.increment();
        }
    }

    /**
     * Monotonically increasing id of the current replay run. Asynchronous cleanup (the container
     * stop callback) is scoped to the run it belongs to via {@link #clearIfRunIs(long)} so a late
     * callback from a finished run cannot wipe the state of a replay triggered after it.
     */
    private final AtomicLong runId = new AtomicLong();

    /**
     * Records the selection and trigger-time partition ranges for a new replay run.
     *
     * @param eventIds the {@code eventId}s the operator asked to replay; copied defensively
     * @param ranges the inclusive/exclusive offset ranges present when the replay was triggered
     */
    public synchronized void begin(
            Set<String> eventIds,
            Map<TopicPartition, DlqReplayPartitionRange> ranges
    ) {
        runId.incrementAndGet();
        Map<TopicPartition, DlqReplayPartitionRange> immutableRanges = Map.copyOf(ranges);
        scannedOffsets.clear();
        idlePartitions.clear();
        immutableRanges.forEach((partition, range) ->
                scannedOffsets.put(partition, range.startOffset()));
        partitionRanges.set(immutableRanges);
        completionClaimed.set(false);
        terminalRecorded = false;
        selectedEventIds.set(Set.copyOf(eventIds));
        started.increment();
    }

    /**
     * Clears the selection and offset boundary once a replay run finishes, stops, or fails.
     */
    public synchronized void clear() {
        selectedEventIds.set(Set.of());
        partitionRanges.set(Map.of());
        scannedOffsets.clear();
        idlePartitions.clear();
        completionClaimed.set(false);
    }

    /**
     * @return the id of the current replay run, captured to scope asynchronous cleanup callbacks
     */
    public long currentRunId() {
        return runId.get();
    }

    /**
     * Clears the session only if no newer run has begun since {@code expectedRunId} was captured
     * with {@link #currentRunId()}. Container stops complete asynchronously, so a stop callback
     * from a finished run may fire after an operator has already triggered the next replay; this
     * guard keeps that callback from wiping the newer run's selection and boundary.
     */
    public synchronized void clearIfRunIs(long expectedRunId) {
        if (runId.get() == expectedRunId) {
            clear();
        }
    }

    /**
     * @return {@code true} while a replay selection is active
     */
    public boolean isActive() {
        return !selectedEventIds.get().isEmpty() && !completionClaimed.get();
    }

    /**
     * @param eventId the {@code eventId} of a dead-letter record read from the DLQ
     * @param partition the record's topic partition
     * @param offset the record's Kafka offset
     * @return {@code true} if this event was selected and was present when this replay started
     */
    public boolean shouldReplay(String eventId, TopicPartition partition, long offset) {
        DlqReplayPartitionRange range = partitionRanges.get().get(partition);
        return isActive()
                && eventId != null
                && selectedEventIds.get().contains(eventId)
                && range != null
                && range.contains(offset);
    }

    /** Records successful handling of one DLQ record, selected or skipped. */
    public void recordProcessed(TopicPartition partition, long offset) {
        DlqReplayPartitionRange range = partitionRanges.get().get(partition);
        if (range == null) {
            return;
        }

        long nextOffset = Math.min(offset + 1, range.endOffset());
        scannedOffsets.merge(partition, nextOffset, Math::max);
    }

    /**
     * Atomically claims completion once every partition has reached its trigger-time end offset.
     * Only the caller that changes the completion state receives {@code true}.
     */
    public synchronized boolean claimCompletionIfBoundaryReached() {
        if (!isActive()) {
            return false;
        }

        boolean boundaryReached = partitionRanges.get().keySet().stream()
                .allMatch(this::isScannedToBoundary);

        if (boundaryReached && completionClaimed.compareAndSet(false, true)) {
            recordTerminal(completed);
            return true;
        }
        return false;
    }

    /**
     * Atomically claims a fallback stop for an active run that went idle before reaching its
     * trigger-time boundary — for example because tail records in the captured ranges were removed
     * by retention and can never be delivered.
     * <p>
     * The signal is <em>partition-aware</em>: a {@link org.springframework.kafka.event.ListenerContainerIdleEvent
     * ListenerContainerIdleEvent} is published per consumer child, so with replay concurrency above
     * one an idle event only means <em>that child's</em> partitions are drained. The idle partitions
     * are recorded, and the stop is claimed only once every trigger-time partition is
     * <em>settled</em> — either fully scanned to its end offset or marked idle here. This prevents a
     * single idle child from ending a replay while a sibling child is still scanning another
     * partition. Only the caller that changes the completion state receives {@code true}, mirroring
     * {@link #claimCompletionIfBoundaryReached()}.
     *
     * @param newlyIdlePartitions the partitions assigned to the child container that went idle
     */
    public synchronized boolean claimIdleFallbackStop(Collection<TopicPartition> newlyIdlePartitions) {
        if (!isActive()) {
            return false;
        }

        if (newlyIdlePartitions != null) {
            for (TopicPartition partition : newlyIdlePartitions) {
                if (partitionRanges.get().containsKey(partition)) {
                    idlePartitions.add(partition);
                }
            }
        }

        boolean everyPartitionSettled = partitionRanges.get().keySet().stream()
                .allMatch(partition -> isScannedToBoundary(partition) || idlePartitions.contains(partition));

        if (everyPartitionSettled && completionClaimed.compareAndSet(false, true)) {
            recordTerminal(failed);
            return true;
        }
        return false;
    }

    private boolean isScannedToBoundary(TopicPartition partition) {
        DlqReplayPartitionRange range = partitionRanges.get().get(partition);
        return range != null
                && scannedOffsets.getOrDefault(partition, range.startOffset()) >= range.endOffset();
    }

    /**
     * @return the {@code eventId}s selected for the current replay run, or an empty set when idle
     */
    public Set<String> selectedEventIds() {
        return selectedEventIds.get();
    }
}
