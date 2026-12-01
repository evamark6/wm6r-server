// The network services every SEGA game of these apps needs (ALL.Net startup, billing, AimeDB) and the socket plumbing
// of a game's server. Plain Kotlin/JVM: the apps' servers (android/id0server, android/idacserver) build on it, and a
// server also runs on a desktop JVM for bring-up and tests.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// segatools' dummy PKI (public domain) as resources pki/: the billing server's TLS certificate and key, the CA
// certificate, the billing signing key (ServerSockets.segatoolsPki).
val stagePki = tasks.register<Sync>("stagePki") {
    from(rootProject.file("../third_party/segatools/pki")) {
        include("server.pem", "server.key", "ca.pem", "billing.key")
    }
    into(layout.buildDirectory.dir("pki-resources/pki"))
}
sourceSets["main"].resources.srcDir(stagePki.map { it.destinationDir.parentFile })

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
