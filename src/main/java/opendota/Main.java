package opendota;

import java.io.ByteArrayOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

public class Main {
    /**
     * Marks an IOException as having originated while decompressing the
     * downloaded bytes (corrupted/truncated compressed data), as opposed
     * to an error thrown by Parse's own logic.
     */
    static class DecompressionException extends IOException {
        DecompressionException(Throwable cause) {
            super(cause);
        }
    }

    /**
     * Marks an IOException as having originated while downloading the replay
     * (network error, mid-body stall/timeout, etc.), as opposed to a
     * decompression or Parse error.
     */
    static class DownloadException extends IOException {
        DownloadException(Throwable cause) {
            super(cause);
        }
    }

    // Single concurrency limit controlling both pipelined /blob
    // download+parse requests and direct POST parses. Saturated requests fail
    // fast with 503 rather than queueing unboundedly. MAX_THREADS is also
    // advertised to the service registry (?size=).
    // /stats and /healthz take no permit so they remain responsive under load.
    static final int DEFAULT_MAX_THREADS = Runtime.getRuntime().availableProcessors() * 3;
    static final int MAX_THREADS = resolvePositiveInt("opendota.maxThreads", "MAX_THREADS", DEFAULT_MAX_THREADS);
    static final Semaphore PARSE_PERMITS = new Semaphore(MAX_THREADS);
    static final AtomicLong rejectedRequests = new AtomicLong();

    @FunctionalInterface
    interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private static Permit tryAcquirePermit(HttpExchange t) throws IOException {
        if (!PARSE_PERMITS.tryAcquire()) {
            rejectedRequests.incrementAndGet();
            System.err.println("No parse permit available; rejecting request with 503");
            t.sendResponseHeaders(503, -1);
            return null;
        }
        return PARSE_PERMITS::release;
    }
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    static final long DOWNLOAD_TIMEOUT_SECONDS = 180;
    static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
    // Port the HTTP server binds to and advertises to the service registry.
    // PORT (or -Dopendota.port) overrides the default.
    static final int DEFAULT_PARSER_PORT = 5600;
    static final int PARSER_PORT = resolvePort();

