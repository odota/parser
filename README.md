# parser
Replay parse server generating logs from replay files

Quickstart
----
* Run the Java project (it'll start a webserver on port 5600 by default; set `PORT` to override)
* Or build manually with `mvn install`
* Run manually with `java -jar target/stats-0.1.0.jar`
* POST a .dem replay file to the server (example: scripts/test.sh)
* The parser returns line-delimited JSON in the HTTP response

Server port
----
The HTTP server listens on port 5600 by default. Set `PORT` to bind a
different port (or `-Dopendota.port` to override `PORT`); the same port is
used when advertising the parser to the service registry. Invalid or
out-of-range values fall back to 5600 with a warning.

Service registry configuration
----
Every 5 seconds the parser registers itself with the service registry when
`SERVICE_REGISTRY_HOST` is set (registration is disabled when it is unset).
How the advertised host is chosen, in order of precedence:

* `EXTERNAL_HOSTNAME` — externally accessible hostname or IP to advertise,
  used verbatim instead of querying the registry or reading the local network
  configuration. A bare host gets the parser port appended
  (`parser.example.com` -> `parser.example.com:5600`); a `host:port` value is
  used as-is.
* `EXTERNAL` — when set, the external IP is requested from the registry
  (`GET http://$SERVICE_REGISTRY_HOST/ip`).
* otherwise, the local host's address (`InetAddress.getLocalHost()`).

`RETRIEVER_SECRET` is sent as the registration key.

Concurrency & streaming
----
A single concurrency limit (`MAX_THREADS`, or `-Dopendota.maxThreads`,
default `availableProcessors() * 3`) controls both direct POST parses and
`/blob` requests, and is advertised to the service registry (`?size=`).
Requests beyond the limit fail fast with HTTP 503.

`/blob` pipelines the replay download directly into decompression (zstd,
bzip2, or raw `.dem`) and parsing over a bounded in-memory chunk queue,
without buffering the full downloaded replay in memory or on disk.