import org.gradle.api.tasks.SourceSetContainer
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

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

    // The source gates scan the module's own working directory, so the rules
    // live once in test-shared and compile into every module's tests.
    configure<SourceSetContainer> {
        named("test") { java.srcDir(rootProject.file("test-shared/java")) }
    }

    dependencies {
        val jacksonVersion = "2.20.0"
        "implementation"("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
        "implementation"("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:$jacksonVersion")
        "implementation"("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:$jacksonVersion")
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.13.4")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    // Wiring classes are exercised by make smoke-lite, not unit tests. JaCoCo
    // BUNDLE-rule excludes match the bundle name, not class names, so the
    // exclusion is a classDirectories filter — applied to report and gate
    // alike so their numbers always agree.
    val wiringClasses = listOf("llm/gateway/Main.class", "llm/gateway/HttpGatewayServer*.class")

    tasks.withType<JacocoReport>().configureEach {
        classDirectories.setFrom(files(classDirectories.files.map {
            fileTree(it) { exclude(wiringClasses) }
        }))
    }
    tasks.withType<JacocoCoverageVerification>().configureEach {
        classDirectories.setFrom(files(classDirectories.files.map {
            fileTree(it) { exclude(wiringClasses) }
        }))
        violationRules {
            rule {
                limit { minimum = "0.80".toBigDecimal() }
            }
        }
    }
    tasks.check { dependsOn(tasks.named("jacocoTestCoverageVerification")) }
}
