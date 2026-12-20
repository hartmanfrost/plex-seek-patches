import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.JdkClassFileProvider
import com.android.tools.r8.OutputMode
import com.android.tools.r8.utils.ArchiveResourceProvider
import ru.vyarus.gradle.plugin.animalsniffer.AnimalSniffer

plugins {
    // Fails the build if the patches file uses JDK APIs that do not exist on Android.
    alias(libs.plugins.animalsniffer)
}

group = "app.plexseek"

patches {
    about {
        name = "Plex Seek Patches"
        description = "Faster seeking for Plex on Android TV"
        source = "git@github.com:hartmanfrost/plex-seek-patches.git"
        author = "hartmanfrost"
        contact = "https://github.com/hartmanfrost/plex-seek-patches/issues"
        website = "https://github.com/hartmanfrost/plex-seek-patches"
        license = "GPLv3"
    }
}

// Separate configuration so gson is available at runtime for the
// generatePatchesList task but never bundled into the APK.
val patchListGeneratorClasspath = configurations.create("patchListGeneratorClasspath")

// Android API stubs the extension is compiled against. Only on the extension's compile classpath
// and given to D8 as a library: never dexed, never in the patches file.
val extensionCompileOnly = configurations.create("extensionCompileOnly") {
    isTransitive = false
}

dependencies {
    compileOnly(libs.gson)
    patchListGeneratorClasspath(libs.gson)
    extensionCompileOnly(libs.android.stubs)

    // Android API level 26 is the minimum API the patches are compiled for (see buildAndroid).
    signature(libs.android.api.signature) { artifact { type = "signature" } }
}

animalsniffer {
    // Checking only the compiled sources would miss bundled dependencies,
    // so the whole patches file is checked by checkAndroidApi below.
    sourceSets = emptyList()
}

// The extension is plain Java, compiled with javac against the Android API stubs and turned into
// dex with D8 here, without the Android SDK. Morphe loads `.mpe` files as dex.
val extensionClasses = layout.buildDirectory.dir("extension/classes")
val extensionResources = layout.buildDirectory.dir("extension/resources")

val compileExtension = tasks.register<JavaCompile>("compileExtension") {
    source = fileTree(rootProject.projectDir.resolve("extension/src")) { include("**/*.java") }
    classpath = extensionCompileOnly
    destinationDirectory.set(extensionClasses)
    options.release.set(8)
    options.encoding = "UTF-8"
}

val dexExtension = tasks.register("dexExtension") {
    dependsOn(compileExtension)
    inputs.dir(extensionClasses)
    inputs.files(extensionCompileOnly)
    outputs.dir(extensionResources)

    doLast {
        val outputDir = extensionResources.get().asFile.resolve("extensions")
        outputDir.deleteRecursively()
        outputDir.mkdirs()
        val dexDir = temporaryDir.also { it.deleteRecursively(); it.mkdirs() }

        // The Android classes the extension uses come from the app at run time. The stubs have no
        // java.*, so the JDK is a library too, only for D8 to see whole class hierarchies.
        val jdk = JdkClassFileProvider.fromSystemJdk()
        try {
            D8.run(
                D8Command.builder()
                    .addProgramFiles(
                        extensionClasses.get().asFile.walkTopDown()
                            .filter { it.extension == "class" }.map { it.toPath() }.toList()
                    )
                    .addLibraryFiles(extensionCompileOnly.files.map { it.toPath() })
                    .addLibraryResourceProvider(jdk)
                    // Keep the opt*() placeholders as separate methods for the patch to replace.
                    .setMode(CompilationMode.DEBUG)
                    .setMinApiLevel(24)
                    .setOutput(dexDir.toPath(), OutputMode.DexIndexed)
                    .build()
            )
        } finally {
            (jdk as? java.io.Closeable)?.close()
        }
        dexDir.resolve("classes.dex").copyTo(outputDir.resolve("plexseek.mpe"), overwrite = true)
    }
}

// Tests of the extension on the JVM. The URL rewrite (AudioCodecRewriter) is compiled once more on
// its own without any Android classes, which proves it needs none. The tests run against the
// extension's classes with the Android stubs on the classpath: they only load Android types and
// never call into them, as the stubs throw.
val extensionCoreClasses = layout.buildDirectory.dir("extension/core-classes")
val extensionTestClasses = layout.buildDirectory.dir("extension/test-classes")
val extensionTestResources = rootProject.projectDir.resolve("extension/test/resources")

val compileExtensionCore = tasks.register<JavaCompile>("compileExtensionCore") {
    source = fileTree(rootProject.projectDir.resolve("extension/src")) {
        include("app/plexseek/extension/AudioCodecRewriter.java")
    }
    classpath = files()
    destinationDirectory.set(extensionCoreClasses)
    options.release.set(8)
    options.encoding = "UTF-8"
}

val compileExtensionTests = tasks.register<JavaCompile>("compileExtensionTests") {
    dependsOn(compileExtensionCore)
    source = fileTree(rootProject.projectDir.resolve("extension/test")) { include("**/*.java") }
    classpath = files(compileExtension) + extensionCompileOnly
    destinationDirectory.set(extensionTestClasses)
    options.release.set(8)
    options.encoding = "UTF-8"
}

