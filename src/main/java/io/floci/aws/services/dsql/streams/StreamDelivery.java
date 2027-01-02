package io.floci.aws.services.dsql.streams;

import io.floci.aws.services.dsql.model.DsqlStream;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * The thread that delivers one stream: it reads the transactions its cluster's database keeps for it and writes their
 * records to its Kinesis data stream. A record that cannot be written is retried with a growing delay while the
 * others go on, and leaves the stream IMPAIRED until it goes through.
 */
final class StreamDelivery {

    /** How long DSQL keeps a change it could not deliver, after which the stream fails. */
    static final Duration RETENTION = Duration.ofDays(7);
    private static final Logger LOG = Logger.getLogger(StreamDelivery.class);
    private static final Duration POLL = Duration.ofMillis(250);
    private static final Duration FIRST_RETRY = Duration.ofSeconds(1);
    private static final Duration LONGEST_RETRY = Duration.ofSeconds(30);
    private static final Duration STOP_WAIT = Duration.ofSeconds(30);
    private static final int MAX_WAITING = 1000;

    /** Opens a connection to the cluster's database. */
    @FunctionalInterface
    interface Database {
        Connection open() throws SQLException;
    }

    /**
     * A transaction to write, and when to try again after a failure. Its records are read again for each try, so that
     * a backlog does not fill the memory.
     */
    private static final class Waiting {
        private final ChangeOutbox.Pending transaction;
        private final Instant processedAt = Instant.now();
        /** The places of the records left to write; null before the first try, when all are. */
        private Set<Integer> left;
        private Duration delay = FIRST_RETRY;
        private long retryAt = System.nanoTime();
        private String error;

        private Waiting(ChangeOutbox.Pending transaction) {
            this.transaction = transaction;
        }

        private boolean awaits(int record) {
            return left == null || left.contains(record);
        }

        private boolean written() {
            return left != null && left.isEmpty();
        }

        private void failed(String newError) {
            error = newError;
            retryAt = System.nanoTime() + delay.toNanos();
            delay = delay.multipliedBy(2).compareTo(LONGEST_RETRY) > 0 ? LONGEST_RETRY : delay.multipliedBy(2);
        }
    }

    private final ChangeStreams.Job job;
    private final DsqlStream stream;
    private final Database database;
    private final KinesisTarget target;
    private final ChangeRecords records;
    /** Told when the thread ends with nothing more to do, and not when it was stopped. */
    private final BiConsumer<ChangeStreams.Job, StreamDelivery> onEnd;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final Thread thread;
    private final Map<Long, Waiting> waiting = new LinkedHashMap<>();
    private String status;
    private String error;

    StreamDelivery(ChangeStreams.Job job, Database database, KinesisTarget target, ChangeRecords records,
                   BiConsumer<ChangeStreams.Job, StreamDelivery> onEnd) {
        this.job = job;
        this.stream = job.stream();
        this.database = database;
        this.target = target;
        this.records = records;
        this.onEnd = onEnd;
        this.status = stream.status();
        this.error = stream.error();
        this.thread = Thread.ofVirtual().name("dsql-stream-" + stream.identifier()).unstarted(this::run);
    }

    void start() {
        thread.start();
    }

