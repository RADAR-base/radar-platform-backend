plugins {
    // TestJwks and the RADAR OPL, shared with the services' tests.
    `java-test-fixtures`
}

// Library: verifies Oathkeeper's id_token and asks Keto. Must not depend on radar-auth.
configurations.all {
    // The root build adds radar-jersey (which brings radar-auth) to every module.
    exclude(group = "org.radarbase", module = "radar-jersey")
    exclude(group = "org.radarbase", module = "radar-auth")
}

dependencies {
    api("org.glassfish.jersey.core:jersey-server:3.1.5")
    implementation("com.auth0:java-jwt:4.5.0")
    implementation("com.auth0:jwks-rsa:0.22.1")

    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testFixturesImplementation("com.auth0:java-jwt:4.5.0")
}
