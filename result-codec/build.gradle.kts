plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

description = "Shared JSON codec API, typed conversion errors and generic type references."

dependencies {
    api(project(":result"))
    testImplementation(project(":result-assertj"))
}
