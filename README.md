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

Replay storage
----
By default, `/blob` streams the downloaded replay to a temporary file on
disk and parses from that file. Set `REPLAY_TEMP_FILE=false` to hold the
downloaded replay in memory instead.
When enabled, the file is opened with NIO's
`DELETE_ON_CLOSE`, so its bytes are held only through the open file handle
(POSIX providers unlink it at open; Windows deletes it when the last
handle closes). Nothing is left behind when the request finishes — on
success and on every failure path (download timeout/failure,
decompression and parse errors) — and the OS reclaims the space if the
process dies, even under SIGKILL (e.g. the kernel OOM killer), where no
cleanup code could run.

* `REPLAY_TEMP_DIR` — directory for the temporary file (created if needed).
  Defaults to `java.io.tmpdir`. Note that `/tmp` is a tmpfs (memory-backed)
  on some systems; point this at real disk storage if reducing memory use
  is the goal.
* The system properties `-Dopendota.replayTempFile` and
  `-Dopendota.replayTempDir` are equivalents and take precedence over the
  env vars (so `-Dopendota.replayTempFile=false` selects the in-memory
  mode). Unset, blank, or unrecognized `REPLAY_TEMP_FILE` values use the
  default temporary-file storage.

The mode in effect is reported by `/stats` as `replay_temp_file` (and
`replay_temp_dir` when enabled). The parsed output returned by `/blob` is
still held in memory either way; only the downloaded replay moves to disk
(unless `REPLAY_TEMP_FILE=false` is set).