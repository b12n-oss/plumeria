# HTTPS

Give the server certificate files and it speaks TLS itself, with no proxy in
front. It needs OpenSSL 3: Homebrew's `openssl@3` on macOS (never the system
LibreSSL in `/usr/lib`), `libssl.so.3` on Linux, or wherever
`JOLT_OPENSSL_LIBDIR` points. A server without `:tls` never loads it.

```clojure
(http/run-server handler
  {:port 443 :host "0.0.0.0"
   :tls {:certs [{:cert "/etc/letsencrypt/live/example.com/fullchain.pem"
                  :key  "/etc/letsencrypt/live/example.com/privkey.pem"}
                 {:cert "/etc/letsencrypt/live/other.org/fullchain.pem"
                  :key  "/etc/letsencrypt/live/other.org/privkey.pem"}]
         :reload-ms 60000        ; how often the files are checked (default)
         :handshake-ms 10000}    ; a client gets this long to finish its handshake (default)
   :redirect-http {:port 80}})   ; optional: plain HTTP answers 301 to https
```

Each entry is a PEM certificate chain and its key. The server reads the name
the client asks for (SNI) and answers with the first certificate that covers
it, wildcards included. The first entry is the default, for a client that
sends no name or one nothing covers. Names compare without regard to case,
and a trailing dot is ignored. Every pair is loaded and checked before the
port is bound, so a missing file or a key that doesn't match its certificate
throws at start, with the file named in the `ex-data`.

The files are checked every `:reload-ms`, and a pair whose size or mtime
changed is loaded again, so a renewal from certbot takes effect within a
minute without a restart. If the new files don't load, say a renewal caught
halfway, the old certificate stays and the failure reaches `:on-error` as
`:tls-reload-failed`. The next check tries again.

Only TLS 1.2 and 1.3 are accepted, and requests carry `:scheme :https`. A
client that connects and never finishes its handshake is closed after
`:handshake-ms`, and one that sends plain HTTP to the TLS port just gets a
closed connection. Failed handshakes reach `:on-error` as
`:tls-handshake-failed`, but the default hook doesn't print them, since
scanners on the open internet make a lot of them. Past `:max-connections`, a
new TLS connection is closed without the plaintext `503`.

## Redirects and HSTS

`:redirect-http {:port 80}` starts a second, plain listener that answers every
request with a `301` to the same host and path over https. `:https-port` sets
the port in that URL and defaults to the TLS server's own, so behind port 443
the URL carries no port. A `Host` that isn't a plain host name gets `400`. The
handle from `run-server` gains `:redirect-port`, and `stop-server` stops both
listeners.

`plumeria.https/wrap-hsts` adds `Strict-Transport-Security` to responses over
https:

```clojure
(https/wrap-hsts handler {:max-age 31536000 :include-subdomains? false :preload? false})
```

Browsers remember that header for `max-age` seconds and then refuse plain
HTTP to the host, so start with a small value until HTTPS is known to work.

## Running on 443 and 80

Binding ports below 1024 takes root. Started as root, plumeria can give it up
with `:run-as`: it binds every listener (the HTTPS one and `:redirect-http`'s),
becomes that user, checks that it can't get root back, and only then accepts
a connection, so no request is ever served as root.

```clojure
(http/run-server handler {:port 443 :host "0.0.0.0"
                          :tls {:certs [{:cert "/etc/letsencrypt/live/example.com/fullchain.pem"
                                         :key  "/etc/letsencrypt/live/example.com/privkey.pem"}]}
                          :redirect-http {:port 80}
                          :run-as {:user "plumeria"}})
```

`:user` is a name or a uid, and `:group` (optional) a name or a gid. The
process takes the user's groups from the system, so a key group the user
belongs to (Debian's `ssl-cert`, say) still applies. A target of uid or gid 0
is refused, and so is a user who would keep group 0 (`wheel` or `root`).
Already running as that user, `:run-as` does nothing. Started as anyone else,
it throws before binding. If any step of the drop or its check fails, the
listeners are closed and `run-server` throws.

Certificate reload keeps working only if the new user can read the PEM files.
certbot keeps them root-only, so give the plumeria user's group read access,
for example from a certbot deploy hook:

```sh
chgrp -R plumeria /etc/letsencrypt/live /etc/letsencrypt/archive
chmod 0750 /etc/letsencrypt/live /etc/letsencrypt/archive /etc/letsencrypt/archive/*
chmod 0640 /etc/letsencrypt/archive/*/privkey*.pem
```

When a file can't be read after the drop, reload turns itself off and
`:on-error` gets one `:tls-reload-disabled` event naming the files (the
default hook prints `plumeria: tls-reload-disabled files ...`). Renewed
certificates then load on the next restart.

On Linux under systemd you can skip root entirely: run as the plumeria user
with `User=plumeria` and `AmbientCapabilities=CAP_NET_BIND_SERVICE`, which
allows binding 443 and 80, and leave `:run-as` out.

The test suite runs unprivileged, so it can't make the real switch.
`sudo env PATH="$PATH" jolt drop-check` does: it starts HTTPS and the redirect
with `:run-as` nobody and checks the ids, that `setuid(0)` fails, that both
listeners answer, and both reload cases. On Linux it also checks that every
thread of the process changed user, so run it on the host you deploy to.

Without `:run-as`, your handler code runs as root, and so does every library
it uses. Keep the handler small and careful then, and serve files only
through `wrap-static`, which refuses paths that leave its root.

## Keep a connection's I/O inside the handler

A handler that passes a stream's `write!` or a streamed `:body` to another
fiber can interleave writes or write after the connection has ended. Over
HTTPS each connection's OpenSSL calls take a lock, and a write after the end
answers `false`, so the worst case is a garbled or closed connection, the same
as over plain HTTP.

## Cost

Keep-alive over TLS (TLS 1.2, an ECDSA P-256 certificate) ran at 0.75-0.85 of
the plain rate with 10 clients and 0.56-0.76 with 100, over two runs. A new connection costs about
0.86 ms of server CPU, handshake and request together; see
[performance.md](performance.md).
