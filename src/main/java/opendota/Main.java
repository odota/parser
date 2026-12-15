package opendota;

import java.io.ByteArrayInputStream;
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
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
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

    // Concurrency is controlled in two stages so I/O-bound /blob downloads
    // can overlap without oversubscribing CPU/heap during Clarity parsing:
    //  - INFLIGHT_PERMITS (MAX_THREADS, default cores * 4) caps total admitted
    //    requests and fails fast with 503 when saturated. Also advertised to
    //    the service registry (?size=).
    //  - PARSE_PERMITS (MAX_PARSES, default cores) caps concurrent CPU/memory-
    //    intensive parses; admitted requests wait in FIFO order (bounded by
    //    INFLIGHT_PERMITS) while downloaded replays rest cheaply on disk.
    // /stats and /healthz take no permit so they remain responsive under load.
    static final int DEFAULT_MAX_THREADS = Runtime.getRuntime().availableProcessors() * 4;
    static final int MAX_THREADS = resolvePositiveInt("opendota.maxThreads", "MAX_THREADS", DEFAULT_MAX_THREADS);
    static final int DEFAULT_MAX_PARSES = Math.min(MAX_THREADS, Runtime.getRuntime().availableProcessors());
    static final int MAX_PARSES = resolvePositiveInt("opendota.maxParses", "MAX_PARSES", DEFAULT_MAX_PARSES);
    static final Semaphore INFLIGHT_PERMITS = new Semaphore(MAX_THREADS);
    static final Semaphore PARSE_PERMITS = new Semaphore(MAX_PARSES, true);
    static final AtomicLong rejectedRequests = new AtomicLong();

    @FunctionalInterface
    interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private static Permit tryAcquireInflightPermit(HttpExchange t) throws IOException {
        if (!INFLIGHT_PERMITS.tryAcquire()) {
            rejectedRequests.incrementAndGet();
            System.err.println("No inflight permit available; rejecting request with 503");
            t.sendResponseHeaders(503, -1);
            return null;
        }
        return INFLIGHT_PERMITS::release;
    }

    private static Permit acquireParsePermit() throws InterruptedException {
        PARSE_PERMITS.acquire();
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

    // By default, /blob streams the downloaded replay to a temporary file
    // on disk and parses from it (see TempReplayFile). Set
    // REPLAY_TEMP_FILE=false (or -Dopendota.replayTempFile=false) to hold
    // the downloaded replay bytes in memory until parsing instead.
    // REPLAY_TEMP_DIR (or -Dopendota.replayTempDir) overrides the temp
    // directory, which defaults to java.io.tmpdir.
    static final boolean REPLAY_TEMP_FILE = resolveReplayTempFile();
    static final Path REPLAY_TEMP_DIR = resolveReplayTempDir(REPLAY_TEMP_FILE);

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

    // Temporary file storage by default: unset/blank means the default
    // (true), false/0/no/off selects in-memory storage, and anything
    // unrecognized falls back to the default with a warning.
    private static boolean resolveReplayTempFile() {
        String value = System.getProperty("opendota.replayTempFile");
        if (value == null) {
            value = System.getenv("REPLAY_TEMP_FILE");
        }
        if (value == null || value.isBlank()) {
            return true;
        }
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true":
            case "1":
            case "yes":
            case "on":
                return true;
            case "false":
            case "0":
            case "no":
            case "off":
                return false;
            default:
                System.err.println("Unrecognized REPLAY_TEMP_FILE value '" + value
                        + "'; using temporary file storage (the default)");
                return true;
        }
    }

    // Null means java.io.tmpdir. An explicit directory that cannot be
    // created falls back to it rather than failing every download.
    private static Path resolveReplayTempDir(boolean tempFileEnabled) {
        if (!tempFileEnabled) {
            return null;
        }
        String value = System.getProperty("opendota.replayTempDir");
        if (value == null) {
            value = System.getenv("REPLAY_TEMP_DIR");
        }
        if (value == null || value.isBlank()) {
            return null;
        }
        Path dir = Path.of(value.trim());
        try {
            Files.createDirectories(dir);
            return dir;
        } catch (IOException e) {
            System.err.println("Replay temp dir " + dir + " is not usable (" + e + "); using java.io.tmpdir");
            return null;
        }
    }

    /**
     * A downloaded replay spooled to a temp file opened with
     * StandardOpenOption.DELETE_ON_CLOSE. The bytes are held only through
     * the open channel: POSIX providers unlink the file at open, other
     * providers delete it when the last handle closes -- in both cases the
     * OS discards the data when the channel closes, and also if the JVM
     * dies for any reason (including SIGKILL from the kernel OOM killer,
     * where no finally block or shutdown hook runs). No directory-entry
     * cleanup is left to application code.
     */
    static final class TempReplayFile implements AutoCloseable {
        private final FileChannel channel;

        private TempReplayFile(FileChannel channel) {
            this.channel = channel;
        }

        static TempReplayFile create() throws IOException {
            Path path = REPLAY_TEMP_DIR != null
                    ? Files.createTempFile(REPLAY_TEMP_DIR, "replay-", ".dem")
                    : Files.createTempFile("replay-", ".dem");
            try {
                return new TempReplayFile(FileChannel.open(path, StandardOpenOption.READ,
                        StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE));
            } catch (IOException e) {
                // Don't leak the empty named file.
                try {
                    Files.deleteIfExists(path);
                } catch (IOException deleteError) {
                    e.addSuppressed(deleteError);
                }
                throw e;
            }
        }

        FileChannel channel() {
            return channel;
        }

        @Override
        public void close() {
            try {
                channel.close(); // deletes the file (DELETE_ON_CLOSE)
            } catch (IOException e) {
                System.err.println("Failed to close temp replay file: " + e);
            }
        }
    }

    /**
     * Unified handle for a downloaded replay stored either in memory or in a
     * DELETE_ON_CLOSE temporary file.
     */
    sealed interface ReplayData extends AutoCloseable {
        /** Opens a mark/reset-capable stream over the raw downloaded bytes. */
        InputStream openStream() throws IOException;

        @Override
        void close();

        record InMemory(byte[] bytes) implements ReplayData {
            @Override
            public InputStream openStream() {
                return new ByteArrayInputStream(bytes);
            }

            @Override
            public void close() {
            }
        }

        record TempFile(TempReplayFile file) implements ReplayData {
            @Override
            public InputStream openStream() throws IOException {
                file.channel().position(0);
                return new BufferedInputStream(Channels.newInputStream(file.channel()));
            }

            @Override
            public void close() {
                file.close();
            }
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
        System.err.println("Concurrency limits: MAX_THREADS=" + MAX_THREADS + ", MAX_PARSES=" + MAX_PARSES);
        if (REPLAY_TEMP_FILE) {
            System.err.println("REPLAY_TEMP_FILE=true; storing downloaded replays in temporary files under "
                    + (REPLAY_TEMP_DIR != null ? REPLAY_TEMP_DIR : System.getProperty("java.io.tmpdir")));
        } else {
            System.err.println("Holding downloaded replays in memory");
        }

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
        // Concurrency is gated by INFLIGHT_PERMITS and PARSE_PERMITS.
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
            try (t; Permit inflight = tryAcquireInflightPermit(t)) {
                if (inflight == null) {
                    return;
                }
                try (Permit parsePermit = acquireParsePermit()) {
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
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    t.sendResponseHeaders(503, -1);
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
                stats.addProperty("active_inflight", MAX_THREADS - INFLIGHT_PERMITS.availablePermits());
                stats.addProperty("max_inflight", MAX_THREADS);
                stats.addProperty("active_parses", MAX_PARSES - PARSE_PERMITS.availablePermits());
                stats.addProperty("max_parses", MAX_PARSES);
                stats.addProperty("rejected_requests", rejectedRequests.get());
                stats.addProperty("replay_temp_file", REPLAY_TEMP_FILE);
                if (REPLAY_TEMP_FILE) {
                    stats.addProperty("replay_temp_dir", REPLAY_TEMP_DIR != null
                            ? REPLAY_TEMP_DIR.toString() : System.getProperty("java.io.tmpdir"));
                }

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
                try (Permit inflight = tryAcquireInflightPermit(t)) {
                    if (inflight == null) {
                        return;
                    }
                    parseOut = handleBlob(t);
                }
                // Write the response after releasing the inflight permit: a client
                // that stops reading can block this write for a long time, and
                // holding a permit across it stalls every queued parse behind it
                // (observed wedging a node with all permits stuck in write).
                if (parseOut != null) {
                    t.getResponseHeaders().set("X-Instance-Type", instanceType);
                    t.sendResponseHeaders(200, parseOut.length);
                    t.getResponseBody().write(parseOut);
                }
            }
        }

        // Downloads and parses the replay, returning the parsed blob for the
        // caller to write (after it releases the inflight permit), or null if an
        // error response has already been sent. The caller owns the exchange.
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

            // Stage 1: download the full replay into a ReplayData handle (temp
            // file on disk by default, or in-memory when REPLAY_TEMP_FILE=false).
            // Try-with-resources closes and deletes any temp file on every exit path.
            long tStart = System.currentTimeMillis();
            System.err.println("Download started for replay_url: " + replayUrl);
            try (ReplayData replay = downloadReplay(replayUrl)) {
                long tDownloaded = System.currentTimeMillis();
                System.err.format("download: %dms (%s)\n", tDownloaded - tStart, replayUrl);
                recordDownload(tDownloaded - tStart);

                // Stage 2: acquire a CPU/memory parse permit, then decompress on
                // the fly and parse. Holding PARSE_PERMITS only here lets downloads
                // overlap without oversubscribing CPU/heap.
                byte[] parseOut;
                try (Permit parsePermit = acquireParsePermit();
                        InputStream pi = openParseInput(replay)) {
                    ByteArrayOutputStream parseOutStream = new ByteArrayOutputStream();
                    new Parse(pi, parseOutStream, true);
                    parseOut = parseOutStream.toByteArray();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    t.sendResponseHeaders(503, -1);
                    return null;
                } catch (DecompressionException e) {
                    e.printStackTrace();
                    System.err.println("Decompression failed for replay_url: " + replayUrl);
                    // Corrupted/truncated replay, don't retry
                    t.sendResponseHeaders(204, -1);
                    return null;
                } catch (Exception ex) {
                    String msg = ex.getMessage();
                    if ("given stream does not seem to contain a valid replay".equals(msg)
                            || "FAILED_TO_UNCOMPRESS(5)".equals(msg)
                            || "java.lang.reflect.InvocationTargetException".equals(msg)
                            || (msg != null && msg.startsWith("invalid embedded packet size"))) {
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
                }
                long tParsed = System.currentTimeMillis();
                System.err.format("decompress+parse: %dms (%s)\n", tParsed - tDownloaded, replayUrl);
                recordParse(tParsed - tDownloaded);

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

        // Streams response bytes directly into an already-open FileChannel
        // (preserving DELETE_ON_CLOSE semantics) with 1-chunk backpressure.
        // Because getBody() completes only on onComplete/onError, sendAsync().get(timeout)
        // enforces the full headers+body deadline and cancels stalled transfers.
        private static final class FileChannelBodySubscriber
                implements HttpResponse.BodySubscriber<Void> {
            private final FileChannel channel;
            private final CompletableFuture<Void> result = new CompletableFuture<>();
            private volatile Flow.Subscription subscription;

            FileChannelBodySubscriber(FileChannel channel) {
                this.channel = channel;
            }

            @Override
            public CompletionStage<Void> getBody() {
                return result;
            }

            @Override
            public void onSubscribe(Flow.Subscription s) {
                this.subscription = s;
                s.request(1);
            }

            @Override
            public void onNext(List<ByteBuffer> items) {
                try {
                    for (ByteBuffer buf : items) {
                        while (buf.hasRemaining()) {
                            channel.write(buf);
                        }
                    }
                    subscription.request(1);
                } catch (IOException e) {
                    subscription.cancel();
                    result.completeExceptionally(e);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                result.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                result.complete(null);
            }
        }

        private static <T> HttpResponse.BodyHandler<T> okOnly(HttpResponse.BodyHandler<T> onOk) {
            return info -> {
                if (info.statusCode() / 100 != 2) {
                    return HttpResponse.BodySubscribers.replacing(null);
                }
                return onOk.apply(info);
            };
        }

        private static ReplayData downloadReplay(URI replayUrl)
                throws IOException, InterruptedException, TimeoutException {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(replayUrl)
                    .timeout(REQUEST_TIMEOUT)
                    .build();
            if (REPLAY_TEMP_FILE) {
                TempReplayFile tempFile = TempReplayFile.create();
                try {
                    HttpResponse<Void> response = sendWithDownloadTimeout(
                            request, okOnly(info -> new FileChannelBodySubscriber(tempFile.channel())));
                    if (response.statusCode() / 100 != 2) {
                        throw new IOException("Unexpected HTTP status " + response.statusCode() + " for " + replayUrl);
                    }
                    return new ReplayData.TempFile(tempFile);
                } catch (Throwable t) {
                    tempFile.close();
                    throw t;
                }
            } else {
                HttpResponse<byte[]> response = sendWithDownloadTimeout(
                        request, okOnly(HttpResponse.BodyHandlers.ofByteArray()));
                if (response.statusCode() / 100 != 2) {
                    throw new IOException("Unexpected HTTP status " + response.statusCode() + " for " + replayUrl);
                }
                return new ReplayData.InMemory(response.body());
            }
        }

        // Sends the request and waits for the full body, bounding the whole
        // exchange (headers + body) by DOWNLOAD_TIMEOUT_SECONDS and cancelling
        // a timed-out exchange. The request timeout alone only covers headers.
        private static <T> HttpResponse<T> sendWithDownloadTimeout(
                HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException, TimeoutException {
            CompletableFuture<HttpResponse<T>> future = HTTP_CLIENT.sendAsync(request, handler);
            try {
                return future.get(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS);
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

        private static InputStream openParseInput(ReplayData replay) throws IOException {
            InputStream raw = replay.openStream();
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
        // Parse's own logic. Decompression happens lazily as Parse reads, so
        // there's no second full copy of the decompressed replay in memory.
        private static InputStream wrapParseInput(InputStream raw, byte[] header) throws DecompressionException {
            try {
                if (isZstd(header)) {
                    return guardDecompression(new ZstdCompressorInputStream(raw));
                } else if (isBzip2(header)) {
                    return guardDecompression(new BZip2CompressorInputStream(raw));
                } else {
                    return raw;
                }
            } catch (IOException e) {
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
         */
        private static InputStream guardDecompression(InputStream compressorStream) {
            return new FilterInputStream(compressorStream) {
                @Override
                public int read() throws IOException {
                    try {
                        return super.read();
                    } catch (IOException e) {
                        throw new DecompressionException(e);
                    }
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    try {
                        return super.read(b, off, len);
                    } catch (IOException e) {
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
