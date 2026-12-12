plugins { application }

application {
    mainClass = "llm.gateway.Main"
    applicationName = "gateway"
}

dependencies {
    // Usage-event contract shared with the control-plane (messages on stdout now, ledger in phase 6).
    implementation(project(":common"))
    // The leveled JSON-lines logger every service log line goes through.
    implementation(project(":logging"))
    implementation("org.postgresql:postgresql:42.7.7")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
}

tasks.test {
    // The default 512m worker heap OOM-kills the grown suite under JaCoCo
    // (worker death surfaces as a task-level EOFException).
    maxHeapSize = "1g"
}

