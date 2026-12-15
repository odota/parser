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
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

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

    // Caps concurrent parses (direct POSTs and /blob downloads+parses) since
    // each one holds in-memory copies of the replay (the raw replay is
    // streamed to a temp file by default; see below) and the parsed output
    // at once; more concurrent parses than this
    // could exhaust available memory under load. Enforced by PARSE_PERMITS
    // rather than by the HTTP dispatch pool so that /stats and /healthz, which
    // take no permit, always get a thread immediately instead of queueing
    // behind saturated parse threads.
    static final int MAX_THREADS = Runtime.getRuntime().availableProcessors() * 5;
    static final Semaphore PARSE_PERMITS = new Semaphore(MAX_THREADS, true);
    // Requests are admitted with tryAcquire() and fail fast with 503 when no
    // permit is available, rather than queueing unboundedly for one: queued
    // requests whose clients have already timed out otherwise pile up as
    // parked threads holding half-closed sockets.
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
        // Dispatch every exchange on a cached pool (a thread is created on
        // demand and reused for 60s) instead of a fixed pool capped at parse
        // concurrency. Parse execution itself is gated by PARSE_PERMITS in
        // MyHandler/BlobHandler, acquired before any replay bytes are read
        // or downloaded, so excess parse exchanges wait holding no replay
        // data. /stats and /healthz take no permit, reserving dispatch
        // capacity for them regardless of parse load. (HttpServer has a
        // single global executor and the exchange's request/context is not
        // yet available when it submits the exchange task, so there is no
        // per-context executor to route /stats to a dedicated thread.)
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();

        // Re-register ourselves
        Timer timer = new Timer();
        TimerTask task = new RegisterTask();
        timer.schedule(task, 0, 5000);
    }

    static class MyHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            try (t) {
                if (!PARSE_PERMITS.tryAcquire()) {
                    System.err.println("No parse permit available; rejecting request with 503");
                    t.sendResponseHeaders(503, -1);
                    return;
                }
                try {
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
                } finally {
                    PARSE_PERMITS.release();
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
                if (!PARSE_PERMITS.tryAcquire()) {
                    System.err.println("No parse permit available; rejecting request with 503");
                    t.sendResponseHeaders(503, -1);
                    return;
                }
                byte[] parseOut;
                try {
                    parseOut = handleBlob(t);
                } finally {
                    PARSE_PERMITS.release();
                }
                // Write the response after releasing the permit: a client that
                // stops reading can block this write for a long time, and
                // holding a permit across it stalls every queued parse behind
                // it (observed wedging a node with all permits stuck in write).
                if (parseOut != null) {
                    t.getResponseHeaders().set("X-Instance-Type", instanceType);
                    t.sendResponseHeaders(200, parseOut.length);
                    t.getResponseBody().write(parseOut);
                }
            }
        }

        // Downloads and parses the replay, returning the parsed blob for the
        // caller to write (after it releases the parse permit), or null if an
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
            // Stage 1: download the full replay, into memory or (when
            // REPLAY_TEMP_FILE is enabled) streamed to a DELETE_ON_CLOSE
            // temp file on disk (see TempReplayFile). The finally below
            // closes that file -- deleting it -- on every exit path:
            // success, download failure/timeout, and decompression/parse
            // failure.
            TempReplayFile tempReplayFile = null;
            try {
                long tStart = System.currentTimeMillis();
                System.err.println("Download started for replay_url: " + replayUrl);
                byte[] compressIn = null;
                try {
                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(replayUrl)
                            .timeout(REQUEST_TIMEOUT)
                            .build();
                    if (REPLAY_TEMP_FILE) {
                        tempReplayFile = TempReplayFile.create();
                        downloadToChannel(request, tempReplayFile.channel());
                    } else {
                        compressIn = sendWithDownloadTimeout(request, HttpResponse.BodyHandlers.ofByteArray());
                    }
                } catch (Exception e) {
                    if (isDownloadTimeout(e)) {
                        downloadTimeouts.incrementAndGet();
                    }
                    e.printStackTrace();
                    System.err.println("Download failed for replay_url: " + replayUrl);
                    // Network/connection failure while downloading, may be worth retrying
                    t.sendResponseHeaders(500, -1);
                    return null;
                }
                long tDownloaded = System.currentTimeMillis();
                System.err.format("download: %dms (%s)\n", tDownloaded - tStart, replayUrl);
                recordDownload(tDownloaded - tStart);

                // Stage 2: decompress (on the fly) and parse. The parse
                // stream is closed (try-with-resources) before the finally
                // above closes the temp file.
                byte[] parseOut;
                try (InputStream pi = tempReplayFile != null
                        ? openParseInput(tempReplayFile) : openParseInput(compressIn)) {
                    ByteArrayOutputStream parseOutStream = new ByteArrayOutputStream();
                    new Parse(pi, parseOutStream, true);
                    parseOut = parseOutStream.toByteArray();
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
            } finally {
                if (tempReplayFile != null) {
                    tempReplayFile.close();
                }
            }
        }

        // One delivered body chunk, or a terminal signal (error / EOF).
        private record BodyChunk(List<ByteBuffer> buffers, Throwable error, boolean eof) {
        }

        // Bridges HttpClient's push-based BodySubscriber (invoked on
        // HttpClient's own delivery threads) to this handler thread via a
        // bounded queue. Demand is capped at the queue capacity and topped
        // up one-for-one as the reader consumes, so at most QUEUE_CAPACITY
        // chunks are ever in flight and onNext never has to block. The
        // reader polls with the remaining download deadline instead of
        // parking in InputStream.read(): a server that stalls mid-body
        // (headers received, then silence) therefore cannot wedge the
        // thread -- and the parse permit it holds -- forever, which a
        // per-chunk deadline check alone could never fire for (observed
        // nodes wedged at 0 parses/min with load 0.00). No watchdog thread
        // is needed; HttpRequest.timeout() only bounds the headers phase.
        private static final class QueuedBodySubscriber
                implements HttpResponse.BodySubscriber<Void> {
            private static final int QUEUE_CAPACITY = 64;
            private static final CompletionStage<Void> DONE =
                    CompletableFuture.completedFuture(null);

            // One slot beyond the demand bound is reserved for the terminal
            // chunk: demand never exceeds QUEUE_CAPACITY in-flight batches,
            // so a terminal signal always finds a free slot. This matters
            // because onComplete/onError can be delivered synchronously on
            // the reader thread itself (inside consumed() -> request(1));
            // retrying an offer into a full queue there deadlocks against
            // the reader, the only thread that drains the queue (observed
            // permits leaking permanently in offerTerminal).
            final BlockingQueue<BodyChunk> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY + 1);
            private volatile Flow.Subscription subscription;
            private volatile boolean cancelled;

            // Completed immediately, like the JDK's own stream subscriber:
            // the consumer reads from `queue`, not from a returned body
            // object, and sendAsync(...).get() should return as soon as
            // the headers arrive.
            @Override
            public CompletionStage<Void> getBody() {
                return DONE;
            }

            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription = s;
                s.request(QUEUE_CAPACITY);
            }

            @Override
            public void onNext(List<ByteBuffer> items) {
                if (cancelled || queue.offer(new BodyChunk(items, null, false))) {
                    return;
                }
                // Demand never exceeds the queue capacity, so the queue
                // cannot fill while the reader keeps up; treat a full
                // queue as a broken publisher and fail the download.
                cancelSubscription();
                offerTerminal(new BodyChunk(null,
                        new IOException("download chunk queue overflow"), false));
            }

            @Override
            public void onError(Throwable t) {
                offerTerminal(new BodyChunk(null, t, false));
            }

            @Override
            public void onComplete() {
                offerTerminal(new BodyChunk(null, null, true));
            }

            // Terminal signals are not demand-bound. The reserved slot
            // above means this offer succeeds immediately whenever the
            // publisher respects demand; the retry only guards against a
            // broken publisher overfilling the queue, where the reader is
            // in its poll loop and will drain a slot (or cancel()).
            private void offerTerminal(BodyChunk terminal) {
                while (!cancelled && !queue.offer(terminal)) {
                    LockSupport.parkNanos(1_000_000);
                }
            }

            void consumed() {
                Flow.Subscription s = subscription;
                if (!cancelled && s != null) {
                    s.request(1);
                }
            }

            void cancel() {
                cancelled = true;
                cancelSubscription();
            }

            private void cancelSubscription() {
                Flow.Subscription s = subscription;
                if (s != null) {
                    s.cancel();
                }
            }
        }

        // Streams the download body into the temp file's channel. The whole
        // exchange (headers plus body) is bounded by
        // DOWNLOAD_TIMEOUT_SECONDS from the start; headers are additionally
        // bounded by the request timeout (REQUEST_TIMEOUT, set on the
        // request). Leaves the channel rewound to position 0, ready to
        // parse.
        private static void downloadToChannel(HttpRequest request, FileChannel channel)
                throws IOException, InterruptedException, TimeoutException {
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(DOWNLOAD_TIMEOUT_SECONDS);
            QueuedBodySubscriber subscriber = new QueuedBodySubscriber();
            try {
                HttpResponse.BodyHandler<Void> handler = info -> subscriber;
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    throw new TimeoutException(
                            "download exceeded " + DOWNLOAD_TIMEOUT_SECONDS + "s for " + request.uri());
                }
                HTTP_CLIENT.sendAsync(request, handler).get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                subscriber.cancel();
                throw e;
            } catch (InterruptedException e) {
                subscriber.cancel();
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException e) {
                subscriber.cancel();
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException(cause);
            }
            try {
                while (true) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0) {
                        throw new TimeoutException(
                                "download exceeded " + DOWNLOAD_TIMEOUT_SECONDS + "s for " + request.uri());
                    }
                    BodyChunk chunk;
                    try {
                        chunk = subscriber.queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                    if (chunk == null) {
                        // Nothing arrived within the remaining deadline: the
                        // server stalled mid-body. The subscription is
                        // cancelled in the finally below.
                        throw new TimeoutException(
                                "download exceeded " + DOWNLOAD_TIMEOUT_SECONDS + "s for " + request.uri());
                    }
                    if (chunk.eof()) {
                        break;
                    }
                    if (chunk.error() != null) {
                        Throwable error = chunk.error();
                        if (error instanceof IOException io) {
                            throw io;
                        }
                        throw new IOException(error);
                    }
                    for (ByteBuffer buffer : chunk.buffers()) {
                        while (buffer.hasRemaining()) {
                            channel.write(buffer);
                        }
                    }
                    subscriber.consumed();
                }
            } finally {
                subscriber.cancel();
            }
            channel.position(0);
        }

        // Sends the request and waits for the full body to be held in
        // memory, bounding the whole exchange by DOWNLOAD_TIMEOUT_SECONDS
        // and cancelling a timed-out exchange. The request timeout alone
        // only covers receiving headers.
        private static <T> T sendWithDownloadTimeout(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws InterruptedException, ExecutionException, TimeoutException {
            CompletableFuture<HttpResponse<T>> future = HTTP_CLIENT.sendAsync(request, handler);
            try {
                return future.get(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS).body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } finally {
                if (!future.isDone()) {
                    future.cancel(true);
                }
            }
        }

        private static InputStream openParseInput(byte[] compressIn) throws DecompressionException {
            // Determine compression type from the first few bytes
            byte[] header = Arrays.copyOf(compressIn, Math.min(compressIn.length, 4));
            return wrapParseInput(new ByteArrayInputStream(compressIn), header);
        }

        private static InputStream openParseInput(TempReplayFile replayFile) throws IOException {
            FileChannel channel = replayFile.channel();
            // Sniff the first bytes, then rewind so the decompressor sees
            // the replay from the start.
            ByteBuffer headerBuffer = ByteBuffer.allocate(4);
            channel.position(0);
            while (headerBuffer.hasRemaining() && channel.read(headerBuffer) != -1) {
            }
            channel.position(0);
            byte[] header = Arrays.copyOf(headerBuffer.array(), headerBuffer.position());
            InputStream raw = new BufferedInputStream(Channels.newInputStream(channel));
            try {
                return wrapParseInput(raw, header);
            } catch (IOException e) {
                // Don't leak the channel if a decompressor constructor
                // rejects the data.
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
