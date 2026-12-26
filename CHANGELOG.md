# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.3.0] - 2026-12-26

### Added

- MQTT publishing with text and binary payloads, typed receipts and errors, deadlines and
  observations. Choose `result-mqtt-hivemq`, `result-mqtt-paho-v3` or `result-mqtt-paho-v5`.
  Subscriptions support bounded ordered delivery, cancellation and explicit unsubscribe.
  JSON uses the shared codec. MQTT 5 clients support correlated requests and responses.
  Request observations cover the full exchange, including the reply. Decode failures retain
  validated MQTT metadata for error handling. A matching reply can complete a request before
  the publish acknowledgement. Use a fresh HiveMQ client and bridge on reconnect.
  See [MQTT publishing](README.md#mqtt-publishing) for QoS 2 limits.

### Breaking changes

- Moved `JsonCodec`, `CodecError` and `TypeRef` to `io.github.pertyjons.result.codec` in
  `result-codec`. Recompile consumers and update custom provider descriptors to
  `META-INF/services/io.github.pertyjons.result.codec.JsonCodec`.
- Replaced `result-http-jackson` with `result-codec-jackson`. Import
  `io.github.pertyjons.result.codec.jackson.JacksonCodec` and update JPMS requirements.
  Add `result-http` explicitly for HTTP use. Jackson no longer pulls it in.

## [0.2.0] - 2026-12-26

### Added

- `ResultHttpClient.allowCrossOrigin()` permits absolute requests to other origins.

### Changed

- Clients with a base URL reject other origins by default. Use `allowCrossOrigin()` only for
  trusted targets. All headers still apply and the JDK client controls redirects.
- HTTP URL validation rejects malformed targets early and omits raw URLs from errors.
  Base URLs require HTTP or HTTPS, a host and a valid port if specified.
  Prefix scheme-like relative paths with a slash, for example `/users:batch` instead of `users:batch`.
- Release validation checks the tag against every effective Gradle project and publication version.

### Fixed

- Close undelivered HTTP bodies after external future completion and interruption races.
- Reject missing Result inputs in `map2All` and `map3All` and a null callable in `ofCallable`
  and `JsonCodec.attempt`.
- Preserve path and query data when appending parameters.
- Keep AssertJ failure messages lazy through transformations and extractions.
- Correct the `fold` and `HttpError` Javadoc examples and compile them with the tests.

## [0.1.0] - 2026-09-21

First public release, published to Maven Central under the group `io.github.pertyjons`:

- `result`: the sealed `Result<T, E>` type and `AsyncResult<T, E>`.
- `result-assertj`: AssertJ assertions for `Result`.
- `result-http`: a fluent, `Result`-returning adapter over `java.net.http.HttpClient`.
- `result-http-jackson`: a Jackson 3 `JsonCodec` for `result-http`.

The API is not yet stable and may change in any 0.x release.

[Unreleased]: https://github.com/pertyjons/result/compare/v0.3.0...HEAD
[0.3.0]: https://github.com/pertyjons/result/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/pertyjons/result/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/pertyjons/result/releases/tag/v0.1.0
