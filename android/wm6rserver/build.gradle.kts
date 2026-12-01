// Wangan Midnight Maximum Tune 6RR's network services (docs/wm6r/w5-server.md): ALL.Net's startup server, mucha's
// board authentication and the game's own server (protobuf over HTTPS), on top of android/arcadeserver. Plain
// Kotlin/JVM like arcadeserver: dev.wm6rport runs it in the app, and `./gradlew :wm6rserver:run` on a desktop JVM.
//
// Two inputs come from the build machine, not from the repository:
//  - the game's message definitions, extracted from the user's own wmn6r.exe (scripts/wm6r/extract-protos.py; the
//    game as scripts/wm6r/prepare-game.sh lays it out, or WM6R_EXE);
//  - the server's certificate (scripts/wm6r/make-pki.sh), made once per build machine.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    application
    id("com.google.protobuf") version "0.9.4"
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

application {
    mainClass.set("dev.wm6rport.server.MainKt")
}

val repoDir: File = rootProject.projectDir.parentFile
val protoDir = File(repoDir, "build/wm6r-proto")
val pkiDir = File(repoDir, "build/wm6r-pki")
val gameExe = File(System.getenv("WM6R_EXE") ?: File(repoDir, "work/wm6r/game/wmn6r.exe").path)

val extractProtos = tasks.register<Exec>("extractProtos") {
    inputs.file(gameExe)
    inputs.file(File(repoDir, "scripts/wm6r/extract-protos.py"))
    outputs.dir(protoDir)
    commandLine("python3", "-I", File(repoDir, "scripts/wm6r/extract-protos.py").path, gameExe.path, protoDir.path)
}

val makePki = tasks.register<Exec>("makePki") {
    outputs.dir(pkiDir)
    commandLine(File(repoDir, "scripts/wm6r/make-pki.sh").path, pkiDir.path)
}

// The certificate and key as resources wm6r-pki/ (Wm6rServer.pki; arcadeserver's segatools PKI is pki/).
val stagePki = tasks.register<Sync>("stagePki") {
    dependsOn(makePki)
    from(pkiDir) { include("server.crt", "server.key") }
    into(layout.buildDirectory.dir("pki-resources/wm6r-pki"))
}
sourceSets["main"].resources.srcDir(stagePki.map { it.destinationDir.parentFile })

sourceSets["main"].proto.srcDir(protoDir)

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:3.25.5"
    }
}

tasks.matching { it.name.startsWith("extract") && it.name.endsWith("Proto") || it.name.startsWith("generate") && it.name.endsWith("Proto") }
    .configureEach { dependsOn(extractProtos) }

dependencies {
    api(project(":arcadeserver"))
    api("com.google.protobuf:protobuf-java:3.25.5")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