// Checks the syntax of the settings row script with `node --check` when node is installed (it is
// in CI). The placeholders the patch fills in are replaced with numbers first.
val checkAudioCodecsScript = tasks.register("checkAudioCodecsScript") {
    description = "Checks the syntax of the audio codec settings script with node, if installed."
    group = "verification"
    val script = projectDir.resolve("src/main/resources/plexseek/plexseek-audio-codecs.js")

    doLast {
        if (!script.exists()) {
            logger.lifecycle("checkAudioCodecsScript: ${script.name} not found, skipped")
            return@doLast
        }
        val node = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .flatMap { listOf(File(it, "node"), File(it, "node.exe")) }
            .firstOrNull { it.isFile && it.canExecute() }
        if (node == null) {
            logger.warn("checkAudioCodecsScript: node not found, ${script.name} not checked")
            return@doLast
        }
        val filled = File(temporaryDir, script.name)
        filled.writeText(script.readText().replace(Regex("@[A-Z]+@"), "0"))
        val process = ProcessBuilder(node.absolutePath, "--check", filled.absolutePath)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor() != 0) throw GradleException("node --check ${script.name} failed:\n$output")
        logger.lifecycle("checkAudioCodecsScript: ${script.name} passed node --check")
    }
}

val testExtension = tasks.register<JavaExec>("testExtension") {
    description = "Tests the extension's URL rewrite on the JVM. With -PrefCases=<file> (written by " +
        "extension/test/ref/compare.py) it is also compared with the reference model byte for byte."
    group = "verification"
    dependsOn(compileExtensionTests, checkAudioCodecsScript)
    inputs.dir(extensionTestResources)
    classpath = files(extensionTestClasses, compileExtension) + extensionCompileOnly
    mainClass.set("app.plexseek.extension.AudioCodecRewriterTest")
    args(extensionTestResources.absolutePath)
    providers.gradleProperty("refCases").orNull?.let { args("--ref-cases", file(it).absolutePath) }
}

sourceSets["main"].resources.srcDir(extensionResources)

tasks {
    val patchesFile = jar.flatMap { it.archiveFile }

    named("processResources") {
        dependsOn(dexExtension)
    }
    named("sourcesJar") {
        dependsOn(dexExtension)
    }

    register<JavaExec>("generatePatchesList") {
        description = "Build patch with patch list"

        dependsOn(build)

        classpath = sourceSets["main"].runtimeClasspath + patchListGeneratorClasspath
        mainClass.set("util.PatchListGeneratorKt")
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(patchesFile.get().asFile.absolutePath)
        })
    }

    // Runs D8 on every class in the patches file (the patches and all bundled dependencies)
    // but outputs class files instead of dex, so the check sees the code as it runs on Android,
    // after D8 has replaced methods it backports such as List.of() and Optional.isEmpty().
    val desugarPatchesClasses = register("desugarPatchesClasses") {
        val classpath = sourceSets["main"].compileClasspath
        val output = layout.buildDirectory.file("animalsniffer/patches-desugared.jar")

        inputs.file(patchesFile)
        inputs.files(classpath)
        outputs.file(output)

        doLast {
            val patchesPath = patchesFile.get().asFile.toPath()
            val outputPath = output.get().asFile.toPath()

            D8.run(
                D8Command.builder()
                    .addProgramResourceProvider(ArchiveResourceProvider.fromArchive(patchesPath, true))
                    .addClasspathFiles(classpath.files.filter { it.exists() }.map { it.toPath() })
                    .setMode(CompilationMode.DEBUG)
                    .setMinApiLevel(26)
                    .setOutput(outputPath, OutputMode.ClassFile)
                    .build()
            )
        }
    }

    val extractPatchesClasses = register<Sync>("extractPatchesClasses") {
        from(desugarPatchesClasses.map { zipTree(it.outputs.files.singleFile) }) {
            include("**/*.class")
        }
        into(layout.buildDirectory.dir("animalsniffer/patches-classes"))
    }

    val checkAndroidApi = register<AnimalSniffer>("checkAndroidApi") {
        description = "Checks that the patches file only uses APIs available on Android."
        group = "verification"

        source(extractPatchesClasses)
        classpath = sourceSets["main"].compileClasspath
        animalsnifferSignatures = configurations["signature"]
        animalsnifferClasspath = configurations["animalsniffer"]
        // Only used to show source lines in the report.
        sourcesDirs = sourceSets["main"].allSource.sourceDirectories
        reports.text.outputLocation = layout.buildDirectory.file("reports/animalsniffer/patches.text")
        reports.csv.outputLocation = layout.buildDirectory.file("reports/animalsniffer/patches.csv")
    }

    check {
        dependsOn(checkAndroidApi, testExtension)
    }

    // buildAndroid does not depend on check.
    named("buildAndroid") {
        dependsOn(checkAndroidApi, testExtension)
    }

    // Used by gradle-semantic-release-plugin.
    publish {
        dependsOn("generatePatchesList")
    }
}