    private static int resolvePositiveInt(String sysProp, String envVar, int defaultValue) {
        String value = System.getProperty(sysProp);
        if (value == null) {
            value = System.getenv(envVar);
        }
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed < 1) {
                System.err.println(envVar + " value '" + value + "' must be >= 1; using " + defaultValue);
                return defaultValue;
            }
            return parsed;
        } catch (NumberFormatException e) {
            System.err.println("Invalid " + envVar + " value '" + value + "'; using " + defaultValue);
            return defaultValue;
        }
    }

    private static int resolvePort() {
        String value = System.getProperty("opendota.port");
        if (value == null) {
            value = System.getenv("PORT");
        }
        if (value == null || value.isBlank()) {
            return DEFAULT_PARSER_PORT;
        }
        try {
            int port = Integer.parseInt(value.trim());
            if (port < 1 || port > 65535) {
                System.err.println("PORT value '" + value + "' is out of range; using " + DEFAULT_PARSER_PORT);
                return DEFAULT_PARSER_PORT;
            }
            return port;
        } catch (NumberFormatException e) {
            System.err.println("Invalid PORT value '" + value + "'; using " + DEFAULT_PARSER_PORT);
            return DEFAULT_PARSER_PORT;
        }
    }

    static volatile String instanceType =
        System.getProperty("os.arch") + "-" + Runtime.getRuntime().availableProcessors() + "c";

    static final String cpuManufacturer = detectCpuManufacturer();

    // Parse statistics reported by /stats. Only successful parses are counted
    // (see MyHandler and BlobHandler) and, for /blob, parse time excludes the
    // replay download.
    static final AtomicLong totalParses = new AtomicLong();

    // Bounded reservoir of durations (ms) used to estimate p50s without
    // keeping every duration for the lifetime of the process. Exact while
    // the corresponding count <= SAMPLE_LIMIT.
    static final int SAMPLE_LIMIT = 1024;
    static final List<Long> parseTimeSamples = new ArrayList<>(SAMPLE_LIMIT);
    static final List<Long> downloadTimeSamples = new ArrayList<>(SAMPLE_LIMIT);

    // Download statistics reported by /stats, for the /blob replay download.
    // A download is sampled when its bytes have been fully received (whether
    // or not the replay then parses); failed/timed-out downloads are not
    // sampled, but timeouts are counted in downloadTimeouts.
    static final AtomicLong totalDownloads = new AtomicLong();
    static final AtomicLong downloadTimeouts = new AtomicLong();

    // Completion timestamps (System.nanoTime()) of successful parses in the
    // trailing window used for parses_per_minute. Guarded by itself.
    static final long PARSE_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(60);
    static final Deque<Long> parseTimestamps = new ArrayDeque<>();

    private static void recordSample(List<Long> samples, long count, long durationMs) {
        synchronized (samples) {
            if (samples.size() < SAMPLE_LIMIT) {
                samples.add(durationMs);
            } else {
                // Reservoir sampling: the count-th sample replaces a random
                // existing sample with probability LIMIT/count, keeping the
                // reservoir representative of all samples since startup.
                long idx = ThreadLocalRandom.current().nextLong(count);
                if (idx < SAMPLE_LIMIT) {
                    samples.set((int) idx, durationMs);
                }
            }
        }
    }

    private static Long p50Of(List<Long> samples) {
        synchronized (samples) {
            if (samples.isEmpty()) {
                return null;
            }
            List<Long> sorted = new ArrayList<>(samples);
            Collections.sort(sorted);
            return sorted.get((sorted.size() - 1) / 2);
        }
    }

    private static void recordParse(long durationMs) {
        long count = totalParses.incrementAndGet();
        recordSample(parseTimeSamples, count, durationMs);
        synchronized (parseTimestamps) {
            long now = System.nanoTime();
            parseTimestamps.addLast(now);
            pruneParseTimestamps(now);
        }
    }

    // Caller must hold the lock on parseTimestamps.
    private static void pruneParseTimestamps(long nowNanos) {
        long cutoff = nowNanos - PARSE_WINDOW_NANOS;
        while (!parseTimestamps.isEmpty() && parseTimestamps.peekFirst() <= cutoff) {
            parseTimestamps.pollFirst();
        }
    }

    private static long parsesInLast60Minutes() {
        synchronized (parseTimestamps) {
            pruneParseTimestamps(System.nanoTime());
            return parseTimestamps.size();
        }
    }

    private static void recordDownload(long durationMs) {
        long count = totalDownloads.incrementAndGet();
        recordSample(downloadTimeSamples, count, durationMs);
    }

    private static boolean isDownloadTimeout(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static String detectCpuManufacturer() {
        String vendorId = null;
        String modelName = null;
        try (BufferedReader reader = Files.newBufferedReader(Path.of("/proc/cpuinfo"), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null && (vendorId == null || modelName == null)) {
                int colon = line.indexOf(':');
                if (colon < 0) {
                    continue;
                }
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (vendorId == null && key.equals("vendor_id")) {
                    vendorId = value;
                } else if (modelName == null && key.equals("model name")) {
                    modelName = value;
                }
            }
        } catch (Exception ignored) {
        }
        if (vendorId != null && !vendorId.isEmpty()) {
            // x86 vendor_id strings are CPUID values, not display names.
            switch (vendorId) {
                case "AuthenticAMD":
                    return "AMD";
                case "GenuineIntel":
                    return "Intel";
                default:
                    return vendorId;
            }
        }
        if (modelName != null) {
            if (modelName.contains("Intel")) {
                return "Intel";
            }
            if (modelName.contains("AMD")) {
                return "AMD";
            }
            if (modelName.contains("Apple")) {
                return "Apple";
            }
            if (modelName.contains("ARM")) {
                return "ARM";
            }
        }
        return "unknown";
    }

    private static void detectCloudInstanceTypeAsync() {
        Thread t = new Thread(() -> {
            try (HttpClient metaClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build()) {
                String detected = probeGceMachineType(metaClient);
                if (detected == null) {
                    detected = probeAwsInstanceType(metaClient);
                }
                if (detected != null && !detected.isEmpty()) {
                    instanceType = detected;
                    System.err.println("Detected instance type: " + instanceType);
                }
            }
        }, "instance-type-detector");
        t.setDaemon(true);
        t.start();
    }

    private static String probeGceMachineType(HttpClient client) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://metadata.google.internal/computeMetadata/v1/instance/machine-type"))
                .header("Metadata-Flavor", "Google")
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null) {
                String body = resp.body().trim();
                int idx = body.lastIndexOf('/');
                String type = idx >= 0 ? body.substring(idx + 1) : body;
                if (!type.isEmpty()) {
                    return type.replaceAll("[\\r\\n]+", "");
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String probeAwsInstanceType(HttpClient client) {
        try {
            HttpRequest tokenReq = HttpRequest.newBuilder()
                .uri(URI.create("http://169.254.169.254/latest/api/token"))
                .header("X-aws-ec2-metadata-token-ttl-seconds", "60")
                .timeout(Duration.ofSeconds(2))
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build();
            HttpResponse<String> tokenResp = client.send(tokenReq, HttpResponse.BodyHandlers.ofString());
            if (tokenResp.statusCode() != 200 || tokenResp.body() == null || tokenResp.body().isBlank()) {
                return null;
            }
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://169.254.169.254/latest/meta-data/instance-type"))
                .header("X-aws-ec2-metadata-token", tokenResp.body().trim())
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null) {
                String type = resp.body().trim().replaceAll("[\\r\\n]+", "");
                if (!type.isEmpty()) {
                    return type;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        System.err.println("Concurrency limit: MAX_THREADS=" + MAX_THREADS);

        detectCloudInstanceTypeAsync();

        // Configure com.sun.net.httpserver request/response timeouts (in ms)
        // before HttpServer initializes ServerConfig, so stalled clients
        // cannot hold sockets/FDs open indefinitely.
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) {
            System.setProperty("sun.net.httpserver.maxReqTime", "60000");
        }
        if (System.getProperty("sun.net.httpserver.maxRspTime") == null) {
            System.setProperty("sun.net.httpserver.maxRspTime", "180000");
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(PARSER_PORT), 0);
        server.createContext("/", new MyHandler());
        server.createContext("/healthz", new HealthHandler());
        server.createContext("/blob", new BlobHandler());
        server.createContext("/stats", new StatsHandler());
        // Dispatch every exchange on a virtual thread so /stats, /healthz,
        // fast-fail 503 rejections, and slow client response writes never
        // spawn unbounded OS threads or queue behind saturated parses.
        // Concurrency is gated by PARSE_PERMITS.
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        // Re-register ourselves
        Timer timer = new Timer();
        TimerTask task = new RegisterTask();
        timer.schedule(task, 0, 5000);
    }

    static class MyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            try (t; Permit permit = tryAcquirePermit(t)) {
                if (permit == null) {
                    return;
                }
                t.getResponseHeaders().set("X-Instance-Type", instanceType);
                t.sendResponseHeaders(200, 0);
                InputStream is = t.getRequestBody();
                OutputStream os = t.getResponseBody();
                boolean blob = false;
                if (t.getRequestURI().getRawQuery() != null && t.getRequestURI().getRawQuery().contains("blob")) {
                    blob = true;
                }
                long parseStartNanos = System.nanoTime();
                try {
                    new Parse(is, os, blob);
                    recordParse(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - parseStartNanos));
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    static class HealthHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            try (t) {
                t.getResponseHeaders().set("X-Instance-Type", instanceType);
                t.sendResponseHeaders(200, 2);
                OutputStream os = t.getResponseBody();
                os.write("ok".getBytes());
            }
        }
    }

    static class StatsHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            // Deliberately takes no PARSE_PERMITS permit (unlike the parse
            // handlers): with the cached dispatch pool this is served on its
            // own thread even when every parse permit is in use.
            try (t) {
                long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
                long total = totalParses.get();
                // Rate over the trailing 60 minutes: successful parses
                // completed in that window, divided by the window length.
                // Before the JVM has been up for 60 minutes, use uptime as
                // the window length so the rate isn't understated.
                long windowMs = Math.min(uptimeMs, TimeUnit.MINUTES.toMillis(60));
                double parsesPerMinute =
                        windowMs > 0 ? parsesInLast60Minutes() * 60000.0 / windowMs : 0.0;
                Long p50ParseTimeMs = p50Of(parseTimeSamples);
                Long p50DownloadTimeMs = p50Of(downloadTimeSamples);

                JsonObject stats = new JsonObject();
                stats.addProperty("instance_type", instanceType);
                stats.addProperty("cpu_manufacturer", cpuManufacturer);
                stats.addProperty("uptime_seconds", uptimeMs / 1000.0);
                stats.addProperty("total_parses", total);
                stats.addProperty("parses_per_minute", parsesPerMinute);
                if (p50ParseTimeMs == null) {
                    stats.add("p50_parse_time_ms", JsonNull.INSTANCE);
                } else {
                    stats.addProperty("p50_parse_time_ms", p50ParseTimeMs);
                }
                if (p50DownloadTimeMs == null) {
                    stats.add("p50_download_time_ms", JsonNull.INSTANCE);
                } else {
                    stats.addProperty("p50_download_time_ms", p50DownloadTimeMs);
                }
                stats.addProperty("download_timeouts", downloadTimeouts.get());
                stats.addProperty("active_parses", MAX_THREADS - PARSE_PERMITS.availablePermits());
                stats.addProperty("max_parses", MAX_THREADS);
                stats.addProperty("rejected_requests", rejectedRequests.get());

                byte[] body = stats.toString().getBytes(StandardCharsets.UTF_8);
                t.getResponseHeaders().set("X-Instance-Type", instanceType);
                t.getResponseHeaders().set("Content-Type", "application/json");
                t.sendResponseHeaders(200, body.length);
                t.getResponseBody().write(body);
            }
        }
    }

    static class BlobHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            try (t) {
                byte[] parseOut;
                try (Permit permit = tryAcquirePermit(t)) {
                    if (permit == null) {
                        return;
                    }
                    parseOut = handleBlob(t);
                }
                // Write the response after releasing the permit: a client that
                // stops reading can block this write for a long time, and
                // holding a permit across it stalls subsequent requests
                // (observed wedging a node with all permits stuck in write).
                if (parseOut != null) {
                    t.getResponseHeaders().set("X-Instance-Type", instanceType);
                    t.sendResponseHeaders(200, parseOut.length);
                    t.getResponseBody().write(parseOut);
                }
            }
        }

        // Pipelines replay download, decompression, and parsing, returning the
        // parsed blob for the caller to write (after releasing the permit), or
        // null if an error response has already been sent. The caller owns the
        // exchange.
        private byte[] handleBlob(HttpExchange t) throws IOException {
            URI replayUrl;
            try {
                Map<String, String> query = splitQuery(t.getRequestURI());
                replayUrl = URI.create(query.get("replay_url"));
            } catch (Exception e) {
                System.err.println("Failed to parse replay_url from request: " + t.getRequestURI());
                e.printStackTrace();
                // Missing or malformed replay_url query parameter
                t.sendResponseHeaders(500, -1);
                return null;
            }

            long tStartNanos = System.nanoTime();
            long deadlineNanos = tStartNanos + TimeUnit.SECONDS.toNanos(DOWNLOAD_TIMEOUT_SECONDS);
            System.err.println("Download started for replay_url: " + replayUrl);
            try (DownloadInputStream downloadStream = openDownloadStream(replayUrl, deadlineNanos)) {
                long tHeadersNanos = System.nanoTime();
                byte[] parseOut;
                try (InputStream pi = openParseInput(downloadStream)) {
                    ByteArrayOutputStream parseOutStream = new ByteArrayOutputStream();
                    new Parse(pi, parseOutStream, true);
                    parseOut = parseOutStream.toByteArray();
                } catch (Exception ex) {
                    // Check for a mid-stream download error/timeout first so a
                    // network drop or stall is reported as a retryable 500
                    // download failure, never misclassified as a 204
                    // decompression/corrupted-replay error.
                    Throwable downloadErr = downloadStream.getDownloadError();
                    if (downloadErr != null || hasDownloadException(ex)) {
                        Throwable cause = downloadErr != null ? downloadErr : ex;
                        if (isDownloadTimeout(cause)) {
                            downloadTimeouts.incrementAndGet();
                        }
                        cause.printStackTrace();
                        System.err.println("Download failed for replay_url: " + replayUrl);
                        t.sendResponseHeaders(500, -1);
                        return null;
                    }
                    if (ex instanceof DecompressionException) {
                        ex.printStackTrace();
                        System.err.println("Decompression failed for replay_url: " + replayUrl);
                        // Corrupted/truncated replay, don't retry
                        t.sendResponseHeaders(204, -1);
                        return null;
                    }
                    String msg = ex.getMessage();
                    if ("given stream does not seem to contain a valid replay".equals(msg)
                            || "FAILED_TO_UNCOMPRESS(5)".equals(msg)
                            || "java.lang.reflect.InvocationTargetException".equals(msg)
                            || (msg != null && (msg.startsWith("invalid embedded packet size")
                                    || msg.startsWith("corrupted replay:")))) {
                        ex.printStackTrace();
                        System.err.println("Corrupted/truncated replay for replay_url: " + replayUrl);
                        // Corrupted/truncated replay, don't retry
                        t.sendResponseHeaders(204, -1);
                        return null;
                    }
                    ex.printStackTrace();
                    System.err.println("Parse failed for replay_url: " + replayUrl);
                    t.sendResponseHeaders(500, -1);
                    return null;
                } finally {
                    long completedNanos = downloadStream.getCompletedNanos();
                    if (completedNanos > 0) {
                        recordDownload(TimeUnit.NANOSECONDS.toMillis(completedNanos - tStartNanos));
                    }
                }
                long tParsedNanos = System.nanoTime();
                long totalMs = TimeUnit.NANOSECONDS.toMillis(tParsedNanos - tStartNanos);
                long parseMs = TimeUnit.NANOSECONDS.toMillis(tParsedNanos - tHeadersNanos);
                System.err.format("download+parse: %dms (%s)\n", totalMs, replayUrl);
                recordParse(parseMs);

                return parseOut;
            } catch (Exception e) {
                if (isDownloadTimeout(e)) {
                    downloadTimeouts.incrementAndGet();
                }
                e.printStackTrace();
                System.err.println("Download failed for replay_url: " + replayUrl);
                // Network/connection or HTTP error while downloading, may be worth retrying
                t.sendResponseHeaders(500, -1);
                return null;
            }
        }

        // Wraps HttpClient's streaming InputStream (from BodyHandlers.ofInputStream)
        // to enforce the overall download deadline and tag any mid-stream network
        // failure/timeout as DownloadException so it is never mistaken for a
        // decompression or Parse error.
        private static final class DownloadInputStream extends FilterInputStream {
            private final URI uri;
            private final Thread deadlineThread;
            private volatile boolean timedOut;
            private volatile boolean closed;
            private volatile Throwable downloadError;
            private volatile long completedNanos;

            DownloadInputStream(InputStream in, long remainingNanos, URI uri) {
                super(in);
                this.uri = uri;
                this.deadlineThread = Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(Duration.ofNanos(Math.max(1L, remainingNanos)));
                        timedOut = true;
                        in.close();
                    } catch (InterruptedException | IOException ignored) {
                    }
                });
            }

            Throwable getDownloadError() {
                return downloadError;
            }

            long getCompletedNanos() {
                return completedNanos;
            }

            private DownloadException failDownload(IOException e) {
                Throwable cause = timedOut
                        ? new TimeoutException(
                                "download exceeded " + DOWNLOAD_TIMEOUT_SECONDS + "s for " + uri)
                        : e;
                downloadError = cause;
                return new DownloadException(cause);
            }

            @Override
            public int read() throws IOException {
                try {
                    int b = in.read();
                    if (b == -1 && completedNanos == 0) {
                        completedNanos = System.nanoTime();
                        deadlineThread.interrupt();
                    }
                    return b;
                } catch (IOException e) {
                    if (closed && !timedOut) {
                        throw e;
                    }
                    throw failDownload(e);
                }
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                try {
                    int n = in.read(b, off, len);
                    if (n == -1 && completedNanos == 0) {
                        completedNanos = System.nanoTime();
                        deadlineThread.interrupt();
                    }
                    return n;
                } catch (IOException e) {
                    if (closed && !timedOut) {
                        throw e;
                    }
                    throw failDownload(e);
                }
            }

            @Override
            public void close() throws IOException {
                closed = true;
                deadlineThread.interrupt();
                super.close();
            }
        }

        private static boolean hasDownloadException(Throwable e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof DownloadException) {
                    return true;
                }
            }
            return false;
        }

        private static <T> HttpResponse.BodyHandler<T> okOnly(HttpResponse.BodyHandler<T> onOk) {
            return info -> {
                if (info.statusCode() / 100 != 2) {
                    return HttpResponse.BodySubscribers.replacing(null);
                }
                return onOk.apply(info);
            };
        }

        // Sends the request and waits for response headers (bounded by
        // REQUEST_TIMEOUT on the request and the remaining download deadline).
        // On 2xx, returns a streaming DownloadInputStream backed by
        // BodyHandlers.ofInputStream() so decompression and parsing pipeline
        // directly with the download.
        private static DownloadInputStream openDownloadStream(URI replayUrl, long deadlineNanos)
                throws IOException, InterruptedException, TimeoutException {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(replayUrl)
                    .timeout(REQUEST_TIMEOUT)
                    .build();
            CompletableFuture<HttpResponse<InputStream>> future =
                    HTTP_CLIENT.sendAsync(request, okOnly(HttpResponse.BodyHandlers.ofInputStream()));
            try {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    throw new TimeoutException(
                            "download exceeded " + DOWNLOAD_TIMEOUT_SECONDS + "s for " + replayUrl);
                }
                HttpResponse<InputStream> response =
                        future.get(remainingNanos, TimeUnit.NANOSECONDS);
                if (response.statusCode() / 100 != 2) {
                    throw new IOException("Unexpected HTTP status " + response.statusCode() + " for " + replayUrl);
                }
                long bodyRemainingNanos = deadlineNanos - System.nanoTime();
                if (bodyRemainingNanos <= 0) {
                    try {
                        response.body().close();
                    } catch (IOException ignored) {
                    }
                    throw new TimeoutException(
                            "download exceeded " + DOWNLOAD_TIMEOUT_SECONDS + "s for " + replayUrl);
                }
                return new DownloadInputStream(response.body(), bodyRemainingNanos, replayUrl);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException(cause);
            } finally {
                if (!future.isDone()) {
                    future.cancel(true);
                }
            }
        }

        private static InputStream openParseInput(InputStream downloadStream) throws IOException {
            InputStream raw = new BufferedInputStream(downloadStream, 64 * 1024);
            try {
                // Sniff the first 4 bytes, then rewind so the decompressor sees
                // the replay from the start.
                raw.mark(4);
                byte[] header = raw.readNBytes(4);
                raw.reset();
                return wrapParseInput(raw, header);
            } catch (IOException e) {
                // Don't leak the stream if a decompressor constructor rejects the data.
                try {
                    raw.close();
                } catch (IOException closeError) {
                    e.addSuppressed(closeError);
                }
                throw e;
            }
        }

        // Wrap the raw replay stream in the appropriate decompressing stream
        // for its compression type. Compressed streams are guarded so a
        // failure while decompressing is distinguishable from a failure in
        // Parse's own logic or a download error. Decompression happens lazily
        // as Parse reads, so there's no full copy of the replay in memory.
        private static InputStream wrapParseInput(InputStream raw, byte[] header) throws IOException {
            try {
                if (isZstd(header)) {
                    return guardDecompression(new ZstdCompressorInputStream(raw));
                } else if (isBzip2(header)) {
                    return guardDecompression(new BZip2CompressorInputStream(raw));
                } else {
                    return raw;
                }
            } catch (IOException e) {
                if (hasDownloadException(e)) {
                    throw e;
                }
                throw new DecompressionException(e);
            }
        }

        // Zstd magic number bytes, in file order (little-endian representation of 0xFD2FB528)
        private static final byte[] ZSTD_MAGIC = {
            (byte) 0x28, (byte) 0xB5, (byte) 0x2F, (byte) 0xFD
        };

        public static boolean isZstd(byte[] data) {
            if (data == null || data.length < ZSTD_MAGIC.length) {
                return false;
            }
            for (int i = 0; i < ZSTD_MAGIC.length; i++) {
                if (data[i] != ZSTD_MAGIC[i]) {
                    return false;
                }
            }
            return true;
        }

        public static boolean isBzip2(byte[] data) {
            if (data == null || data.length < 4) {
                return false;
            }
            // bzip2 files start with "BZh" followed by a digit '1'-'9'
            // indicating the block size (100k-900k)
            return data[0] == 'B'
                && data[1] == 'Z'
                && data[2] == 'h'
                && data[3] >= '1' && data[3] <= '9';
        }

        /**
         * Wraps a decompressing InputStream so that any IOException thrown
         * while reading from it (e.g. corrupted or truncated compressed data)
         * is rethrown as a DecompressionException, distinguishing it from
         * errors thrown by Parse's own logic once decompression succeeds.
         * DownloadExceptions are passed through unwrapped so network errors
         * and download timeouts are not misclassified as decompression errors.
         */
        private static InputStream guardDecompression(InputStream compressorStream) {
            return new FilterInputStream(compressorStream) {
                @Override
                public int read() throws IOException {
                    try {
                        return super.read();
                    } catch (IOException e) {
                        if (hasDownloadException(e)) {
                            throw e;
                        }
                        throw new DecompressionException(e);
                    }
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    try {
                        return super.read(b, off, len);
                    } catch (IOException e) {
                        if (hasDownloadException(e)) {
                            throw e;
                        }
                        throw new DecompressionException(e);
                    }
                }
            };
        }
    }

    public static Map<String, String> splitQuery(URI uri) throws UnsupportedEncodingException {
        Map<String, String> query_pairs = new LinkedHashMap<String, String>();
        String query = uri.getQuery();
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int idx = pair.indexOf("=");
            query_pairs.put(URLDecoder.decode(pair.substring(0, idx), "UTF-8"),
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8"));
        }
        return query_pairs;
    }
}