    /** Has the thread end once the record it is writing is written, and waits for it. */
    void stop() {
        stopped.countDown();
        try {
            if (!thread.join(STOP_WAIT)) {
                LOG.warnv("The delivery of DSQL stream {0} did not stop in time", stream.identifier());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run() {
        boolean done = false;
        try {
            while (!done) {
                done = work() || pause(FIRST_RETRY);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (stopped.getCount() > 0) {
            onEnd.accept(job, this);
        }
    }

    /** Whether the thread has nothing more to do. False when something failed it, for another try. */
    private boolean work() throws InterruptedException {
        try (Connection connection = database.open()) {
            ChangeOutbox outbox = new ChangeOutbox(connection, stream.identifier());
            if (job.onGone() != null) {
                if (forget(outbox)) {
                    job.onGone().run();
                }
                return true;
            }
            if (DsqlStream.FAILED.equals(status)) {
                forget(outbox);
                return true;
            }
            outbox.register();
            return setUp(outbox) || deliver(outbox);
        } catch (SQLException | RuntimeException e) {
            LOG.warnv(e, "The delivery of DSQL stream {0} was interrupted, and tries again", stream.identifier());
            reportInterrupted();
            return false;
        }
    }

    /** Leaves a stream that was delivering IMPAIRED, until it delivers again. */
    private void reportInterrupted() {
        if (stopped.getCount() == 0 || !DsqlStream.ACTIVE.equals(status) && !DsqlStream.IMPAIRED.equals(status)) {
            return;
        }
        try {
            report(DsqlStream.IMPAIRED, KinesisTarget.INTERNAL_ERROR);
        } catch (RuntimeException e) {
            LOG.warnv(e, "The status of DSQL stream {0} could not be kept", stream.identifier());
        }
    }

    /**
     * Has the database capture nothing more for the stream and, once the transactions that may still have done so have
     * ended, forget what only this stream had yet to deliver. Answers false when stopped before.
     */
    private boolean forget(ChangeOutbox outbox) throws SQLException, InterruptedException {
        long unregistered = outbox.unregister();
        while (outbox.olderTransactionRuns(unregistered)) {
            if (pause(POLL)) {
                return false;
            }
        }
        outbox.forgetDelivered();
        return true;
    }

    /** Makes a new stream ACTIVE once no transaction runs that it would miss. Answers whether the thread ends. */
    private boolean setUp(ChangeOutbox outbox) throws SQLException, InterruptedException {
        if (!DsqlStream.CREATING.equals(status)) {
            return false;
        }
        if (!target.exists(stream)) {
            fail(outbox, KinesisTarget.STREAM_NOT_FOUND);
            return true;
        }
        while (outbox.awaitsOlderTransactions()) {
            if (pause(POLL)) {
                return true;
            }
        }
        report(DsqlStream.ACTIVE, null);
        return false;
    }

    private boolean deliver(ChangeOutbox outbox) throws SQLException, InterruptedException {
        do {
            if (!target.exists(stream)) {
                fail(outbox, KinesisTarget.STREAM_NOT_FOUND);
                return true;
            }
            for (ChangeOutbox.Pending pending : outbox.pending(waiting.keySet(), MAX_WAITING - waiting.size())) {
                waiting.put(pending.xid(), new Waiting(pending));
            }
            if (writeWaiting(outbox)) {
                return true;
            }
        } while (!pause(POLL));
        return true;
    }

    /** Writes what is due and reports how the stream stands. Answers whether it failed for good. */
    private boolean writeWaiting(ChangeOutbox outbox) throws SQLException, InterruptedException {
        String failure = null;
        boolean expired = false;
        Iterator<Map.Entry<Long, Waiting>> entries = waiting.entrySet().iterator();
        while (entries.hasNext() && stopped.getCount() > 0) {
            Map.Entry<Long, Waiting> entry = entries.next();
            Waiting transaction = entry.getValue();
            if (transaction.retryAt - System.nanoTime() <= 0) {
                write(outbox, transaction);
            }
            if (transaction.written()) {
                outbox.delivered(entry.getKey());
                entries.remove();
            } else if (KinesisTarget.STREAM_NOT_FOUND.equals(transaction.error)) {
                fail(outbox, transaction.error);
                return true;
            } else if (transaction.error != null) {
                failure = failure == null ? transaction.error : failure;
                expired |= transaction.transaction.committedAt().plus(RETENTION).isBefore(Instant.now());
            }
        }
        if (expired) {
            fail(outbox, failure);
            return true;
        }
        if (stopped.getCount() > 0) {
            report(failure == null ? DsqlStream.ACTIVE : DsqlStream.IMPAIRED, failure);
        }
        return false;
    }

    /** Writes the records a transaction has left. One that fails does not keep the others from being written. */
    private void write(ChangeOutbox outbox, Waiting waited) throws SQLException {
        ChangeOutbox.Pending pending = waited.transaction;
        List<ChangeRecords.Change> changes = outbox.changes(pending.xid());
        List<byte[]> written;
        try {
            written = records.of(new ChangeRecords.Transaction(pending.txId(), pending.committedAt(), changes),
                    stream.clusterIdentifier(), waited.processedAt);
        } catch (RuntimeException e) {
            LOG.warnv(e, "DSQL stream {0} could not make the records of transaction {1}", stream.identifier(),
                    pending.txId());
            waited.failed(KinesisTarget.INTERNAL_ERROR);
            return;
        }
        Set<Integer> left = new HashSet<>();
        String failure = null;
        for (int i = 0; i < written.size(); i++) {
            if (!waited.awaits(i)) {
                continue;
            }
            if (stopped.getCount() == 0 || KinesisTarget.STREAM_NOT_FOUND.equals(failure)) {
                left.add(i);
                continue;
            }
            Optional<String> refused = put(written.get(i));
            if (refused.isPresent()) {
                left.add(i);
                failure = failure == null || KinesisTarget.STREAM_NOT_FOUND.equals(refused.get()) ? refused.get()
                        : failure;
            }
        }
        waited.left = left;
        if (failure != null) {
            waited.failed(failure);
        }
    }

    private Optional<String> put(byte[] data) {
        try {
            return target.put(stream, data);
        } catch (RuntimeException e) {
            LOG.warnv(e, "DSQL stream {0} could not write a record", stream.identifier());
            return Optional.of(KinesisTarget.INTERNAL_ERROR);
        }
    }

    /**
     * A failed stream delivers nothing more, so its database captures nothing more for it. Should that not finish, the
     * next try or the next start of Floci does only that, by the stream's status.
     */
    private void fail(ChangeOutbox outbox, String reason) throws SQLException, InterruptedException {
        report(DsqlStream.FAILED, reason);
        forget(outbox);
    }

    private void report(String newStatus, String newError) {
        if (newStatus.equals(status) && (newError == null ? error == null : newError.equals(error))) {
            return;
        }
        job.listener().changed(newStatus, newError);
        status = newStatus;
        error = newError;
    }

    /** Waits, and answers whether the delivery was stopped meanwhile. */
    private boolean pause(Duration time) throws InterruptedException {
        return stopped.await(time.toNanos(), TimeUnit.NANOSECONDS);
    }
}
