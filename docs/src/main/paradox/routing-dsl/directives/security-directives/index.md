<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# SecurityDirectives

@@toc { depth=1 }

@@@ index

* [authenticateBasic](authenticateBasic.md)
* [authenticateBasicAsync](authenticateBasicAsync.md)
* [authenticateBasicPF](authenticateBasicPF.md)
* [authenticateBasicPFAsync](authenticateBasicPFAsync.md)
* [authenticateOrRejectWithChallenge](authenticateOrRejectWithChallenge.md)
* [authenticateOAuth2](authenticateOAuth2.md)
* [authenticateOAuth2Async](authenticateOAuth2Async.md)
* [authenticateOAuth2PF](authenticateOAuth2PF.md)
* [authenticateOAuth2PFAsync](authenticateOAuth2PFAsync.md)
* [authenticateOrRejectWithChallenge](authenticateOrRejectWithChallenge.md)
* [authorize](authorize.md)
* [authorizeAsync](authorizeAsync.md)
* [extractCredentials](extractCredentials.md)

@@@

<a id="authentication-vs-authorization"></a>
## Authentication vs. Authorization

**Authentication** is the process of establishing a known identity for the user, whereby 'identity' is defined in the
context of the application. This may be done with a username/password combination, a cookie, a pre-defined IP or some
other mechanism. After authentication the system believes that it knows who the user is.

**Authorization** is the process of determining, whether a given user is allowed access to a given resource or not. In
most cases, in order to be able to authorize a user (i.e. allow access to some part of the system) the users identity
must already have been established, i.e. he/she must have been authenticated. Without prior authentication the
authorization would have to be very crude, e.g. "allow access for *all* users" or "allow access for *noone*". Only after
authentication will it be possible to, e.g., "allow access to the statistics resource for *admins*, but not for regular
*members*".

Authentication and authorization may happen at the same time, e.g. when everyone who can properly be authenticated is
also allowed access (which is often a very simple and somewhat implicit authorization logic). In other cases the
system might have one mechanism for authentication (e.g. establishing user identity via an LDAP lookup) and another one
for authorization (e.g. a database lookup for retrieving user access rights).

## Authentication and Authorization in HTTP

HTTP provides a general framework for access control and authentication, via an extensible set of challenge-response
authentication schemes, which can be used by a server to challenge a client request and by a client to provide
authentication information. The general mechanism is defined in [RFC 9110, Section 11](https://www.rfc-editor.org/rfc/rfc9110.html#section-11).

The "HTTP Authentication Scheme Registry" defines the namespace for the authentication schemes in challenges and
credentials. You can see the currently registered schemes at [IANA HTTP Authentication Scheme Registry](https://www.iana.org/assignments/http-authschemes/http-authschemes.xhtml).

At this point, Apache Pekko HTTP only implements the "'Basic' HTTP Authentication Scheme" whose most current specification can be
found here: <https://datatracker.ietf.org/doc/rfc7617/>.

## Missing and rejected credentials

When authentication fails, the `authenticateBasic` and `authenticateOAuth2` directives reject the request with an
@apidoc[AuthenticationFailedRejection]. Its cause is `CredentialsMissing` if the request has no credentials for the
directive: it has no `Authorization` header, or it has credentials of another scheme, for example a `Bearer` token
sent to `authenticateBasic`. The cause is `CredentialsRejected` for a wrong password or token, and also for an
`Authorization` header that names the scheme of the directive without credentials it can use, such as
`Authorization: Basic` without a value, or that does not start with a scheme name. A header with a single word, such
as `Authorization: abc123`, names a scheme, so it counts as credentials of another scheme.

The optional variants (@scala[`.optional` and `.withAnonymousUser` of an `AuthenticationDirective`]@java[`authenticateBasicOptional`, `authenticateOAuth2Optional` and their `Async` forms])
pass a request on without a user when the cause is `CredentialsMissing`. When it is `CredentialsRejected`, they
reject the request, which the default rejection handler answers with `401 Unauthorized` and the challenge.

The authenticator function itself is not told about a header without usable credentials: it is called as for a
request without an `Authorization` header (@scala[`Credentials.Missing`]@java[an empty `Optional`]). An
authenticator that accepts that case therefore still accepts such a request.

## Low-level OAuth2 "Bearer Token" directives

The OAuth2 directives currently provided in Apache Pekko HTTP are not a full OAuth2 protocol implementation,
they are only a means of extracting the so called `Bearer Token` from the @apidoc[Authorization] HTTP Header,
as defined in [RFC 6750](https://tools.ietf.org/html/rfc6750), and allow users to validate and complete the protocol.

<a id="credentials-and-timing-attacks"></a>
## Credentials and password timing attacks

When transforming request `Credentials` into an application specific user identifier the naive solution for
checking the secret (password) would be a regular string comparison, but doing this would open up the application to
timing attacks. See for example [Timing Attacks Explained](https://web.archive.org/web/20230902003704/https://emerose.com/timing-attacks-explained) for an explanation of the problem.

To protect users of the library from that mistake the secret is not available through the API, instead the method
`Credentials.Provided.verify(String)` should be used. It does a constant time comparison rather than returning early
upon finding the first non-equal character.
