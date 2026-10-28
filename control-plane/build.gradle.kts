plugins { application }

application {
    mainClass = "llm.control.AdminMain"
    applicationName = "llm-admin"
}

// Second executable (bin/llm) — Gradle's documented multi-executable recipe:
// an extra CreateStartScripts writing into the same scripts dir installDist copies.
val cliStartScripts = tasks.register<CreateStartScripts>("cliStartScripts") {
    mainClass = "llm.control.LlmCli"
    applicationName = "llm"
    classpath = sourceSets.main.get().runtimeClasspath
    outputDir = tasks.named<CreateStartScripts>("startScripts").get().outputDir
}

tasks.named("installDist") { dependsOn(cliStartScripts) }

dependencies {
    implementation(project(":common"))
    implementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}
