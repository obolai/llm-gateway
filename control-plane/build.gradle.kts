plugins { application }

application {
    mainClass = "llm.control.AdminMain"
    applicationName = "llm-admin"
}

// Second executable (bin/llm) — Gradle's documented multi-executable recipe:
// an extra CreateStartScripts writing into the same scripts dir installDist copies.
// CreateStartScripts maps each classpath entry to lib/<fileName>, so it needs
// the jars installDist copies (jar output + runtime configuration), not the
// source-set runtimeClasspath — that embeds the classes dirs as lib/main and
// the generated script cannot load its main class.
val cliStartScripts = tasks.register<CreateStartScripts>("cliStartScripts") {
    mainClass = "llm.control.LlmCli"
    applicationName = "llm"
    classpath = tasks.named<Jar>("jar").get().outputs.files + configurations.runtimeClasspath.get()
    outputDir = tasks.named<CreateStartScripts>("startScripts").get().outputDir
}

tasks.named("installDist") { dependsOn(cliStartScripts) }

dependencies {
    implementation(project(":common"))
    // The leveled JSON-lines logger every service log line goes through.
    implementation(project(":logging"))
    implementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}
