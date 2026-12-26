plugins { application }

java.toolchain.languageVersion = JavaLanguageVersion.of(25)

dependencies {
    implementation("io.github.pertyjons:result-codec-jackson")
    implementation("io.github.pertyjons:result-mqtt-hivemq")
    implementation("io.github.pertyjons:result-mqtt-paho-v3")
    implementation("io.github.pertyjons:result-mqtt-paho-v5")
}

application { mainClass = "MqttProbe" }