class RegisterTask extends TimerTask {
    public void run() {
        if (System.getenv().containsKey("SERVICE_REGISTRY_HOST")) {
            try {
                String registryHost = System.getenv().get("SERVICE_REGISTRY_HOST");
                String hostPort;
                String externalHostname = System.getenv().get("EXTERNAL_HOSTNAME");
                if (externalHostname != null && !externalHostname.isBlank()) {
                    // Explicitly configured externally accessible hostname:
                    // advertise it as-is instead of querying the registry
                    // for our external IP or reading the local network config.
                    hostPort = withDefaultPort(externalHostname);
                } else if (System.getenv().containsKey("EXTERNAL")) {
                    // If configured as external, request external IP and report it
                    hostPort = withDefaultPort(httpGet("http://" + registryHost + "/ip").trim());
                } else {
                    // Otherwise, use the local host's address as the internal IP
                    hostPort = withDefaultPort(java.net.InetAddress.getLocalHost().getHostAddress());
                }
                long nproc = Main.MAX_THREADS;
                String registerUrl = "http://" + registryHost + "/register/parser/" + hostPort
                        + "?size=" + nproc + "&key=" + System.getenv().get("RETRIEVER_SECRET");
                System.err.println("POST " + registerUrl);
                httpPost(registerUrl);
            } catch (Exception e) {
                System.err.println(e);
            }
        }
    }

