<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# ! Security Announcements !

## Security model

Pekko HTTP-based applications should not be exposed to the public internet directly.
We believe Pekko HTTP behaves pretty well under most known Denial of Service attacks, but if you want the best security, you should use an enterprise grade routing solution.
Even using a load balancing solution like an up-to-date version of [Apache HTTP Server](https://httpd.apache.org/) or [Nginx](https://nginx.org/) would be safer than exposing Pekko HTTP-based applications directly to the public internet.

Whatever terminates TLS for your application, whether that is the routing solution in front of it or Pekko HTTP itself,
you should strongly consider enabling a post-quantum hybrid key exchange based on ML-KEM
([FIPS 203](https://csrc.nist.gov/pubs/fips/203/final)), such as `X25519MLKEM768`, for TLS 1.3.
Traffic that is recorded today under a classical key exchange can be decrypted later, once a sufficiently capable quantum computer exists.
See @ref[Server HTTPS Support](server-side/server-https-support.md#post-quantum-key-exchange) for details.

## Receiving Security Advisories
The best way to receive any and all security announcements is to subscribe to the [Apache Announce Mailing List](https://lists.apache.org/list.html?announce@apache.org).

This mailing list has a reasonable level of traffic, and receives notifications only after security reports have been managed by the core Apache teams and fixes are publicly available.

This mailing list also has announcements of releases for Apache projects.

## Reporting Vulnerabilities

We strongly encourage people to report such problems privately to the Apache Security team at
`security@apache.org` first, before disclosing them in a public forum. Apache Pekko does not
operate a separate project security list.

Please follow the [guidelines](https://www.apache.org/security/) laid down by the Apache Security team.

Ideally, any issues affecting Apache Pekko and Akka should be reported to Apache team first. We will share the
report with the Lightbend Akka team.

## References

 * [Akka HTTP security fixes](https://doc.akka.io/docs/akka-http/10.2/security.html)
 * [Security Policy](https://github.com/apache/pekko-http/blob/main/SECURITY.md)
 * [Threat Model](https://github.com/apache/pekko-http/blob/main/THREAT_MODEL.md)
