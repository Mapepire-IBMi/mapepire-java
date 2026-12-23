package io.github.mapepire_ibmi;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.mapepire_ibmi.types.JobStatus;
import io.github.mapepire_ibmi.types.QueryOptions;
import io.github.mapepire_ibmi.types.QueryResult;
import io.github.mapepire_ibmi.types.QueryState;
import io.github.mapepire_ibmi.types.exceptions.ClientException;
import io.github.mapepire_ibmi.types.exceptions.RequestTimeoutException;
import io.github.mapepire_ibmi.types.exceptions.UnknownServerException;

/**
 * Represents a SQL query that can be executed and managed within a SQL job.
 *
 * <p>
 * Open queries are tracked in a JVM-global, thread-safe registry. Use
 * {@link #getOpenIds(SqlJob)} for a job-scoped view. Queries leave the registry
 * when {@link #close()} is called, when {@link #cleanupAll()} removes terminal
 * queries, or when their {@link SqlJob} is disposed.
 */
public class Query {
    /**
     * Thread-safe registry of queries that have not yet been closed/cleaned up.
     * Scoped to the JVM; filter with {@link #getOpenIds(SqlJob)} for one job.
     */
    private static final List<Query> GLOBAL_QUERY_LIST = new CopyOnWriteArrayList<>();

    /**
     * Message thrown when batch parameters are missing or not a list of rows.
     */
    private static final String PARAMETERS_MUST_BE_2D =
            "Parameter 'parameters' must be a 2D list of parameters to the query";

    /**
     * The SQL job that this query will be executed in.
     */
    private SqlJob job;

    /**
     * The correlation ID associated with the query.
     */
    private volatile String correlationId;

    /**
     * The SQL statement to be executed.
     */
    private String sql;

    /**
     * Whether the query has been prepared.
     */
    private boolean isPrepared;

    /**
     * The parameters to be used with the SQL query.
     */
    private List<?> parameters;

    /**
     * The number of rows to fetch in each execution.
     */
    private int rowsToFetch = 100;

    /**
     * The current state of the query execution.
     */
    private volatile QueryState state = QueryState.NOT_YET_RUN;

    /**
     * Whether the results should be terse.
     */
    private boolean isTerseResults;

    /**
     * Whether a close request has already been sent for this query.
     */
    private volatile boolean isClosed;

    /**
     * Construct a new Query instance.
     * 
     * @param job   The SQL job that this query will be executed in.
     * @param query The SQL statement to be executed.
     * @param opts  The options for configuring a query.
     */
    public Query(SqlJob job, String query, QueryOptions opts) {
        this.job = job;
        this.sql = query;
        this.isPrepared = opts.getParameters() != null;
        this.parameters = opts.getParameters();
        this.isTerseResults = opts.getIsTerseResults();

        Query.addQuery(this);
    }

    /**
     * Add a query to the global registry.
     *
     * @param query The query to track.
     */
    public static void addQuery(Query query) {
        synchronized (Query.class) {
            // A job that already purged its queries must not pick up a late add.
            if (query.job != null && query.job.hasReleasedQueries()) {
                return;
            }
            GLOBAL_QUERY_LIST.add(query);
        }
    }

    private static void removeQuery(Query query) {
        GLOBAL_QUERY_LIST.remove(query);
    }

    private static boolean isTerminalState(QueryState state) {
        return state == QueryState.RUN_DONE
                || state == QueryState.ERROR
                || state == QueryState.TIMED_OUT;
    }

    /**
     * Close and remove every tracked query that belongs to the given job.
     * Intended for job teardown; safe to call after the job has ended.
     *
     * @param job The job whose queries should be removed from the registry.
     */
    static void closeQueriesForJob(SqlJob job) {
        if (job == null) {
            return;
        }
        job.markQueriesReleased();
        // CopyOnWriteArrayList iterators see a snapshot, so drain until a locked
        // pass finds none. Adds after markQueriesReleased are rejected above.
        while (true) {
            List<Query> batch = new ArrayList<>();
            synchronized (Query.class) {
                for (Query query : GLOBAL_QUERY_LIST) {
                    if (job.equals(query.job)) {
                        batch.add(query);
                    }
                }
                if (batch.isEmpty()) {
                    return;
                }
                GLOBAL_QUERY_LIST.removeAll(batch);
            }
            for (Query query : batch) {
                try {
                    query.close();
                } catch (Exception e) {
                    // Best-effort during teardown; registry removal already happened.
                }
            }
        }
    }

