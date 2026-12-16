dependencies {
    implementation(project(":user-service"))
    implementation(project(":data-sources-service"))
    implementation(project(":project-service"))
    implementation("org.radarbase:radar-jersey:0.12.0")
    // Authentication (Oathkeeper id_token) and authorization (Keto): gateway-auth, not radar-auth.
    implementation(project(":gateway-auth"))

    testImplementation("io.mockk:mockk:1.14.2")
    // TestJwks and the RADAR OPL (keto/radar.opl.ts)
    testImplementation(testFixtures(project(":gateway-auth")))
    testImplementation("org.testcontainers:testcontainers:1.21.4")
}

plugins {
    application
}

application {
    mainClass.set("org.radarbase.delegate.DelegateApplication")
}

tasks.jar {
    manifest {
        attributes(mapOf("Main-Class" to application.mainClass.get()))
    }
}

tasks.shadowJar {
    archiveBaseName.set("app")
    archiveVersion.set("")
    archiveClassifier.set("")
    mergeServiceFiles()
    manifest {
        attributes(mapOf("Main-Class" to application.mainClass.get()))
    }
}
