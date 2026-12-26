import java.time.Duration

plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

description = "Transport-independent MQTT messaging with typed results."

dependencies {
    api(project(":result"))
    api(project(":result-codec"))
}

// CI supplies a loopback broker. Keep all native clients and Jackson off the library classpath.
val brokerTest = sourceSets.create("brokerTest") {
    java.srcDir(rootProject.file("experiments/mqtt/src/main/java"))
}
dependencies {
    listOf("result-mqtt-hivemq", "result-mqtt-paho-v3", "result-mqtt-paho-v5", "result-codec-jackson")
        .forEach { add(brokerTest.implementationConfigurationName, project(":$it")) }
}
val mqttBrokerTest = tasks.register<JavaExec>("mqttBrokerTest") {
    classpath = brokerTest.runtimeClasspath
    mainClass.set("MqttProbe")
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    timeout.set(Duration.ofMinutes(2))
}
if (providers.gradleProperty("mqttBroker").isPresent) {
    tasks.check { dependsOn(mqttBrokerTest) }
}