    /**
     * Get a Query instance by its correlation ID.
     * 
     * @param id The correlation ID of the query.
     * @return The corresponding Query instance or null if not found.
     */
    public static Query byId(String id) {
        if (id == null || id.equals("")) {
            return null;
        }
        return Query.GLOBAL_QUERY_LIST
                .stream()
                .filter(query -> id.equals(query.correlationId))
                .findFirst()
                .orElse(null);
    }

    /**
     * Get a list of open correlation IDs across all jobs.
     * 
     * @return A list of correlation IDs for open queries.
     */
    public static List<String> getOpenIds() {
        return Query.getOpenIds(null);
    }

    /**
     * Get a list of open correlation IDs for the specified job.
     *
     * <p>
     * Open means {@link QueryState#NOT_YET_RUN} or
     * {@link QueryState#RUN_MORE_DATA_AVAILABLE}. Terminal queries may still be
     * present in the global registry until {@link #close()}, {@link #cleanupAll()},
     * or job disposal removes them.
     * 
     * @param forJob The job to filter the queries by, or {@code null} for all jobs.
     * @return A list of correlation IDs for open queries.
     */
    public static List<String> getOpenIds(SqlJob forJob) {
        return Query.GLOBAL_QUERY_LIST.stream()
                .filter(q -> forJob == null || forJob.equals(q.job))
                .filter(q -> q.getState() == QueryState.NOT_YET_RUN
                        || q.getState() == QueryState.RUN_MORE_DATA_AVAILABLE)
                .map(q -> q.correlationId)
                .collect(Collectors.toList());
    }

