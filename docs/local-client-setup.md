---
summary: "Optional native client setup for local playtesting."
read_when:
  - "running end-to-end local client playtests"
  - "configuring the local client to connect to leyline"
  - "setting up localhost TLS for client-compatible runs"
---
# Optional native client setup

For scripted playtesting, start with the [headless example](../README.md#-play-out-a-turn).
The steps below connect a separately installed client to a local Leyline server.

Review the [legal notice](../LEGAL.md) and the client's terms before changing
its configuration. Only proceed if you have permission to use the client this way.

## Requirements

- Compatible client installed separately
- Trusted localhost TLS cert
- Leyline started with the matching cert/key

## Steps

1. Save the original connection settings.

   Close the client and back up its `StreamingAssets/services.conf` outside
   the installation directory before replacing it.

   Install `app/main/resources/services.conf` as the client `StreamingAssets/services.conf`.

2. Create and trust a localhost TLS cert.

   Provide your own trusted cert/key for `localhost`. By default, Leyline reads
   `server-chain.pem` and `server.key` from
   `~/Library/Application Support/dev.leyline/tls/`. Set `LEYLINE_CERTS` to use
   another directory.

3. Start Leyline.

   Run `just serve` from the repository root after `just bootstrap`.
   Once the server is ready, open the client.

   Pass `--cert` / `--key` or set `LEYLINE_CERT_PATH` / `LEYLINE_KEY_PATH` to
   override the default pair.

4. Restore the original settings.

   Close the client, stop Leyline and restore the original file before
   reconnecting to the normal service.

## Diagnostics

Scripted local acceptance can inspect `GET :8090/api/response-acceptance`.
The read-only diagnostic returns the offered prompt identity, recent accepted
response identities, and the server's build revisions. Handled defaults do not
count as accepted responses. A client cancellation during targeting has a
separate `targetingCancellation` receipt for the connected seat. Compare its
ordinal before and after the action and match the original prompt's `msgId`
and `gameStateId`. A timeout leaves this receipt unchanged. Check the expected
state transition separately.
Build source digests are unavailable when the build has untracked files.
