package io.github.mapepire_ibmi;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.SocketException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.net.ssl.HttpsURLConnection;

import java.net.URL;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.mapepire_ibmi.types.CLCommandResult;
import io.github.mapepire_ibmi.types.CLJobResult;
import io.github.mapepire_ibmi.types.BlobRef;
import io.github.mapepire_ibmi.types.ConnectionResult;
import io.github.mapepire_ibmi.types.DaemonServer;
import io.github.mapepire_ibmi.types.ExplainResults;
import io.github.mapepire_ibmi.types.ExplainType;
import io.github.mapepire_ibmi.types.GetClDocResult;
import io.github.mapepire_ibmi.types.GetCmdXmlResult;
import io.github.mapepire_ibmi.types.GetTraceDataResult;
import io.github.mapepire_ibmi.types.JDBCOptions;
import io.github.mapepire_ibmi.types.JobStatus;
import io.github.mapepire_ibmi.types.QueryOptions;
import io.github.mapepire_ibmi.types.QueryResult;
import io.github.mapepire_ibmi.types.ServerTraceDest;
import io.github.mapepire_ibmi.types.ServerTraceLevel;
import io.github.mapepire_ibmi.types.SetConfigResult;
import io.github.mapepire_ibmi.types.SqlCLCommandResult;
import io.github.mapepire_ibmi.types.TransactionEndType;
import io.github.mapepire_ibmi.types.VersionCheckResult;
import io.github.mapepire_ibmi.types.exceptions.RequestTimeoutException;
import io.github.mapepire_ibmi.types.exceptions.UnknownServerException;
import io.github.mapepire_ibmi.types.jdbcOptions.Option;
import io.github.mapepire_ibmi.types.jdbcOptions.TransactionIsolation;

/**
 * Represents a SQL job that manages connections and queries to a database.
 */
public class SqlJob {
    /**
     * A counter to generate unique IDs for each SQLJob instance.
     */
    private static int uniqueIdCounter;

    /**
     * A shared scheduler used to time out pending requests.
     */
    private static final ScheduledThreadPoolExecutor TIMEOUT_SCHEDULER = createTimeoutScheduler();

    /**
     * The socket used to communicate with the Mapepire Server component.
     */
    private WebSocketClient socket;

    /**
     * The server details used for the current connection.
     * Retained so that {@link #fetchBlob(BlobRef)} can re-use the credentials
     * and TLS configuration when issuing the HTTPS GET for a blob token.
     */
    private DaemonServer db2Server;

    /**
     * The job status.
     */
    private JobStatus status = JobStatus.NotStarted;

    /**
     * Set when this job has purged its queries. Late {@link Query} construction
     * must not re-enter the global registry after teardown.
     */
    private volatile boolean queriesReleased;

    /**
     * The server trace data destination.
     */
    private String traceDest;

    /**
     * Whether channel data is being traced.
     */
    private boolean isTracingChannelData;

    /**
     * The unique job identifier for the connection.
     * TODO: This is not being used.
     */
    private String id;

    /**
     * The JDBC options.
     */
    private JDBCOptions options;

    /**
     * A CompletableFuture to handle asynchronous opening of the socket connection.
     */
    private CompletableFuture<String> openedConnectionFuture;

    /**
     * A map to handle asynchronous socket communication when sending and recieving.
     */
    private final Map<String, CompletableFuture<String>> responseMap = new ConcurrentHashMap<>();

    /**
     * The default timeout in milliseconds for requests sent to the server. A value
     * of 0 means requests never time out.
     */
    private long requestTimeout;

    /**
     * TODO: Currently unused but we will inevitably need a unique ID assigned to
     * each instance since server job names can be reused in some circumstances.
     */
    private String uniqueId = SqlJob.getNewUniqueId("sqljob");

    /**
     * Construct a new SqlJob instance.
     */
    public SqlJob() {
        this.options = new JDBCOptions();
    }

    /**
     * Construct a new SqlJob instance.
     *
     * @param options The JDBC options.
     */
    public SqlJob(JDBCOptions options) {
        this.options = options;
    }

    /**
     * Get a new unique ID with "id" as the prefix.
     *
     * @return The unique ID.
     */
    public static String getNewUniqueId() {
        return SqlJob.getNewUniqueId("id");
    }

    /**
     * Get a new unique ID with a custom prefix.
     *
     * @param prefix The custom prefix.
     * @return The unique ID.
     */
    public static synchronized String getNewUniqueId(String prefix) {
        return prefix + (++uniqueIdCounter);
    }

