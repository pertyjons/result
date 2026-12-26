plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

description = "MQTT adapter for paho-v5"

dependencies {
    api(project(":result-mqtt"))
    api(libs.paho5)
}
