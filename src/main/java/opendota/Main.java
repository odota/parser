package opendota;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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

    // Caps concurrent /blob requests (and threads) since each one holds full
    // in-memory copies of the replay (raw, decompressed, and parsed output)
    // at once; an unbounded thread pool could spawn enough concurrent
    // requests to exhaust available memory under load.
    static final int MAX_THREADS = Runtime.getRuntime().availableProcessors() * 5;
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    static final long DOWNLOAD_TIMEOUT_SECONDS = 180;
    static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
    static volatile String instanceType =
        System.getProperty("os.arch") + "-" + Runtime.getRuntime().availableProcessors() + "c";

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
        detectCloudInstanceTypeAsync();

        // Configure com.sun.net.httpserver request/response timeouts (in ms)
        // before HttpServer initializes ServerConfig, so stalled clients
        // cannot hold sockets/FDs open indefinitely.
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) {
            System.setProperty("sun.net.httpserver.maxReqTime", "60000");
        }
        if (System.getProperty("sun.net.httpserver.maxRspTime") == null) {
            System.setProperty("sun.net.httpserver.maxRspTime", "300000");
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(Integer.valueOf("5600")), 0);
        server.createContext("/", new MyHandler());
        server.createContext("/healthz", new HealthHandler());
        server.createContext("/blob", new BlobHandler());
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(MAX_THREADS));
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
                t.getResponseHeaders().set("X-Instance-Type", instanceType);
                t.sendResponseHeaders(200, 0);
                InputStream is = t.getRequestBody();
                OutputStream os = t.getResponseBody();
                boolean blob = false;
                if (t.getRequestURI().getRawQuery() != null && t.getRequestURI().getRawQuery().contains("blob")) {
                    blob = true;
                }
                try {
                    new Parse(is, os, blob);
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

    static class BlobHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange t) throws IOException {
            try (t) {
                URI replayUrl;
                try {
                    Map<String, String> query = splitQuery(t.getRequestURI());
                    replayUrl = URI.create(query.get("replay_url"));
                } catch (Exception e) {
                    System.err.println("Failed to parse replay_url from request: " + t.getRequestURI());
                    e.printStackTrace();
                    // Missing or malformed replay_url query parameter
                    t.sendResponseHeaders(500, -1);
                    return;
                }
                // Stage 1: download the full replay into memory
                long tStart = System.currentTimeMillis();
                System.err.println("Download started for replay_url: " + replayUrl);
                byte[] compressIn;
                try {
                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(replayUrl)
                            .timeout(REQUEST_TIMEOUT)
                            .build();
                    // The request timeout only covers receiving headers, so bound
                    // the full exchange (including the body) via the future
                    CompletableFuture<HttpResponse<byte[]>> future =
                            HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                    try {
                        compressIn = future.get(DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS).body();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw e;
                    } finally {
                        if (!future.isDone()) {
                            future.cancel(true);
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                    System.err.println("Download failed for replay_url: " + replayUrl);
                    // Network/connection failure while downloading, may be worth retrying
                    t.sendResponseHeaders(500, -1);
                    return;
                }
                long tDownloaded = System.currentTimeMillis();
                System.err.format("download: %dms (%s)\n", tDownloaded - tStart, replayUrl);

                // Stage 2: decompress (on the fly) and parse
                byte[] parseOut;
                try (InputStream pi = openParseInput(compressIn)) {
                    ByteArrayOutputStream parseOutStream = new ByteArrayOutputStream();
                    new Parse(pi, parseOutStream, true);
                    parseOut = parseOutStream.toByteArray();
                } catch (DecompressionException e) {
                    e.printStackTrace();
                    System.err.println("Decompression failed for replay_url: " + replayUrl);
                    // Corrupted/truncated replay, don't retry
                    t.sendResponseHeaders(204, -1);
                    return;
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
                        return;
                    }
                    ex.printStackTrace();
                    System.err.println("Parse failed for replay_url: " + replayUrl);
                    t.sendResponseHeaders(500, -1);
                    return;
                }
                long tParsed = System.currentTimeMillis();
                System.err.format("decompress+parse: %dms (%s)\n", tParsed - tDownloaded, replayUrl);

                t.getResponseHeaders().set("X-Instance-Type", instanceType);
                t.sendResponseHeaders(200, parseOut.length);
                t.getResponseBody().write(parseOut);
            }
        }

        private static InputStream openParseInput(byte[] compressIn) throws DecompressionException {
            // Determine compression type from the first few bytes
            byte[] header = compressIn.length >= 4 ? Arrays.copyOf(compressIn, 4) : compressIn;

            // Wrap the downloaded bytes in the appropriate decompressing stream.
            // Compressed streams are guarded so a failure while decompressing
            // is distinguishable from a failure in Parse's own logic. Decompression
            // happens lazily as Parse reads, so there's no second full in-memory
            // copy of the decompressed replay.
            try {
                if (isZstd(header)) {
                    return guardDecompression(
                            new ZstdCompressorInputStream(new ByteArrayInputStream(compressIn)));
                } else if (isBzip2(header)) {
                    return guardDecompression(
                            new BZip2CompressorInputStream(new ByteArrayInputStream(compressIn)));
                } else {
                    return new ByteArrayInputStream(compressIn);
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
                String ip;
                if (System.getenv().containsKey("EXTERNAL")) {
                    // If configured as external, request external IP and report it
                    ip = httpGet("http://" + registryHost + "/ip").trim();
                } else {
                    // Otherwise, use the local host's address as the internal IP
                    ip = java.net.InetAddress.getLocalHost().getHostAddress();
                }
                long nproc = Main.MAX_THREADS;
                String registerUrl = "http://" + registryHost + "/register/parser/" + ip + ":5600"
                        + "?size=" + nproc + "&key=" + System.getenv().get("RETRIEVER_SECRET");
                System.err.println("POST " + registerUrl);
                httpPost(registerUrl);
            } catch (Exception e) {
                System.err.println(e);
            }
        }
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
