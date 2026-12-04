import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20"
}

group = "com.jethuit.spw"
val builder = layout.projectDirectory.file("tools/build_plugin.py")
version = providers.fileContents(builder).asText.map { source ->
    source.lineSequence().single { it.startsWith("PLUGIN_VERSION = ") }.split("'")[1]
}.get()

val kotlinStdlib = file("build/tools/kotlin/kotlinc/lib/kotlin-stdlib.jar")
val sqliteJdbc = file("build/tools/sqlite-jdbc.jar")
val saltUi = fileTree("build/tools/saltui") { include("*.jar") }
val runtimeHost = file("build/tools/spw-host.jar")
val runtimeIndex = file("build/tools/spw-compose-compile-index.jar")
val legacyHost = file("build/tools/spw-host-1.19.0.jar")
val compileHost = if (legacyHost.isFile) legacyHost else runtimeHost
val compileIndex = if (legacyHost.isFile) file("build/tools/spw-legacy-compose-compile-index.jar") else runtimeIndex
val spwDir = providers.gradleProperty("spwDir")
    .orElse("E:/SteamLibrary/steamapps/common/Salt Player for Windows")
val python = providers.gradleProperty("pythonExecutable")
    .map { listOf(it) }
    .orElse(listOf("py", "-3.12"))

val prepareSpwHost by tasks.registering(Exec::class) {
    group = "build setup"
    description = "Prepare the local SPW Kotlin compile indexes and runtime archive."
    inputs.files(builder, "tools/RestoreComposeIndex.java", legacyHost, spwDir.map { file("$it/app/ffmpeg-x64.dll") })
    inputs.dir("build/tools/kotlin/kotlinc/lib")
    inputs.property("spwDir", spwDir)
    outputs.files(runtimeHost, runtimeIndex, compileIndex)
    doFirst {
        commandLine(python.get() + listOf(builder.asFile.absolutePath, "--prepare-gradle-host", "--spw-dir", spwDir.get()))
    }
}

kotlin {
    jvmToolchain(25)
    compilerOptions.jvmTarget.set(JvmTarget.JVM_25)
    sourceSets {
        named("main") {
            kotlin.srcDir("plugin/src/main/kotlin")
        }
        named("test") {
            kotlin.srcDir("tests")
            kotlin.include("Phase1StorageRegressionTest.kt", "UndoImportRegressionTest.kt",
                "AudioFingerprintTest.kt", "FingerprintBridgeRegressionTest.kt", "HostDiscoveryRegressionTest.kt")
        }
    }
}

sourceSets {
    main { resources.setSrcDirs(listOf("plugin/src/main/resources")) }
    test { java.setSrcDirs(listOf("tests/junit")) }
}

dependencies {
    // SPW ships a fat runtime archive. Resolve stdlib and the bundled Salt UI before it at compile time.
    compileOnly(files(kotlinStdlib, sqliteJdbc, saltUi, compileIndex, compileHost))
    testImplementation(files(kotlinStdlib, sqliteJdbc, saltUi, runtimeIndex, runtimeHost))
    testImplementation(platform("org.junit:junit-bom:5.12.2"))
    testImplementation("org.junit.jupiter:junit-jupiter-api")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.named("compileKotlin") { dependsOn(prepareSpwHost) }
tasks.named("compileTestKotlin") { dependsOn(prepareSpwHost) }

tasks.test {
    useJUnitPlatform()
    systemProperty("user.timezone", "UTC")
    val isolated = layout.buildDirectory.dir("tests/gradle-state").get().asFile
    environment("APPDATA", isolated.resolve("appdata"))
    environment("LOCALAPPDATA", isolated.resolve("localappdata"))
}

val spmodFile = layout.buildDirectory.file("libs/SPW-Stats-v$version.spmod")
val spmod by tasks.registering(Exec::class) {
    group = "build"
    description = "Package the plugin using the release manifest and immutable .spmod naming rules."
    dependsOn(tasks.classes)
    doFirst {
        val classes = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin").get()
            .destinationDirectory.get().asFile
        commandLine(python.get() + listOf(builder.asFile.absolutePath, "--precompiled-classes", classes.absolutePath))
    }
}

tasks.register<Exec>("hostArchiveContracts") {
    group = "verification"
    description = "Run the read-only host contracts for an existing package and local SPW archives."
    mustRunAfter(spmod)
    val archive = providers.gradleProperty("spmodPackage").orElse(spmodFile.map { it.asFile.absolutePath })
    doFirst {
        commandLine(python.get() + listOf("tests/check-packaged-page.py", archive.get(),
            "--matrix", "--spw-dir", spwDir.get()))
    }
}
