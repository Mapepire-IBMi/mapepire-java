package io.github.mapepire_ibmi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.java_websocket.client.WebSocketClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.mapepire_ibmi.types.JobStatus;
import io.github.mapepire_ibmi.types.QueryOptions;
import io.github.mapepire_ibmi.types.QueryState;

/**
 * Offline tests for global query tracking and cleanup. These do not require a
 * Mapepire server.
 */
@Timeout(30)
class QueryTrackingTest {
    private static final String SQL = "SELECT 1 FROM SYSIBM.SYSDUMMY1";

    @BeforeEach
    void drainTerminalQueries() throws Exception {
        // Other offline suites (e.g. TimeoutTest) may leave TIMED_OUT entries in the
        // JVM-global registry; clear them so size assertions stay local to this test.
        Query.cleanupAll().get();
    }

    @Test
    void concurrentConstructAndCloseDoesNotLeaveOrphans() throws Exception {
        SqlJob job = new SqlJob();
        int before = globalQueryListSize();
        int workers = 8;
        int queriesPerWorker = 25;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);

        try {
            for (int w = 0; w < workers; w++) {
                executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        List<Query> created = new ArrayList<>();
                        for (int i = 0; i < queriesPerWorker; i++) {
                            created.add(job.query(SQL));
                        }
                        for (Query query : created) {
                            query.close();
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
            }

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(before, globalQueryListSize());
        } finally {
            executor.shutdownNow();
            job.close();
        }
    }

    @Test
    void cleanupAllRemovesTerminalQueriesIncludingTimedOut() throws Exception {
        SqlJob job = new SqlJob();
        int before = globalQueryListSize();

        try {
            Query done = job.query(SQL);
            Query error = job.query(SQL);
            Query timedOut = job.query(SQL);
            Query stillOpen = job.query(SQL);

            setState(done, QueryState.RUN_DONE);
            setState(error, QueryState.ERROR);
            setState(timedOut, QueryState.TIMED_OUT);
            setCorrelationId(done, "done-id");
            setCorrelationId(error, "error-id");
            setCorrelationId(timedOut, "timed-out-id");
            setCorrelationId(stillOpen, "open-id");

            Query.cleanupAll().get();

            assertFalse(globalQueryListContains(done));
            assertFalse(globalQueryListContains(error));
            assertFalse(globalQueryListContains(timedOut));
            assertTrue(globalQueryListContains(stillOpen));
            assertEquals(before + 1, globalQueryListSize());
            assertNull(Query.byId("done-id"));
            assertSame(stillOpen, Query.byId("open-id"));

            stillOpen.close();
            assertEquals(before, globalQueryListSize());
        } finally {
            job.close();
        }
    }

    @Test
    void instanceCleanupDelegatesToCleanupAll() throws Exception {
        SqlJob job = new SqlJob();

        try {
            Query done = job.query(SQL, new QueryOptions());
            Query stillOpen = job.query(SQL, new QueryOptions());
            setState(done, QueryState.RUN_DONE);
            setCorrelationId(stillOpen, "still-open");

            assertTrue(globalQueryListContains(done));
            done.cleanup().get();

            assertFalse(globalQueryListContains(done));
            assertTrue(globalQueryListContains(stillOpen));
            assertSame(stillOpen, Query.byId("still-open"));
        } finally {
            job.close();
        }
    }

    @Test
    void closingOneJobDoesNotRemoveAnotherJobsQueries() throws Exception {
        SqlJob jobA = new SqlJob();
        SqlJob jobB = new SqlJob();
        int before = globalQueryListSize();

        try {
            Query queryA = jobA.query(SQL);
            Query queryB = jobB.query(SQL);
            setCorrelationId(queryA, "job-a");
            setCorrelationId(queryB, "job-b");

            assertTrue(Query.getOpenIds(jobA).contains("job-a"));
            assertTrue(Query.getOpenIds(jobB).contains("job-b"));

            jobA.close();

            assertFalse(globalQueryListContains(queryA));
            assertTrue(globalQueryListContains(queryB));
            assertFalse(Query.getOpenIds(jobA).contains("job-a"));
            assertTrue(Query.getOpenIds(jobB).contains("job-b"));
            assertSame(queryB, Query.byId("job-b"));
            assertNull(Query.byId("job-a"));
        } finally {
            jobB.close();
            jobA.close();
            assertEquals(before, globalQueryListSize());
        }
    }

    @Test
    void byIdReturnsNullAfterClose() throws Exception {
        SqlJob job = new SqlJob();

        try {
            Query query = job.query(SQL);
            setCorrelationId(query, "close-me");
            assertSame(query, Query.byId("close-me"));

            query.close();

            assertNull(Query.byId("close-me"));
            assertFalse(globalQueryListContains(query));
            assertTrue(isClosed(query));
        } finally {
            job.close();
        }
    }

