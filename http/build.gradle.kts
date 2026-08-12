plugins {
    id("java")
    id("com.gradleup.shadow")
}

description = "OpenTelemetry Examples for HTTP"
val moduleName by extra { "io.opentelemetry.examples.http" }

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

// Configure shadow plugin to merge all dependencies into a single jar
// The shadowJar task produces an uber jar with all dependencies included
tasks.shadowJar {
    archiveBaseName.set("opentelemetry-examples-http")
    archiveVersion.set("0.1.0-SNAPSHOT")
}

dependencies {
    implementation("io.opentelemetry:opentelemetry-api")
    implementation("io.opentelemetry:opentelemetry-sdk")
    implementation("io.opentelemetry:opentelemetry-exporter-logging")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")

    //alpha modules
    implementation("io.opentelemetry.semconv:opentelemetry-semconv")
    implementation("io.opentelemetry:opentelemetry-sdk-extension-autoconfigure")
    implementation("io.opentelemetry:opentelemetry-api-incubator")

    // JSON parsing for GoodMem API responses
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.3")
}

abstract class PrintClasspathTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val classpath: ConfigurableFileCollection

    @TaskAction
    fun run() { println(classpath.asPath) }
}

tasks.register<PrintClasspathTask>("printRuntimeClasspath") {
    classpath.from(sourceSets["main"].runtimeClasspath)
}
