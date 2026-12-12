# parser
Replay parse server generating logs from replay files

Quickstart
----
* Run the Java project (it'll start a webserver on port 5600)
* Or build manually with `mvn install`
* Run manually with `java -jar target/stats-0.1.0.jar`
* POST a .dem replay file to the server (example: scripts/test.sh)
* The parser returns line-delimited JSON in the HTTP response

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