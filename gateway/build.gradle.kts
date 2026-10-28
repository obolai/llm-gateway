plugins { application }

application {
    mainClass = "llm.gateway.Main"
    applicationName = "gateway"
}

dependencies {
    // Usage-event contract shared with the control-plane (messages on stdout now, ledger in phase 6).
    implementation(project(":common"))
    implementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}
