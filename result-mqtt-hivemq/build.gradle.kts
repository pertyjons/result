plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

description = "MQTT adapter for hivemq"

dependencies {
    api(project(":result-mqtt"))
    api(libs.hivemq)
}
