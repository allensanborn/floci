package io.floci.aws.services.dsql.streams;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The transactions a cluster's database keeps for its streams, in the {@code sys.cdc_*} tables that
 * {@code dsql/bootstrap.sql} fills. A transaction is only there once it has committed.
 */
final class ChangeOutbox {

    /** A transaction a stream has not delivered yet, under the number its database knows it by. */
    record Pending(long xid, String txId, Instant committedAt) {
    }

    private final Connection connection;
    private final String streamId;

    ChangeOutbox(Connection connection, String streamId) {
        this.connection = connection;
        this.streamId = streamId;
    }

    /** Has the database capture changes for the stream. What it already holds is not the stream's. */
    void register() throws SQLException {
        update("WITH added AS (INSERT INTO sys.cdc_streams (stream_id) VALUES (?) ON CONFLICT DO NOTHING"
                + " RETURNING stream_id) INSERT INTO sys.cdc_deliveries (stream_id, xid)"
                + " SELECT a.stream_id, t.xid FROM added a, sys.cdc_transactions t");
    }

    /**
     * Whether a transaction still runs that began before the stream was registered. It may not see the stream, and
     * then its changes are not captured.
     */
    boolean awaitsOlderTransactions() throws SQLException {
        return olderTransactionRuns(number("SELECT registered_by::text::bigint FROM sys.cdc_streams"
                + " WHERE stream_id = ?", streamId));
    }

    /** Whether a transaction runs that wrote before transaction {@code xid}, or may not see what that one did. */
    boolean olderTransactionRuns(long xid) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_stat_activity a, (SELECT age(?::text::xid8::xid) AS age) AS given
                    WHERE a.datname = current_database() AND a.pid <> pg_backend_pid()
                      AND (age(a.backend_xmin) >= given.age OR age(a.backend_xid) > given.age))""")) {
            query.setLong(1, xid);
            try (ResultSet row = query.executeQuery()) {
                return row.next() && row.getBoolean(1);
            }
        }
    }

    /** At most {@code limit} transactions the stream has not delivered, but for {@code waiting}, oldest first. */
    List<Pending> pending(Collection<Long> waiting, int limit) throws SQLException {
        List<Pending> pending = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT t.xid::text::bigint, t.tx_id, t.committed_at FROM sys.cdc_transactions t
                WHERE NOT EXISTS (SELECT 1 FROM sys.cdc_deliveries d WHERE d.stream_id = ? AND d.xid = t.xid)
                  AND NOT (t.xid::text::bigint = ANY (?))
                ORDER BY t.committed_at, t.xid LIMIT ?""")) {
            query.setString(1, streamId);
            query.setArray(2, connection.createArrayOf("bigint", waiting.toArray()));
            query.setInt(3, limit);
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    pending.add(new Pending(row.getLong(1), row.getString(2),
                            row.getObject(3, OffsetDateTime.class).toInstant()));
                }
            }
        }
        return pending;
    }

    /** The row changes of a transaction the stream has not delivered, in order. */
    List<ChangeRecords.Change> changes(long xid) throws SQLException {
        List<ChangeRecords.Change> changes = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT schema_name, table_name, relation::bigint, old_row, new_row, old_key, after_image
                FROM sys.cdc_changes WHERE xid = ?::text::xid8 ORDER BY change_id""")) {
            query.setLong(1, xid);
            try (ResultSet row = query.executeQuery()) {
                while (row.next()) {
                    changes.add(new ChangeRecords.Change(row.getString(1), row.getString(2), row.getLong(3),
                            row.getString(4), row.getString(5), row.getString(6), row.getString(7)));
                }
            }
        }
        return changes;
    }

    /** Marks a transaction delivered, and forgets it once every stream of the cluster has it. */
    void delivered(long xid) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO sys.cdc_deliveries (stream_id, xid)"
                + " SELECT s.stream_id, ?::text::xid8 FROM sys.cdc_streams s WHERE s.stream_id = ?"
                + " ON CONFLICT DO NOTHING")) {
            insert.setLong(1, xid);
            insert.setString(2, streamId);
            insert.executeUpdate();
        }
        forgetDelivered();
    }

    /**
     * Stops capturing for the stream and answers a transaction's number: one that began before it may still have
     * changes captured for the stream, for {@link #forgetDelivered} to delete once it has ended.
     */
    long unregister() throws SQLException {
        update("DELETE FROM sys.cdc_streams WHERE stream_id = ?");
        return number("SELECT pg_current_xact_id()::text::bigint");
    }

    /** Deletes the transactions that no stream of the cluster has yet to deliver. */
    void forgetDelivered() throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("""
                DELETE FROM sys.cdc_transactions t WHERE NOT EXISTS (
                    SELECT 1 FROM sys.cdc_streams s WHERE NOT EXISTS (
                        SELECT 1 FROM sys.cdc_deliveries d WHERE d.stream_id = s.stream_id AND d.xid = t.xid))""")) {
            delete.executeUpdate();
        }
    }

    private long number(String sql, String... parameters) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                query.setString(i + 1, parameters[i]);
            }
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) {
                    throw new SQLException("The database no longer knows stream " + streamId);
                }
                return row.getLong(1);
            }
        }
    }

    private void update(String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, streamId);
            statement.executeUpdate();
        }
    }
}