    // The value registered with the registry is a host[:port] path segment.
    // Accepts a bare hostname/IP (parser port appended), host:port (used
    // as-is), or a bracketed/bare IPv6 literal, tolerating a scheme or
    // trailing path if a URL was configured instead of a bare host.
    static String withDefaultPort(String host) {
        String h = host.trim();
        int schemeEnd = h.indexOf("://");
        if (schemeEnd >= 0) {
            h = h.substring(schemeEnd + 3);
        }
        int slash = h.indexOf('/');
        if (slash >= 0) {
            h = h.substring(0, slash);
        }
        if (h.isEmpty()) {
            return h;
        }
        if (h.startsWith("[")) {
            // "[::1]" or "[::1]:<port>"
            return h.endsWith("]") ? h + ":" + Main.PARSER_PORT : h;
        }
        long colons = h.chars().filter(c -> c == ':').count();
        if (colons == 0) {
            return h + ":" + Main.PARSER_PORT;
        }
        if (colons == 1) {
            // Already host:port (tolerate a trailing colon)
            return h.endsWith(":") ? h + Main.PARSER_PORT : h;
        }
        // Bare IPv6 literal: bracket it so the port separator is unambiguous
        return "[" + h + "]:" + Main.PARSER_PORT;
    }

    private static String httpGet(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .GET()
                .build();
        HttpResponse<String> response = Main.HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        return response.body();
    }

    private static void httpPost(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        Main.HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
    }
}