    /**
     * Close and remove queries in a terminal state ({@link QueryState#RUN_DONE},
     * {@link QueryState#ERROR}, or {@link QueryState#TIMED_OUT}) from the global
     * registry.
     *
     * <p>
     * Registry removal happens synchronously inside each {@link #close()} call.
     * Any {@code sqlclose} server I/O is started but not awaited, matching
     * {@link SqlJob} helpers that close queries in {@code whenComplete}.
     *
     * @return A CompletableFuture that resolves after terminal queries have been
     *         removed from the registry (not after server close acknowledgements).
     */
    public static CompletableFuture<Void> cleanupAll() {
        List<Query> toClose = GLOBAL_QUERY_LIST.stream()
                .filter(query -> isTerminalState(query.getState()))
                .collect(Collectors.toList());

        // Invoke close sequentially so concurrent sqlclose sends do not race on one
        // job's WebSocket. Do not wait on the returned futures; close() already
        // removes each query from the registry synchronously.
        for (Query query : toClose) {
            try {
                query.close();
            } catch (Exception e) {
                // Best-effort cleanup; callers can still close individual queries.
            }
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Clean up terminal queries from the global registry.
     *
     * <p>
     * This instance method operates on the JVM-global registry (not only this
     * query). Prefer {@link #cleanupAll()}.
     * 
     * @return A CompletableFuture that resolves when the cleanup is complete.
     * @throws Exception Retained for API compatibility; not thrown by this method.
     */
    public CompletableFuture<Void> cleanup() throws Exception {
        return Query.cleanupAll();
    }

    /**
     * Reject a null or flat parameter list. Indexed access avoids a
     * {@code ClassCastException} from an enhanced for-loop over an unchecked list.
     */
    private static void requireParameterRows(List<?> rows) throws ClientException {
        if (rows == null) {
            throw new ClientException(PARAMETERS_MUST_BE_2D);
        }
        for (int i = 0; i < rows.size(); i++) {
            if (!(rows.get(i) instanceof List)) {
                throw new ClientException(PARAMETERS_MUST_BE_2D);
            }
        }
    }

    /**
     * Append parameter sets for batch execution. Each inner list is one set of
     * bind values for the statement. Call {@link #execute()} once all rows have
     * been added.
     *
     * <p>
     * Batching should start from a query with no parameters, or from an already
     * 2D {@link QueryOptions} parameter list. An existing flat parameter list is
     * rejected. Parameters already set on the query are copied, so the caller's
     * list is left unchanged.
     *
     * @param parameterSets 2D list of parameter values
     * @return The accumulated parameters list
     * @throws ClientException If parameterSets is null or not a 2D list, or if
     *                         parameters already set on the query are not a 2D list
     */
    public List<?> addToBatch(List<? extends List<?>> parameterSets) throws ClientException {
        requireParameterRows(parameterSets);
        if (this.parameters != null) {
            requireParameterRows(this.parameters);
        }

        List<Object> accumulated = new ArrayList<>();
        if (this.parameters != null) {
            accumulated.addAll(this.parameters);
        }
        accumulated.addAll(parameterSets);
        this.parameters = accumulated;
        this.isPrepared = true;
        return this.parameters;
    }

    /**
     * Execute an SQL command and returns the result.
     * 
     * @param <T> The type of data to be returned.
     * @return A CompletableFuture that resolves to the query result.
     */
    public <T> CompletableFuture<QueryResult<T>> execute() throws Exception {
        return this.execute(100);
    }

    /**
     * Execute an SQL command and returns the result.
     * 
     * @param <T>         The type of data to be returned.
     * @param rowsToFetch The number of rows to fetch.
     * @return A CompletableFuture that resolves to the query result.
     */
    public <T> CompletableFuture<QueryResult<T>> execute(int rowsToFetch) throws Exception {
        if (rowsToFetch <= 0) {
            throw new ClientException("Rows to fetch must be greater than 0");
        }

        switch (this.state) {
            case RUN_MORE_DATA_AVAILABLE:
                throw new ClientException("Statement has already been run");
            case RUN_DONE:
                throw new ClientException("Statement has already been fully run");
            case TIMED_OUT:
                throw new ClientException("Statement cannot be used after a request timed out");
            default:
        }

        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode executeRequest = objectMapper.createObjectNode();
        executeRequest.put("id", SqlJob.getNewUniqueId("query"));
        executeRequest.put("type", this.isPrepared ? "prepare_sql_execute" : "sql");
        executeRequest.put("sql", this.sql);
        executeRequest.put("terse", this.isTerseResults);
        executeRequest.put("rows", rowsToFetch);
        if (this.parameters != null) {
            JsonNode parameters = objectMapper.valueToTree(this.parameters);
            executeRequest.set("parameters", parameters);
        }
        

        this.rowsToFetch = rowsToFetch;

        return job.send(objectMapper.writeValueAsString(executeRequest))
                .whenComplete((result, throwable) -> {
                    if (throwable != null) {
                        Throwable cause = throwable instanceof CompletionException ? throwable.getCause() : throwable;
                        if (cause instanceof RequestTimeoutException) {
                            this.state = QueryState.TIMED_OUT;
                        } else {
                            this.state = QueryState.ERROR;
                        }
                    }
                })
                .thenApply(result -> {
                    QueryResult<T> queryResult;
                    try {
                        queryResult = objectMapper.readValue(result, QueryResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    // Assign the id before a terminal state so cleanupAll cannot
                    // close this query while correlationId is still null.
                    this.correlationId = queryResult.getId();
                    this.state = queryResult.getIsDone() ? QueryState.RUN_DONE
                            : QueryState.RUN_MORE_DATA_AVAILABLE;

                    // The server holds the statement for a failed query until it receives a close request.
                    if (!queryResult.getSuccess()) {
                        this.state = QueryState.ERROR;

                        List<String> errorList = new ArrayList<>();
                        String error = queryResult.getError();
                        if (error != null) {
                            errorList.add(error);
                        }
                        String sqlState = queryResult.getSqlState();
                        if (sqlState != null) {
                            errorList.add(sqlState);
                        }
                        Integer sqlRc = queryResult.getSqlRc();
                        if (sqlRc != null) {
                            errorList.add(String.valueOf(sqlRc));
                        }
                        if (errorList.isEmpty()) {
                            errorList.add("Failed to run query");
                        }

                        throw new CompletionException(
                                new SQLException(String.join(", ", errorList), queryResult.getSqlState()));
                    }

                    return queryResult;
                });
    }

    /**
     * Fetch more rows from the currently running query.
     * 
     * @param <T> The type of data to be returned.
     * @return A CompletableFuture that resolves to the query result.
     */
    public <T> CompletableFuture<QueryResult<T>> fetchMore() throws Exception {
        return this.fetchMore(this.rowsToFetch);
    }

    /**
     * Fetch more rows from the currently running query.
     * 
     * @param <T>         The type of data to be returned.
     * @param rowsToFetch The number of additional rows to fetch.
     * @return A CompletableFuture that resolves to the query result.
     */
    public <T> CompletableFuture<QueryResult<T>> fetchMore(int rowsToFetch) throws Exception {
        if (rowsToFetch <= 0) {
            throw new ClientException("Rows to fetch must be greater than 0");
        }

        switch (this.state) {
            case NOT_YET_RUN:
                throw new ClientException("Statement has not yet been run");
            case RUN_DONE:
                throw new ClientException("Statement has already been fully run");
            case TIMED_OUT:
                throw new ClientException("Statement cannot be used after a request timed out");
            default:
        }

        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode fetchMoreRequest = objectMapper.createObjectNode();
        fetchMoreRequest.put("id", SqlJob.getNewUniqueId("fetchMore"));
        fetchMoreRequest.put("cont_id", this.correlationId);
        fetchMoreRequest.put("type", "sqlmore");
        fetchMoreRequest.put("sql", this.sql);
        fetchMoreRequest.put("rows", rowsToFetch);

        this.rowsToFetch = rowsToFetch;

        return job.send(objectMapper.writeValueAsString(fetchMoreRequest))
                .whenComplete((result, throwable) -> {
                    if (throwable != null) {
                        Throwable cause = throwable instanceof CompletionException ? throwable.getCause() : throwable;
                        if (cause instanceof RequestTimeoutException) {
                            this.state = QueryState.TIMED_OUT;
                        } else {
                            this.state = QueryState.ERROR;
                        }
                    }
                })
                .thenApply(result -> {
                    QueryResult<T> queryResult;
                    try {
                        queryResult = objectMapper.readValue(result, QueryResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    this.state = queryResult.getIsDone() ? QueryState.RUN_DONE
                            : QueryState.RUN_MORE_DATA_AVAILABLE;

                    if (!queryResult.getSuccess()) {
                        this.state = QueryState.ERROR;

                        String error = queryResult.getError();
                        if (error != null) {
                            throw new CompletionException(
                                    new SQLException(error.toString(), queryResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to fetch more"));
                        }
                    }

                    return queryResult;
                });
    }

    /**
     * Close the query.
     * 
     * @return A CompletableFuture that resolves when the query is closed.
     */
    public synchronized CompletableFuture<String> close() throws Exception {
        state = QueryState.RUN_DONE;
        Query.removeQuery(this);

        // The server keeps each statement open until it receives sqlclose, even once all
        // rows have been fetched, so a close must be sent for every query it knows about.
        // CL commands are not tracked by the server. Skip the send when there is no live
        // connection (not started, connecting, or already ended). Always mark closed so a
        // later reconnect cannot re-send sqlclose with a stale cont_id.
        JobStatus jobStatus = job.getStatus();
        boolean canSendClose = jobStatus == JobStatus.Ready || jobStatus == JobStatus.Busy;
        if (correlationId == null || isClosed || !canSendClose) {
            isClosed = true;
            return CompletableFuture.completedFuture(null);
        }
        isClosed = true;

        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode closeRequest = objectMapper.createObjectNode();
        closeRequest.put("id", SqlJob.getNewUniqueId("sqlclose"));
        closeRequest.put("cont_id", correlationId);
        closeRequest.put("type", "sqlclose");

        return job.send(objectMapper.writeValueAsString(closeRequest));
    }

    /**
     * Get the correlation ID of the query.
     * 
     * @return The correlation ID of the query.
     */
    public String getId() {
        return this.correlationId;
    }

    /**
     * Get the current state of the query execution.
     * 
     * @return The current state of the query execution.
     */
    public QueryState getState() {
        return this.state;
    }
}
