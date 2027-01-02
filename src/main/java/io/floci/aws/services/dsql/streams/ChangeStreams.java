package io.floci.aws.services.dsql.streams;

import io.floci.aws.services.dsql.dataplane.DsqlDatabases;
import io.floci.aws.services.dsql.model.DsqlStream;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The streams of every cluster and the threads that deliver them. A stream is delivered while it is wanted and its
 * cluster's database runs, whichever comes first, so a restart of Floci carries on where it stopped.
 */
@ApplicationScoped
public class ChangeStreams {

    private static final Logger LOG = Logger.getLogger(ChangeStreams.class);

    /** Told of each change of a stream's status, with the error code that made it, or null for none. */
    @FunctionalInterface
    public interface StatusListener {
        void changed(String status, String error);
    }

    /** A stream to deliver, or with {@code onGone} one to remove from its database, which is then told. */
    record Job(DsqlStream stream, StatusListener listener, Runnable onGone) {
    }

    private final KinesisTarget target;
    private final ChangeRecords records;
    private final Object lock = new Object();
    // Guarded by lock: the databases running, the jobs wanted and the ones at work, by cluster and stream id.
    private final Map<String, DsqlDatabases.Backend> databases = new HashMap<>();
    private final Map<String, Map<String, Job>> wanted = new HashMap<>();
    private final Map<String, StreamDelivery> working = new HashMap<>();

    @Inject
    public ChangeStreams(KinesisTarget target, ObjectMapper mapper) {
        this.target = target;
        this.records = new ChangeRecords(mapper);
    }

    /**
     * Delivers the stream from now on, or once its cluster's database runs; has the database forget one that has
     * FAILED. Does not wait, so it may be called with the cluster's lock.
     */
    public void deliver(DsqlStream stream, StatusListener listener) {
        want(new Job(stream, listener, null));
    }

    /** Stops delivering the stream and has its database forget it, then runs {@code onGone}. */
    public void remove(DsqlStream stream, Runnable onGone) {
        Job job = new Job(stream, (status, error) -> { }, onGone);
        StreamDelivery delivery;
        synchronized (lock) {
            jobsOf(stream).put(stream.identifier(), job);
            delivery = working.remove(stream.identifier());
        }
        if (delivery != null) {
            delivery.stop();
        }
        synchronized (lock) {
            start(job);
        }
    }

    private void want(Job job) {
        synchronized (lock) {
            jobsOf(job.stream()).put(job.stream().identifier(), job);
            start(job);
        }
    }

    /** Called with the lock. */
    private Map<String, Job> jobsOf(DsqlStream stream) {
        return wanted.computeIfAbsent(stream.clusterIdentifier(), id -> new HashMap<>());
    }

    /** Puts the job to work if it is still wanted, not at work and its database runs. Called with the lock. */
    private void start(Job job) {
        String cluster = job.stream().clusterIdentifier();
        String identifier = job.stream().identifier();
        DsqlDatabases.Backend database = databases.get(cluster);
        if (database == null || working.containsKey(identifier)
                || wanted.getOrDefault(cluster, Map.of()).get(identifier) != job) {
            return;
        }
        StreamDelivery delivery = new StreamDelivery(job, () -> DsqlDatabases.superuser(database), target, records,
                this::ended);
        working.put(identifier, delivery);
        delivery.start();
    }

    /** A delivery has nothing more to do, so neither it nor its job is kept, unless another took its place. */
    private void ended(Job job, StreamDelivery delivery) {
        synchronized (lock) {
            working.remove(job.stream().identifier(), delivery);
            wanted.computeIfPresent(job.stream().clusterIdentifier(), (cluster, jobs) -> {
                jobs.remove(job.stream().identifier(), job);
                return jobs.isEmpty() ? null : jobs;
            });
        }
    }

    /** The cluster's database answers: its streams are delivered. */
    public void clusterStarted(String clusterIdentifier, DsqlDatabases.Backend database) {
        synchronized (lock) {
            databases.put(clusterIdentifier, database);
            wanted.getOrDefault(clusterIdentifier, Map.of()).values().forEach(this::start);
        }
    }

    /** The cluster's database is about to stop, or to go with the cluster: its streams are no longer delivered. */
    public void clusterStopping(String clusterIdentifier) {
        List<StreamDelivery> stopping = new ArrayList<>();
        synchronized (lock) {
            databases.remove(clusterIdentifier);
            for (String streamIdentifier : wanted.getOrDefault(clusterIdentifier, Map.of()).keySet()) {
                StreamDelivery delivery = working.remove(streamIdentifier);
                if (delivery != null) {
                    stopping.add(delivery);
                }
            }
            wanted.remove(clusterIdentifier);
        }
        LOG.debugv("Stopping {0} streams of DSQL cluster {1}", stopping.size(), clusterIdentifier);
        stopping.forEach(StreamDelivery::stop);
    }
}
