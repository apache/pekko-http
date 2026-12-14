<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Configuration

HTTP client settings are split into different sections  
 
 * `pekko.http.client`: basic client settings
 * `pekko.http.host-connection-pool`: pool settings
 
## Basic Client Settings

These settings influence the basic library behavior for each HTTP connection. When changed in the application's
`application.conf` they globally affect the default client behavior.

Basic client settings can be overridden in multiple ways:

 * by passing custom @apidoc[ClientConnectionSettings] instances to APIs in @apidoc[Http$]
 * by overriding settings in `pekko.http.host-connection-pool.client`, these overrides will take effect whenever a pool is used
   like with `Http().singleRequest`
 * by putting custom @apidoc[ClientConnectionSettings] into @apidoc[ConnectionPoolSettings] and passing those to APIs in `Http`
 * by using [per-host overrides](#per-host-overrides)

@@snip [reference.conf](/http-core/src/main/resources/reference.conf) { #client-settings }

## Pool Settings

Pool settings influence the behavior of client connection pools as used with APIs like `Http.singleRequest`
(see @ref[request-level](request-level.md) and @ref[host-level](host-level.md)).

This includes the amount of total concurrent connections a pool should open to a target host and other settings.
These settings include a (by default empty) section `client` that can be used to override basic client settings
when used in the context of a pool.

Pool settings can be overridden on a [per-target-host](#per-host-overrides) basis.

@@snip [reference.conf](/http-core/src/main/resources/reference.conf) { #pool-settings }

### Retrying Streaming Requests

On a retry, the pool can materialize an eligible streaming request's original `Source` again. It does not buffer the
body for replay. Keep automatic retries enabled only if the source can safely produce the same bytes on each
materialization. For a one-shot source, set `pekko.http.host-connection-pool.max-retries = 0` or pass
@apidoc[ConnectionPoolSettings] with `withMaxRetries(0)` to a pool API or `Http.singleRequest`.

Not receiving a response does not prove that the original request was never applied. The pool does not automatically
retry non-idempotent methods such as `POST` or retry a request because its already returned final response's entity
fails. Connection backoff delays new connection attempts, not reuse of an existing connection.

## Per Host Overrides

Settings can be overridden on a per-host basis by creating a list of `host-patterns` together with overridden settings
in the `pekko.http.host-connection-pool.per-host-override` setting.

Note that only the first matching entry is selected and used even if multiple entries would match.

@@snip [reference.conf](/http-core/src/main/resources/reference.conf) { #per-host-overrides }

## Precedence of settings

When using pool APIs, settings take precedence like this (highest precedence first):

 * client settings in first `per-host-override` entry whose `host-pattern` matches the given target host
 * settings in `pekko.http.host-connection-pool.client`
 * settings in `pekko.http.client`
