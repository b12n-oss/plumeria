# Limits, timeouts and stopping

Every option here goes in the map that `run-server` and `http-listen` take.

| option | default | |
|---|---|---|
| `:host` | `"127.0.0.1"` | `"0.0.0.0"` serves other machines |
| `:max-head` | 64 KiB | request line and headers; over it is `431` |
| `:max-body` | 10 MiB | a buffered request body; over it is `413` |
| `:idle-ms` | 15000 | wait for a request's first byte; running out closes silently |
| `:request-ms` | 30000 | from the first byte to the end of head and body; running out is `408` |
| `:max-requests` | 1000 | requests per kept-alive connection (nginx's `keepalive_requests`) |
| `:write-ms` | 30000 | each 64 KB slice of a write must finish within this |
| `:max-connections` | 1024 | past it a new connection gets `503` and is closed |
| `:drain-ms` | 10000 | how long the stop fn lets in-flight requests finish |

## Two clocks per request

Waiting for a request's first byte is bounded by `:idle-ms`, and running out
closes the connection without a response, since no request was made. From
the first byte, the rest of the head and the whole body must arrive within
`:request-ms`, or the client gets `408`. These are deadlines, not per-read
timeouts, so a client that drips one byte at a time can't hold a connection
open. Bytes of a pipelined request already in the buffer start the second
clock at once.

The response that reaches `:max-requests` carries `Connection: close`.
Keep-alive otherwise follows HTTP/1.1: a connection persists unless the
request sends `Connection: close`, and an HTTP/1.0 request must send
`Connection: keep-alive` to persist. `Connection` is read as a token list,
so `close, TE` closes.

## Writes

A write to a client that stopped reading gives up after `:write-ms` without
progress and closes the connection. The clock is per 64 KB slice, so a slow
but healthy client fetching a large body isn't cut off: `:write-ms` bounds
progress, not length.

## Request framing

Framing is strict, against request smuggling (RFC 9112):

- The request line must be exactly `METHOD SP target SP HTTP/d.d` with a
  token method, or it's `400`. A well-formed but unsupported version such as
  `HTTP/9.9` gets `505`.
- A header line with no colon (an obs-fold continuation included), a field
  name that isn't a token or is empty, or whitespace before the colon is
  `400`.
- A bare CR or LF anywhere in the head is `400`, and so is a head ended by
  bare LFs with no CRLFCRLF.
- An invalid or duplicate `Content-Length` is `400`. `Transfer-Encoding` rules
  are in [requests-and-responses.md](requests-and-responses.md#request-bodies).
- Header values are trimmed of spaces and tabs only.

The connection closes after any of these rejections.

## Stopping

`(http/stop-server handle)`, or the fn `http-listen` returns, drains: it
closes the listening socket and every idle keep-alive connection, lets
in-flight requests finish with `Connection: close` for up to `:drain-ms` (or
pass a number to the stop fn), then closes the rest. It answers `true` when
everything finished in time.

When a process runs out of file descriptors, the accept loop backs off and
keeps accepting once fds are free again. `:on-error` sees `:accept-failed`.
