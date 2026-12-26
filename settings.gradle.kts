plugins {
    // Apply the foojay-resolver plugin to allow automatic download of JDKs
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "result"

include("result")
include("result-assertj")
include("result-http")
include("result-codec")
include("result-codec-jackson")
include("result-mqtt")
include("result-mqtt-hivemq")
include("result-mqtt-paho-v3")
include("result-mqtt-paho-v5")
