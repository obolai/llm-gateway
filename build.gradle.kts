import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification

plugins { base }

// java/jacoco are applied dynamically below, so Kotlin DSL typed accessors
// (java {}, tasks.jacocoTestCoverageVerification) are not generated — use
// configure<T>() / tasks.named<T>() lookups instead.
subprojects {
    apply(plugin = "java")
    apply(plugin = "jacoco")

    group = "dev.llm"
    version = "0.1.0"

    repositories { mavenCentral() }

    configure<JavaPluginExtension> { toolchain { languageVersion = JavaLanguageVersion.of(26) } }
    tasks.withType<JavaCompile>().configureEach { options.release = 25 }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }

    dependencies {
        val jacksonVersion = "2.20.0"
        "implementation"("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
        "implementation"("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:$jacksonVersion")
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
        violationRules {
            rule {
                limit { minimum = "0.80".toBigDecimal() }
                // Wiring classes are exercised by make smoke-lite, not unit tests
                excludes = listOf("llm.gateway.Main", "llm.gateway.HttpGatewayServer")
            }
        }
    }
    tasks.check { dependsOn(tasks.named("jacocoTestCoverageVerification")) }
}
