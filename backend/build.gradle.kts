plugins {
    java
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.zenith"
version = "0.1.0"

java {
    // shortcut: compiles with the locally installed JDK 25 targeting Java 21; switch to of(21) once a JDK 21 is installed.
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

tasks.withType<JavaCompile> { options.release = 21 }

repositories { mavenCentral() }

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.jsoup:jsoup:1.21.2") // HTML → plain text for research documents (Phase 3, decision R2)
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Load Mockito as a JVM agent: JDK 21+ warns on (and future JDKs block) self-attaching agents.
val mockitoAgent = configurations.create("mockitoAgent")
dependencies { mockitoAgent("org.mockito:mockito-core") { isTransitive = false } }

tasks.test {
    useJUnitPlatform()
    // -Xshare:off: class-data sharing is disabled by the agent anyway; this just silences the JVM's notice.
    jvmArgs("-javaagent:${mockitoAgent.asPath}", "-Xshare:off")
    // Runs in its own JVM below (it needs a JVM that has not resolved the test host yet).
    filter { excludeTestsMatching("*FeedFetcherSecurityTest.f10ControlWithoutAPinTheValidatedServerIsNotReached") }
}

// Feed address-pinning negative control: without a pin the JVM resolver answers for "localhost". Part of `check`, so `gradlew build` runs it.
val pinControl = tasks.register<Test>("pinControl") {
    group = "verification"
    description = "Runs the feed pin-control test alone in a fresh JVM."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform()
    jvmArgs("-javaagent:${mockitoAgent.asPath}", "-Xshare:off")
    systemProperty("feed.pin.control", "true")
    filter { includeTestsMatching("*FeedFetcherSecurityTest.f10ControlWithoutAPinTheValidatedServerIsNotReached") }
    shouldRunAfter(tasks.test)
}
tasks.check { dependsOn(pinControl) }

// M3.3b: local extraction benchmark (test classpath only; never part of the application jar).
// ./gradlew benchmark --args="run --dataset synthetic"   (see ExtractionBenchmark for the other commands)
tasks.register<JavaExec>("benchmark") {
    group = "verification"
    description = "Runs the local LLM extraction benchmark; outputs go to ../local-eval (git-ignored)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "com.zenith.research.extraction.ExtractionBenchmark"
    workingDir = rootDir.parentFile
}