    /**
     * Create the scheduler used to time out pending requests.
     *
     * @return The scheduler.
     */
    private static ScheduledThreadPoolExecutor createTimeoutScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "mapepire-request-timeout");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    /**
     * Get the default timeout for requests sent to the server.
     *
     * @return The timeout in milliseconds, or 0 if requests never time out.
     */
    public long getRequestTimeout() {
        return this.requestTimeout;
    }

    /**
     * Set the default timeout for requests sent to the server. A request that does
     * not receive a response in time completes exceptionally with a
     * {@link RequestTimeoutException}. This applies to every request sent by this
     * job, including connecting, executing queries, and fetching more rows.
     *
     * @param timeoutMillis The timeout in milliseconds, or 0 to never time out.
     */
    public void setRequestTimeout(long timeoutMillis) {
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("Request timeout must not be negative");
        }
        this.requestTimeout = timeoutMillis;
    }

    /**
     * Build an {@link SSLContext} using the same TLS policy as the WebSocket
     * channel: optional custom CA merged with the JDK trust store, and
     * {@code rejectUnauthorized=false} skipping certificate trust checks.
     *
     * <p>Package-private so tests can reuse the policy for HTTPS helpers.
     *
     * @param db2Server The server details that carry CA / rejectUnauthorized.
     * @return An initialized TLS context.
     */
    static SSLContext createSslContext(DaemonServer db2Server) throws Exception {
        TrustManagerFactory tmf;
        X509TrustManager customTrustManager = null;
        X509TrustManager jdkTrustManager = null;

        if (db2Server.getCa() != null) {
            // Convert custom CA from string to X509Certificate
            InputStream inputStream = new ByteArrayInputStream(db2Server.getCa().getBytes());
            X509Certificate caCert = (X509Certificate) CertificateFactory.getInstance("X509")
                    .generateCertificate(inputStream);

            // Create a custom key store and load custom certificate
            KeyStore customKeyStore = KeyStore.getInstance("PKCS12");
            customKeyStore.load(null, null);
            customKeyStore.setCertificateEntry("mapepire-ca", caCert);

            // Initialize a TrustManagerFactory with custom key store
            tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(customKeyStore);

            // Get the custom X509TrustManager
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) {
                    customTrustManager = (X509TrustManager) tm;
                    break;
                }
            }
        }

        // Initialize TrustManagerFactory
        tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);

        // Get the JDK X509TrustManager
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                jdkTrustManager = (X509TrustManager) tm;
                break;
            }
        }

        final X509TrustManager finalCustomTrustManager = customTrustManager;
        final X509TrustManager finalJdkTrustManager = jdkTrustManager;
        X509TrustManager mapepireTrustManager = new X509TrustManager() {
            @Override
            public X509Certificate[] getAcceptedIssuers() {
                if (finalCustomTrustManager != null) {
                    X509Certificate[] jdkTrust = finalJdkTrustManager.getAcceptedIssuers();
                    X509Certificate[] custTrust = finalCustomTrustManager.getAcceptedIssuers();
                    X509Certificate[] merge = new X509Certificate[custTrust.length + jdkTrust.length];

                    for (int i = 0; i < custTrust.length; i++) {
                        merge[i] = custTrust[i];
                    }

                    for (int i = 0; i < jdkTrust.length; i++) {
                        merge[custTrust.length + i] = jdkTrust[i];
                    }

                    return merge;
                } else {
                    return finalJdkTrustManager.getAcceptedIssuers();
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (db2Server.getRejectUnauthorized()) {
                    if (finalCustomTrustManager != null) {
                        try {
                            finalCustomTrustManager.checkServerTrusted(chain, authType);
                        } catch (CertificateException e) {
                            finalJdkTrustManager.checkServerTrusted(chain, authType);
                        }
                    } else {
                        finalJdkTrustManager.checkServerTrusted(chain, authType);
                    }
                }
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            }
        };

        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[] { mapepireTrustManager }, new SecureRandom());
        return sslContext;
    }

    /**
     * Apply the WebSocket TLS policy to an HTTPS connection used for blob
     * fetches (socket factory + hostname verification when
     * {@code rejectUnauthorized} is false).
     *
     * @param conn      The HTTPS connection to configure.
     * @param db2Server The server details that carry CA / rejectUnauthorized.
     */
    static void applyHttpsTls(HttpsURLConnection conn, DaemonServer db2Server) throws Exception {
        SSLContext sslContext = createSslContext(db2Server);
        conn.setSSLSocketFactory(sslContext.getSocketFactory());
        if (!db2Server.getRejectUnauthorized()) {
            conn.setHostnameVerifier((hostname, session) -> true);
        }
    }

    /**
     * Validate that a blob URL is a relative {@code /blob/...} path that cannot
     * alter the request host when composed into an HTTPS URL.
     *
     * @param blobUrl The {@code blob_url} from a {@link BlobRef}.
     * @return The validated path.
     * @throws IllegalArgumentException If the path is missing or unsafe.
     */
    static String requireSafeBlobPath(String blobUrl) {
        if (blobUrl == null || blobUrl.isEmpty()) {
            throw new IllegalArgumentException("Blob URL is null or empty");
        }
        if (!blobUrl.startsWith("/blob/")
                || blobUrl.contains("@")
                || blobUrl.contains("://")
                || blobUrl.contains("..")
                || blobUrl.indexOf('?') >= 0
                || blobUrl.indexOf('#') >= 0
                || blobUrl.indexOf('\\') >= 0) {
            throw new IllegalArgumentException(
                    "Blob URL must be a relative /blob/... path: " + blobUrl);
        }
        return blobUrl;
    }

    /**
     * Get a WebSocketClient instance which can be used to connect to the specified
     * DB2 server.
     *
     * @param db2Server The server details for the connection.
     * @return A CompletableFuture that resolves to the WebSocketClient instance.
     */
    private CompletableFuture<WebSocketClient> getChannel(DaemonServer db2Server) throws Exception {
        SSLContext sslContext = createSslContext(db2Server);
        // Preserve existing WebSocket behavior that also installs this as the JVM default.
        SSLContext.setDefault(sslContext);
        URI uri = new URI("wss://" + db2Server.getHost() + ":" + db2Server.getPort() + "/db/");
        Map<String, String> httpHeaders = new HashMap<>();
        String auth = db2Server.getUser() + ":" + db2Server.getPassword();
        String encodedAuth = Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8));
        httpHeaders.put("Authorization", "Basic " + encodedAuth);

        WebSocketClient wsc = new WebSocketClient(uri, new Draft_6455(), httpHeaders, 5000) {
            @Override
            public void onOpen(ServerHandshake handshakedata) {
                if (isTracingChannelData) {
                    System.out.println("Opened connection");
                }
                openedConnectionFuture.complete("Opened connection");
            }

            @Override
            public void onMessage(ByteBuffer byteBuffer) {
                String message = StandardCharsets.UTF_8.decode(byteBuffer).toString();
                this.onMessage(message);
            }

            @Override
            public void onMessage(String message) {
                handleMessage(message);
            }

            @Override
            protected void onSetSSLParameters(SSLParameters sslParameters) {
                if (db2Server.getRejectUnauthorized()) {
                    super.onSetSSLParameters(sslParameters);
                } else {
                    sslParameters.setEndpointIdentificationAlgorithm(null);
                }
            }

            @Override
            public void onClose(int code, String reason, boolean remote) {
                if (isTracingChannelData) {
                    System.out.println("Closed connection");
                }
                // Complete before dispose, same as onError: first-wins on the open
                // future, so cleanup cannot open a window for the other callback.
                String message = "Connection closed (code=" + code
                        + ", reason=" + (reason == null || reason.isEmpty() ? "none" : reason)
                        + ", remote=" + remote + ")";
                failOpenedConnectionFuture(new SocketException(message));
                // dispose() detaches the socket before close(), so a recycle
                // path can drop this callback without purging queries.
                if (SqlJob.this.socket != this) {
                    return;
                }
                dispose();
            }

            @Override
            public void onError(Exception e) {
                // Complete before logging/dispose, same as onClose: first-wins.
                failOpenedConnectionFuture(e);
                e.printStackTrace();
                if (SqlJob.this.socket != this) {
                    return;
                }
                dispose();
            }
        };
        SSLSocketFactory factory = sslContext.getSocketFactory();
        wsc.setSocketFactory(factory);

        return CompletableFuture.completedFuture(wsc);
    }

    /**
     * Complete the pending request that a message from the server responds to.
     * Messages for requests that are no longer pending (for example, because they
     * timed out) are ignored.
     *
     * @param message The message received from the server.
     */
    void handleMessage(String message) {
        if (isTracingChannelData) {
            System.out.println("\n<< " + message);
        }

        try {
            ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
            Map<String, Object> response = objectMapper.readValue(message, Map.class);
            String id = (String) response.get("id");

            CompletableFuture<String> future = id != null ? responseMap.get(id) : null;
            if (future != null) {
                Thread thread = new Thread(() -> {
                    future.complete(message);
                });
                thread.start();
            }
        } catch (JsonProcessingException e) {
            e.printStackTrace();
        }
    }

    /**
     * Send a message to the connected database server.
     *
     * @param content The message content to send.
     * @return A CompletableFuture that resolves to the server's response.
     */
    public CompletableFuture<String> send(String content) throws Exception {
        return this.send(content, this.requestTimeout);
    }

    /**
     * Send a message to the connected database server with a specific timeout. If
     * no response is received in time, the returned CompletableFuture completes
     * exceptionally with a {@link RequestTimeoutException}.
     *
     * @param content       The message content to send.
     * @param timeoutMillis The timeout in milliseconds, or 0 to never time out.
     * @return A CompletableFuture that resolves to the server's response.
     */
    public CompletableFuture<String> send(String content, long timeoutMillis) throws Exception {
        if (timeoutMillis < 0) {
            throw new IllegalArgumentException("Request timeout must not be negative");
        }

        if (this.isTracingChannelData) {
            System.out.println("\n>> " + content);
        }

        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        Map<String, Object> req = objectMapper.readValue(content, Map.class);
        String id = (String) req.get("id");

        CompletableFuture<String> future = new CompletableFuture<>();
        responseMap.put(id, future);

        try {
            this.socket.send(content + "\n");
        } catch (Exception e) {
            responseMap.remove(id);
            throw e;
        }
        this.status = JobStatus.Busy;

        ScheduledFuture<?> timeoutTask = timeoutMillis > 0
                ? TIMEOUT_SCHEDULER.schedule(
                        () -> future.completeExceptionally(new RequestTimeoutException(id, timeoutMillis)),
                        timeoutMillis, TimeUnit.MILLISECONDS)
                : null;

        return future.whenComplete((message, throwable) -> {
            if (timeoutTask != null) {
                timeoutTask.cancel(false);
            }
            responseMap.remove(id);
            if (this.status == JobStatus.Ready || this.status == JobStatus.Busy) {
                this.status = this.getRunningCount() == 0 ? JobStatus.Ready : JobStatus.Busy;
            }
        });
    }

    /**
     * Get the current status of the job.
     *
     * @return The current status of the job.
     */
    public JobStatus getStatus() {
        return this.status;
    }

    /**
     * Mark this job as having released its tracked queries.
     */
    void markQueriesReleased() {
        this.queriesReleased = true;
    }

    /**
     * Whether this job has already purged its queries from the global registry.
     *
     * @return {@code true} after a purge dispose.
     */
    boolean hasReleasedQueries() {
        return this.queriesReleased;
    }

    /**
     * Get the count of ongoing requests for the job.
     *
     * @return The number of ongoing requests.
     */
    public int getRunningCount() {
        return this.responseMap.size();
    }

    /**
     * Connect to the specified DB2 server and initializes the SQL job.
     *
     * @param db2Server The server details for the connection.
     * @return A CompletableFuture that resolves to the connection result.
     */
    public CompletableFuture<ConnectionResult> connect(DaemonServer db2Server) throws Exception {
        this.status = JobStatus.Connecting;
        this.db2Server = db2Server;
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();

        return this.getChannel(db2Server)
                .thenCompose(socket -> {
                    this.socket = socket;
                    openedConnectionFuture = new CompletableFuture<>();
                    this.socket.connect();
                    return openedConnectionFuture;
                })
                .thenCompose(v -> {
                    openedConnectionFuture = null;

                    String props = String.join(";",
                            this.options.getOptions()
                                    .entrySet()
                                    .stream()
                                    .map(entry -> {
                                        if (entry.getValue() instanceof List) {
                                            return entry.getKey() + "=" + String.join(",", (List) entry.getValue());
                                        } else {
                                            return entry.getKey() + "=" + entry.getValue();
                                        }
                                    })
                                    .collect(Collectors.toList()));

                    ObjectNode connectRequest = objectMapper.createObjectNode();
                    connectRequest.put("id", SqlJob.getNewUniqueId());
                    connectRequest.put("type", "connect");
                    connectRequest.put("technique", "tcp");
                    connectRequest.put("application", "Java client");
                    if (props.length() > 0) {
                        connectRequest.put("props", props);
                    }

                    try {
                        return this.send(objectMapper.writeValueAsString(connectRequest));
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                })
                .thenApply(result -> {
                    ConnectionResult connectResult;
                    try {
                        connectResult = objectMapper.readValue(result, ConnectionResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (connectResult.getSuccess()) {
                        this.status = JobStatus.Ready;
                    } else {
                        // Do not purge queries: status is reset so connect can be retried
                        // with any Query objects created before the failed attempt.
                        this.dispose(false);
                        this.status = JobStatus.NotStarted;

                        String error = connectResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, connectResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to connect to server"));
                        }
                    }

                    this.id = connectResult.getJob();
                    this.isTracingChannelData = false;

                    return connectResult;
                })
                .whenComplete((connectResult, error) -> {
                    // A connect that failed without a server response (such as a timeout)
                    // must not leave the job looking usable
                    if (error != null && this.status != JobStatus.NotStarted) {
                        this.dispose();
                    }
                });
    }

    /**
     * Fetches the binary content of a BLOB from the server.
     *
     * <p>When a query returns a BLOB or binary column in daemon mode, each cell
     * value is a {@link BlobRef} containing a {@code blob_url} and {@code size}.
     * Pass that object here to retrieve the raw bytes as a {@code byte[]}.
     *
     * <p>The token embedded in {@code blobRef.getBlobUrl()} is
     * <b>single-use</b> — calling this method consumes it. Subsequent calls
     * with the same {@code BlobRef} will throw a {@code RuntimeException}
     * wrapping an HTTP 404 error.
     *
     * <p>TLS for the HTTPS GET follows the same {@link DaemonServer} policy as
     * the WebSocket channel ({@code ca} and {@code rejectUnauthorized}).
     *
     * @param blobRef The {@link BlobRef} object returned in query result data.
     * @return A CompletableFuture that resolves to the raw blob bytes.
     * @throws IllegalArgumentException If {@code blob_url} is missing or not a
     *                                  safe relative {@code /blob/...} path.
     * @throws IllegalStateException If the job is not connected.
     * @throws RuntimeException      If the token has expired or already been
     *                               consumed (HTTP 404), credentials are invalid
     *                               (HTTP 401), or any other HTTP/IO error.
     */
    public CompletableFuture<byte[]> fetchBlob(BlobRef blobRef) {
        final String blobPath;
        try {
            blobPath = requireSafeBlobPath(blobRef != null ? blobRef.getBlobUrl() : null);
        } catch (IllegalArgumentException e) {
            CompletableFuture<byte[]> failed = new CompletableFuture<>();
            failed.completeExceptionally(e);
            return failed;
        }

        if (this.db2Server == null
                || this.status != JobStatus.Ready && this.status != JobStatus.Busy) {
            CompletableFuture<byte[]> failed = new CompletableFuture<>();
            failed.completeExceptionally(new IllegalStateException("SqlJob is not connected"));
            return failed;
        }

        final DaemonServer server = this.db2Server;

        return CompletableFuture.supplyAsync(() -> {
            try {
                String auth = server.getUser() + ":" + server.getPassword();
                String encodedAuth = Base64.getEncoder()
                        .encodeToString(auth.getBytes(StandardCharsets.UTF_8));

                // Build scheme/host/port/path separately so a crafted blob_url
                // cannot override the request host (e.g. via "@evil.com/...").
                URL url = new URI("https", null, server.getHost(), server.getPort(),
                        blobPath, null, null).toURL();
                HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
                applyHttpsTls(conn, server);

                conn.setRequestMethod("GET");
                conn.setRequestProperty("Authorization", "Basic " + encodedAuth);
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(120_000);
                conn.connect();

                int status = conn.getResponseCode();
                if (status == 200) {
                    try (InputStream in = conn.getInputStream()) {
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            baos.write(buf, 0, n);
                        }
                        return baos.toByteArray();
                    }
                }

                // Drain/close the error body so keep-alive can reuse the socket.
                try (InputStream err = conn.getErrorStream()) {
                    if (err != null) {
                        byte[] buf = new byte[8192];
                        while (err.read(buf) != -1) {
                            continue;
                        }
                    }
                }

                if (status == 404) {
                    throw new RuntimeException(
                            "Blob token not found or expired (404): " + blobPath);
                } else if (status == 401) {
                    throw new RuntimeException(
                            "Unauthorized fetching blob — credentials mismatch (401): "
                                    + blobPath);
                } else {
                    throw new RuntimeException(
                            "Unexpected response fetching blob: HTTP " + status
                                    + " for " + blobPath);
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException("Failed to fetch blob: " + e.getMessage(), e);
            }
        });
    }

    /**
     * Create a Query object for the specified SQL statement.
     *
     * @param sql The SQL query.
     * @return A new Query instance.
     */
    public Query query(String sql) {
        return this.query(sql, new QueryOptions());
    }

    /**
     * Create a Query object for the specified SQL statement.
     *
     * @param sql  The SQL query.
     * @param opts The options for configuring the query.
     * @return A new Query instance.
     */
    public Query query(String sql, QueryOptions opts) {
        return new Query(this, sql, opts);
    }

    /**
     * Execute an SQL command and returns the result.
     *
     * @param <T> The type of data to be returned.
     * @param sql The SQL command to execute.
     * @return A CompletableFuture that resolves to the query result.
     */
    public <T> CompletableFuture<QueryResult<T>> execute(String sql) throws Exception {
        return this.execute(sql, new QueryOptions());
    }

    /**
     * Execute an SQL command and returns the result.
     *
     * @param <T>  The type of data to be returned.
     * @param sql  The SQL command to execute.
     * @param opts The options for configuring the query.
     * @return A CompletableFuture that resolves to the query result.
     */
    public <T> CompletableFuture<QueryResult<T>> execute(String sql, QueryOptions opts) throws Exception {
        Query query = query(sql, opts);
        return query.<T>execute()
                .whenComplete((queryResult, throwable) -> {
                    try {
                        query.close();
                    } catch (Exception e) {
                        if (throwable == null) {
                            throw new CompletionException(e);
                        }
                    }
                }).thenApply(queryResult -> {
                    if (!queryResult.getSuccess()) {
                        String error = queryResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, queryResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to execute"));
                        }
                    }

                    return queryResult;
                });
    }

    /**
     * Get the version information from the database server.
     *
     * @return A CompletableFuture that resolves to the version check result.
     */
    public CompletableFuture<VersionCheckResult> getVersion() throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode versionRequest = objectMapper.createObjectNode();
        versionRequest.put("id", SqlJob.getNewUniqueId());
        versionRequest.put("type", "getversion");

        return this.send(objectMapper.writeValueAsString(versionRequest))
                .thenApply(result -> {
                    VersionCheckResult versionCheckResult;
                    try {
                        versionCheckResult = objectMapper.readValue(result, VersionCheckResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!versionCheckResult.getSuccess()) {
                        String error = versionCheckResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, versionCheckResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to get version"));
                        }
                    }

                    return versionCheckResult;
                });
    }

    /**
     * Explains a SQL statement and returns the results.
     *
     * @param statement The SQL statement to explain.
     * @return A CompletableFuture that resolves to the explain results.
     */
    public CompletableFuture<ExplainResults<?>> explain(String statement) throws Exception {
        return this.explain(statement, ExplainType.RUN);
    }

    /**
     * Explains a SQL statement and returns the results.
     *
     * @param statement The SQL statement to explain.
     * @param type      The type of explain to perform (default is ExplainType.Run).
     * @return A CompletableFuture that resolves to the explain results.
     */
    public CompletableFuture<ExplainResults<?>> explain(String statement, ExplainType type) throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode explainRequest = objectMapper.createObjectNode();
        explainRequest.put("id", SqlJob.getNewUniqueId());
        explainRequest.put("type", "dove");
        explainRequest.put("sql", statement);
        explainRequest.put("run", type == ExplainType.RUN);

        return this.send(objectMapper.writeValueAsString(explainRequest))
                .thenApply(result -> {
                    ExplainResults<?> explainResult;
                    try {
                        explainResult = objectMapper.readValue(result, ExplainResults.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!explainResult.getSuccess()) {
                        String error = explainResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, explainResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to explain"));
                        }
                    }

                    return explainResult;
                });
    }

    /**
     * Get the file path of the trace file, if available.
     * 
     * @return The server trace data destination.
     */
    public String getTraceFilePath() {
        return this.traceDest;
    }

    /**
     * Get trace data from the backend.
     *
     * @return A CompletableFuture that resolves to the trace data result.
     */
    public CompletableFuture<GetTraceDataResult> getTraceData() throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode traceDataRequest = objectMapper.createObjectNode();
        traceDataRequest.put("id", SqlJob.getNewUniqueId());
        traceDataRequest.put("type", "gettracedata");

        return this.send(objectMapper.writeValueAsString(traceDataRequest))
                .thenApply(result -> {
                    GetTraceDataResult traceDataResult;
                    try {
                        traceDataResult = objectMapper.readValue(result, GetTraceDataResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!traceDataResult.getSuccess()) {
                        String error = traceDataResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, traceDataResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to get trace data"));
                        }
                    }

                    return traceDataResult;
                });
    }

    /**
     * Set the server trace destination.
     * 
     * @param dest The server trace destination.
     * @return A CompletableFuture that resolves to the set config result.
     */
    public CompletableFuture<SetConfigResult> setTraceDest(ServerTraceDest dest) throws Exception {
        return setTraceConfig(dest, null, null, null);
    }

    /**
     * Set the server trace level.
     * 
     * @param level The server trace level.
     * @return A CompletableFuture that resolves to the set config result.
     */
    public CompletableFuture<SetConfigResult> setTraceLevel(ServerTraceLevel level) throws Exception {
        return setTraceConfig(null, level, null, null);
    }

    /**
     * Set the JTOpen trace data destination.
     * 
     * @param jtOpenTraceDest The JTOpen trace data destination.
     * @return A CompletableFuture that resolves to the set config result.
     */
    public CompletableFuture<SetConfigResult> setJtOpenTraceDest(ServerTraceDest jtOpenTraceDest) throws Exception {
        return setTraceConfig(null, null, jtOpenTraceDest, null);
    }

    /**
     * Set the JTOpen trace level.
     * 
     * @param jtOpenTraceLevel The JTOpen trace level.
     * @return A CompletableFuture that resolves to the set config result.
     */
    public CompletableFuture<SetConfigResult> setJtOpenTraceLevel(ServerTraceLevel jtOpenTraceLevel) throws Exception {
        return setTraceConfig(null, null, null, jtOpenTraceLevel);
    }

    /**
     * Set the trace config on the backend.
     *
     * @param dest             The server trace destination.
     * @param level            The server trace level.
     * @param jtOpenTraceDest  The JTOpen trace data destination.
     * @param jtOpenTraceLevel The JTOpen trace level.
     * @return A CompletableFuture that resolves to the set config result.
     */
    public CompletableFuture<SetConfigResult> setTraceConfig(ServerTraceDest dest, ServerTraceLevel level,
            ServerTraceDest jtOpenTraceDest, ServerTraceLevel jtOpenTraceLevel) throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode setTraceConfigRequest = objectMapper.createObjectNode();
        setTraceConfigRequest.put("id", SqlJob.getNewUniqueId());
        setTraceConfigRequest.put("type", "setconfig");

        if (dest != null) {
            setTraceConfigRequest.put("tracedest", dest.getValue());
        }
        if (level != null) {
            setTraceConfigRequest.put("tracelevel", level.getValue());
        }
        if (jtOpenTraceDest != null) {
            setTraceConfigRequest.put("jtopentracedest", jtOpenTraceDest.getValue());
        }
        if (jtOpenTraceLevel != null) {
            setTraceConfigRequest.put("jtopentracelevel", jtOpenTraceLevel.getValue());
        }

        this.isTracingChannelData = true;

        return this.send(objectMapper.writeValueAsString(setTraceConfigRequest))
                .thenApply(result -> {
                    SetConfigResult setConfigResult;
                    try {
                        setConfigResult = objectMapper.readValue(result, SetConfigResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!setConfigResult.getSuccess()) {
                        String error = setConfigResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, setConfigResult.getSqlState()));
                        } else {
                            throw new CompletionException(new UnknownServerException("Failed to set trace config"));
                        }
                    }

                    this.traceDest = setConfigResult.getTraceDest() != null
                            && setConfigResult.getTraceDest().charAt(0) == '/'
                                    ? setConfigResult.getTraceDest()
                                    : null;
                    return setConfigResult;
                });
    }

    /**
     * Get HTML and UIM documentation for a CL command.
     *
     * @param path The fully qualified IFS path of the command object (e.g.
     *             {@code /QSYS.LIB/CRTLIB.CMD}).
     * @return A CompletableFuture that resolves to the CL command documentation
     *         result.
     */
    public CompletableFuture<GetClDocResult> getClDoc(String path) throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode clDocRequest = objectMapper.createObjectNode();
        clDocRequest.put("id", SqlJob.getNewUniqueId());
        clDocRequest.put("type", "getcldoc");
        clDocRequest.put("path", path);

        return this.send(objectMapper.writeValueAsString(clDocRequest))
                .thenApply(result -> {
                    GetClDocResult clDocResult;
                    try {
                        clDocResult = objectMapper.readValue(result, GetClDocResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!clDocResult.getSuccess()) {
                        String error = clDocResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, clDocResult.getSqlState()));
                        } else {
                            throw new CompletionException(
                                    new UnknownServerException("Failed to get CL command documentation"));
                        }
                    }

                    return clDocResult;
                });
    }

    /**
     * Get extended command definition XML for a CL command.
     *
     * @param path The fully qualified IFS path of the command object (e.g.
     *             {@code /QSYS.LIB/CRTLIB.CMD}).
     * @return A CompletableFuture that resolves to the CL command definition XML
     *         result.
     */
    public CompletableFuture<GetCmdXmlResult> getCmdXml(String path) throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode cmdXmlRequest = objectMapper.createObjectNode();
        cmdXmlRequest.put("id", SqlJob.getNewUniqueId());
        cmdXmlRequest.put("type", "getcmdxml");
        cmdXmlRequest.put("path", path);

        return this.send(objectMapper.writeValueAsString(cmdXmlRequest))
                .thenApply(result -> {
                    GetCmdXmlResult cmdXmlResult;
                    try {
                        cmdXmlResult = objectMapper.readValue(result, GetCmdXmlResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!cmdXmlResult.getSuccess()) {
                        String error = cmdXmlResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, cmdXmlResult.getSqlState()));
                        } else {
                            throw new CompletionException(
                                    new UnknownServerException("Failed to get CL command definition XML"));
                        }
                    }

                    return cmdXmlResult;
                });
    }

    /**
     * Run a CL command through SQL.
     *
     * @param cmd The CL command to execute.
     * @return A CompletableFuture that resolves to the command's execution result.
     */
    public CompletableFuture<SqlCLCommandResult> clCommand(String cmd) throws Exception {
        return this.runClCommand(cmd, true, SqlCLCommandResult.class);
    }

    /**
     * Run a CL command in the dedicated remote command job.
     *
     * @param cmd The CL command to execute.
     * @return A CompletableFuture that resolves to the command's execution result.
     */
    public CompletableFuture<CLCommandResult> rcclCommand(String cmd) throws Exception {
        return this.runClCommand(cmd, false, CLCommandResult.class);
    }

    /**
     * Get the identifier of the dedicated remote command job.
     *
     * @return A CompletableFuture that resolves to the remote command job result.
     */
    public CompletableFuture<CLJobResult> getRcclJob() throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode request = objectMapper.createObjectNode();
        request.put("id", SqlJob.getNewUniqueId());
        request.put("type", "getrccljob");

        return this.send(objectMapper.writeValueAsString(request))
                .thenApply(result -> {
                    CLJobResult clJobResult;
                    try {
                        clJobResult = objectMapper.readValue(result, CLJobResult.class);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }

                    if (!clJobResult.getSuccess()) {
                        String error = clJobResult.getError();
                        if (error != null) {
                            throw new CompletionException(new SQLException(error, clJobResult.getSqlState()));
                        } else {
                            throw new CompletionException(
                                    new UnknownServerException("Failed to get remote command job ID"));
                        }
                    }

                    return clJobResult;
                });
    }

    /**
     * Run a CL command.
     *
     * @param <T>        The result type.
     * @param cmd        The CL command to execute.
     * @param useSql     Whether to run the command through SQL.
     * @param resultType The class of the result.
     * @return A CompletableFuture that resolves to the command's execution result.
     */
    private <T extends SqlCLCommandResult> CompletableFuture<T> runClCommand(String cmd, boolean useSql,
            Class<T> resultType) throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        ObjectNode request = objectMapper.createObjectNode();
        request.put("id", SqlJob.getNewUniqueId((useSql ? "sql" : "") + "clcommand"));
        request.put("type", useSql ? "cl" : "rccl");
        request.put("cmd", cmd);

        return this.send(objectMapper.writeValueAsString(request))
                .thenApply(result -> {
                    try {
                        return objectMapper.readValue(result, resultType);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                });
    }

    /**
     * Check if the job is under commitment control based on the transaction
     * isolation level.
     *
     * @return Whether the job is under commitment control.
     */
    public boolean underCommitControl() {
        return this.options.getOption(Option.TRANSACTION_ISOLATION) != null
                && this.options.getOption(Option.TRANSACTION_ISOLATION) != TransactionIsolation.NONE.getValue();
    }

    /**
     * Get the count of pending transactions.
     *
     * @return A CompletableFuture that resolves to the count of pending
     *         transactions.
     */
    public CompletableFuture<Integer> getPendingTransactions() throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        String transactionCountQuery = String.join("\n", Arrays.asList(
                "select count(*) as thecount",
                "  from qsys2.db_transaction_info",
                "  where JOB_NAME = qsys2.job_name and",
                "    (local_record_changes_pending = 'YES' or local_object_changes_pending = 'YES')"));

        Query query = this.query(transactionCountQuery);
        return query.execute(1)
                .whenComplete((queryResult, throwable) -> {
                    try {
                        query.close();
                    } catch (Exception e) {
                        if (throwable == null) {
                            throw new CompletionException(e);
                        }
                    }
                })
                .thenApply(queryResult -> {
                    if (queryResult.getSuccess() && queryResult.getData() != null
                            && queryResult.getData().size() == 1) {
                        String data;
                        try {
                            data = objectMapper.writeValueAsString(queryResult.getData().get(0));
                            Map<String, Object> req = objectMapper.readValue(data, Map.class);
                            Integer count = (Integer) req.get("THECOUNT");
                            return count;
                        } catch (Exception e) {
                            throw new CompletionException(e);
                        }
                    }

                    return 0;
                });
    }

    /**
     * Ends the current transaction by committing or rolling back.
     *
     * @param type The type of transaction ending (commit or rollback).
     * @return A CompletableFuture that resolves to the result of the transaction
     *         operation.
     */
    public CompletableFuture<QueryResult<Object>> endTransaction(TransactionEndType type) throws Exception {
        String sql;

        switch (type) {
            case COMMIT:
                sql = "COMMIT";
                break;
            case ROLLBACK:
                sql = "ROLLBACK";
                break;
            default:
                throw new IllegalArgumentException("TransactionEndType " + type + " not valid");
        }

        Query query = this.query(sql);
        return query.execute()
                .whenComplete((queryResult, throwable) -> {
                    try {
                        query.close();
                    } catch (Exception e) {
                        if (throwable == null) {
                            throw new CompletionException(e);
                        }
                    }
                });
    }

    /**
     * Get the unique ID assigned to this SqlJob instance.
     * TODO: Currently unused but we will inevitably need a unique ID assigned to
     * each instance since server job names can be reused in some circumstances
     *
     * @return The unique ID assigned to this SqlJob instance
     */
    public String getUniqueId() {
        return this.uniqueId;
    }

    /**
     * Enable local tracing of channel data.
     */
    public void enableLocalTrace() {
        this.isTracingChannelData = true;
    }

    /**
     * Close the job.
     */
    public void close() {
        failOpenedConnectionFuture(new SocketException("Connection closed"));
        this.dispose();
    }

    /**
     * Fail the opened-connection future if it is still pending.
     *
     * @param cause The exception to complete the future with.
     */
    private void failOpenedConnectionFuture(Exception cause) {
        if (this.openedConnectionFuture != null && !this.openedConnectionFuture.isDone()) {
            this.openedConnectionFuture.completeExceptionally(cause);
        }
    }

    /**
     * Close the socket and set the status to be ended, purging tracked queries.
     */
    private void dispose() {
        dispose(true);
    }

    /**
     * Close the socket and set the status to be ended. Any pending requests in the
     * response map are failed immediately so callers do not hang forever.
     *
     * @param purgeQueries When {@code true}, remove this job's queries from the
     *                     global registry after marking the job ended. Use
     *                     {@code false} for connect-failure recycle paths that reset
     *                     status to {@link JobStatus#NotStarted} and may retry.
     */
    private void dispose(boolean purgeQueries) {
        this.status = JobStatus.Ended;
        if (purgeQueries) {
            Query.closeQueriesForJob(this);
        }
        this.db2Server = null;
        // Detach before close so onClose/onError from this socket cannot treat a
        // connect-failure recycle as job teardown and purge queries.
        WebSocketClient closing = this.socket;
        this.socket = null;
        if (closing != null) {
            closing.close();
        }
        if (!this.responseMap.isEmpty()) {
            Exception cause = new SocketException("Connection closed");
            for (CompletableFuture<String> pending : this.responseMap.values()) {
                pending.completeExceptionally(cause);
            }
            this.responseMap.clear();
        }
    }
}
