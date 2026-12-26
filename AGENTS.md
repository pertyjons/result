# Dependency boundaries

Keep the core `result` artifact independent of every other module in this repository.
Its only external API or runtime dependency is JSpecify for nullness annotations.
Test-only dependencies such as `result-assertj` must stay out of published metadata.

Put integrations and their third-party dependencies in separate artifacts. Integration
modules may depend on `result` directly or through shared modules such as `result-codec`.
Consumers of `result` alone must never pull in codecs, HTTP, MQTT or other integrations.

When changing dependencies or publication conventions, check the generated Maven POM
and Gradle module metadata for `result` to verify these boundaries.