    @Test
    void disposeWithoutPurgeLeavesQueriesForConnectRetry() throws Exception {
        SqlJob job = new SqlJob();
        int before = globalQueryListSize();

        try {
            Query query = job.query(SQL);
            setCorrelationId(query, "keep-on-retry");

            dispose(job, false);

            assertTrue(globalQueryListContains(query));
            assertSame(query, Query.byId("keep-on-retry"));
            assertEquals(QueryState.NOT_YET_RUN, query.getState());
        } finally {
            job.close();
            assertEquals(before, globalQueryListSize());
        }
    }

    @Test
    void jobCloseRemovesQueriesAddedDuringTeardown() throws Exception {
        int trials = 100;
        for (int t = 0; t < trials; t++) {
            SqlJob job = new SqlJob();
            for (int i = 0; i < 100; i++) {
                job.query(SQL);
            }

            CountDownLatch started = new CountDownLatch(1);
            Thread closer = new Thread(() -> {
                started.countDown();
                job.close();
            });
            Thread adder = new Thread(() -> {
                try {
                    started.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                job.query(SQL);
            });
            closer.start();
            adder.start();
            closer.join();
            adder.join();

            for (Query query : globalQueryList()) {
                assertFalse(job.equals(queryJob(query)),
                        "query remained tracked after job close");
            }
        }
    }

    @Test
    void cleanupAllSendsSqlCloseAfterExecuteCompletes() throws Exception {
        SqlJob job = new SqlJob();
        WebSocketClient socket = mock(WebSocketClient.class);
        Field socketField = SqlJob.class.getDeclaredField("socket");
        socketField.setAccessible(true);
        socketField.set(job, socket);
        Field statusField = SqlJob.class.getDeclaredField("status");
        statusField.setAccessible(true);
        statusField.set(job, JobStatus.Ready);

        AtomicInteger sqlCloseSends = new AtomicInteger();
        AtomicReference<String> lastExecuteId = new AtomicReference<>();
        doAnswer(invocation -> {
            String sent = ((String) invocation.getArguments()[0]).trim();
            if (sent.contains("\"type\":\"sqlclose\"")) {
                sqlCloseSends.incrementAndGet();
                return null;
            }
            int start = sent.indexOf("\"id\":\"") + 6;
            int end = sent.indexOf("\"", start);
            lastExecuteId.set(sent.substring(start, end));
            return null;
        }).when(socket).send(anyString());

        int trials = 200;
        try {
            for (int t = 0; t < trials; t++) {
                sqlCloseSends.set(0);
                Query query = job.query(SQL);
                AtomicBoolean stop = new AtomicBoolean(false);
                Thread cleaner = new Thread(() -> {
                    while (!stop.get()) {
                        Query.cleanupAll();
                    }
                });
                cleaner.start();

                CompletableFuture<?> executeFuture = query.execute();
                String executeId = lastExecuteId.get();
                job.handleMessage("{\"id\":\"" + executeId
                        + "\",\"success\":true,\"is_done\":true,\"data\":[],\"has_results\":false}");
                executeFuture.get(2, TimeUnit.SECONDS);
                stop.set(true);
                cleaner.join();
                Query.cleanupAll();

                assertEquals(1, sqlCloseSends.get(),
                        "sqlclose must be sent once the execute result has a correlation id");
                assertFalse(globalQueryListContains(query));
            }
        } finally {
            job.close();
        }
    }

    private static void setState(Query query, QueryState state) throws Exception {
        Field field = Query.class.getDeclaredField("state");
        field.setAccessible(true);
        field.set(query, state);
    }

    private static void setCorrelationId(Query query, String id) throws Exception {
        Field field = Query.class.getDeclaredField("correlationId");
        field.setAccessible(true);
        field.set(query, id);
    }

    private static boolean isClosed(Query query) throws Exception {
        Field field = Query.class.getDeclaredField("isClosed");
        field.setAccessible(true);
        return field.getBoolean(query);
    }

    private static void dispose(SqlJob job, boolean purgeQueries) throws Exception {
        java.lang.reflect.Method method = SqlJob.class.getDeclaredMethod("dispose", boolean.class);
        method.setAccessible(true);
        method.invoke(job, purgeQueries);
    }

    private static int globalQueryListSize() throws Exception {
        return globalQueryList().size();
    }

    private static boolean globalQueryListContains(Query query) throws Exception {
        return globalQueryList().contains(query);
    }

    @SuppressWarnings("unchecked")
    private static List<Query> globalQueryList() throws Exception {
        Field field = Query.class.getDeclaredField("GLOBAL_QUERY_LIST");
        field.setAccessible(true);
        return (List<Query>) field.get(null);
    }

    private static SqlJob queryJob(Query query) throws Exception {
        Field field = Query.class.getDeclaredField("job");
        field.setAccessible(true);
        return (SqlJob) field.get(query);
    }
}
