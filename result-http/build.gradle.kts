plugins {
    `java-library`
    alias(libs.plugins.maven.publish)
}

description = "A fluent, Result-returning adapter over the JDK java.net.http.HttpClient."

dependencies {
    api(project(":result-codec"))
    api(project(":result"))

    testImplementation(project(":result-assertj"))
}
