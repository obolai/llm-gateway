plugins { application }

application {
    mainClass = "llm.gateway.Main"
    applicationName = "gateway"
}

dependencies {
    // Usage-event contract shared with the control-plane (messages on stdout now, ledger in phase 6).
    implementation(project(":common"))
}
