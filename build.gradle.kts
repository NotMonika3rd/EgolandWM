import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit

plugins {
    kotlin("multiplatform") version "2.4.21"
}

group = "reverie.egoland"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

private val nativeDepsCacheVersion = "1"
private val nativeDepsCacheFile = rootProject.file(".gradle/egoland-native-deps.properties")
private val forceRefreshNativeDeps = hasProperty("refreshNativeDepsCache")

private data class NativeDeps(
    val source: String,
    val includeDirs: List<String>,
    val libDirs: List<String>,
    val libFiles: List<String>,
    val linkFlags: List<String>
)

private fun runCommand(vararg command: String): String? = try {
    val process = ProcessBuilder(command.toList())
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    if (!process.waitFor(10, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        null
    } else if (process.exitValue() == 0) {
        output
    } else {
        null
    }
} catch (_: Exception) {
    null
}

private fun parseIncludeDirs(cflags: String): List<String> =
    cflags.split(Regex("\\s+"))
        .filter { it.startsWith("-I") }
        .map { it.removePrefix("-I") }
        .distinct()

private fun parseLinkFlags(libs: String): List<String> =
    libs.split(Regex("\\s+"))
        .filter { token ->
            token.startsWith("-L") ||
                token.startsWith("-l") ||
                token.startsWith("-Wl,") ||
                token == "-pthread"
        }
        .distinct()

private fun findLibraryFiles(libDirs: List<String>): List<String> {
    val libraryNames = listOf(
        "wlroots-0.20",
        "wayland-server",
        "xkbcommon",
        "xcb",
        "xcb-ewmh",
        "xcb-icccm",
        "pixman-1",
        "drm"
    )
    val searchDirs = (libDirs + listOf(
        "/usr/lib",
        "/usr/lib/x86_64-linux-gnu",
        "/usr/local/lib"
    )).distinct()

    return searchDirs.flatMap { dir ->
        val directory = File(dir)
        if (!directory.isDirectory) return@flatMap emptyList()
        directory.listFiles()
            ?.filter { file ->
                libraryNames.any { name ->
                    file.name == "lib$name.so" ||
                        file.name.startsWith("lib$name.so.") ||
                        file.name == "lib$name.a"
                }
            }
            ?.map { it.absolutePath }
            ?: emptyList()
    }.distinct().sorted()
}

private fun standardIncludeDirs(): List<String> =
    listOf("/usr/include", "/usr/local/include").filter { File(it).isDirectory }

private fun envList(name: String): List<String> =
    System.getenv(name)
        ?.split(File.pathSeparator)
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

private fun detectNativeDeps(): NativeDeps {
    val envIncludes = envList("EGOLAND_INCLUDE_DIRS")
    val envLibDirs = envList("EGOLAND_LIB_DIRS")
    val envLinkFlags = System.getenv("EGOLAND_LINK_FLAGS")
        ?.split(Regex("\\s+"))
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

    if (envIncludes.isNotEmpty() && envLinkFlags.isNotEmpty()) {
        return NativeDeps(
            source = "environment overrides",
            includeDirs = envIncludes.distinct(),
            libDirs = envLibDirs.distinct(),
            libFiles = findLibraryFiles(envLibDirs),
            linkFlags = envLinkFlags.distinct()
        )
    }

    val pkgConfig = System.getenv("PKG_CONFIG") ?: "pkg-config"
    val packages = listOf(
        "wlroots-0.20",
        "wayland-server",
        "wayland-client",
        "xkbcommon",
        "xcb",
        "xcb-ewmh",
        "xcb-icccm",
        "pixman-1",
        "libdrm"
    )

    val cflags = runCommand(pkgConfig, "--cflags", *packages.toTypedArray())
    val libs = runCommand(pkgConfig, "--libs", *packages.toTypedArray())

    if (cflags != null && libs != null) {
        val includeDirs = (standardIncludeDirs() + parseIncludeDirs(cflags)).distinct()
        val libDirs = packages.mapNotNull { pkg ->
            runCommand(pkgConfig, "--variable=libdir", pkg)?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
        val linkFlags = buildList {
            addAll(listOf("--allow-shlib-undefined"))
            libDirs.mapTo(this) { "-L$it" }
            addAll(parseLinkFlags(libs))
        }.distinct()

        return NativeDeps(
            source = "pkg-config: $pkgConfig",
            includeDirs = includeDirs,
            libDirs = libDirs,
            libFiles = findLibraryFiles(libDirs),
            linkFlags = linkFlags
        )
    }

    val includeDirs = (
        standardIncludeDirs() + listOf(
            "/usr/include/wlroots-0.20",
            "/usr/include/pixman-1",
            "/usr/include/libdrm"
        )
    ).filter { File(it).isDirectory }.distinct()

    val libDirs = listOf(
        "/usr/lib",
        "/usr/lib/x86_64-linux-gnu",
        "/usr/local/lib"
    ).filter { File(it).isDirectory }

    val linkFlags = listOf(
        "--allow-shlib-undefined",
        "-L/usr/lib",
        "-lwlroots-0.20",
        "-lwayland-server",
        "-lxkbcommon",
        "-lxcb",
        "-lxcb-ewmh",
        "-lxcb-icccm",
        "-lpixman-1"
    )

    return NativeDeps(
        source = "fallback defaults",
        includeDirs = includeDirs,
        libDirs = libDirs,
        libFiles = findLibraryFiles(libDirs),
        linkFlags = linkFlags
    )
}

private fun loadNativeDepsCache(): NativeDeps? {
    val file = nativeDepsCacheFile
    if (!file.isFile) return null

    return try {
        val props = Properties()
        file.inputStream().use { props.load(it) }
        if (props.getProperty("version") != nativeDepsCacheVersion) return null

        val includeDirs = props.getProperty("includeDirs", "")
            .split(File.pathSeparator)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val libDirs = props.getProperty("libDirs", "")
            .split(File.pathSeparator)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val libFiles = props.getProperty("libFiles", "")
            .split(File.pathSeparator)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val linkFlags = props.getProperty("linkFlags", "")
            .split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (includeDirs.isEmpty() || linkFlags.isEmpty()) return null

        NativeDeps(
            source = "cache: ${props.getProperty("source", "unknown")}",
            includeDirs = includeDirs,
            libDirs = libDirs,
            libFiles = libFiles,
            linkFlags = linkFlags
        )
    } catch (_: Exception) {
        null
    }
}

private fun saveNativeDepsCache(deps: NativeDeps) {
    val props = Properties().apply {
        setProperty("version", nativeDepsCacheVersion)
        setProperty("source", deps.source)
        setProperty("includeDirs", deps.includeDirs.joinToString(File.pathSeparator))
        setProperty("libDirs", deps.libDirs.joinToString(File.pathSeparator))
        setProperty("libFiles", deps.libFiles.joinToString(File.pathSeparator))
        setProperty("linkFlags", deps.linkFlags.joinToString(" "))
    }
    nativeDepsCacheFile.parentFile.mkdirs()
    nativeDepsCacheFile.outputStream().use { props.store(it, "EgolandWM native dependency cache") }
}

private val nativeDeps: NativeDeps = if (forceRefreshNativeDeps) {
    detectNativeDeps().also { saveNativeDepsCache(it) }
} else {
    loadNativeDepsCache() ?: detectNativeDeps().also { saveNativeDepsCache(it) }
}

println("egoland-native: source = ${nativeDeps.source}")
println("egoland-native: include dirs = ${nativeDeps.includeDirs.joinToString(" ")}")
println("egoland-native: library dirs = ${nativeDeps.libDirs.joinToString(" ")}")
println("egoland-native: library files = ${nativeDeps.libFiles.joinToString(" ")}")
println("egoland-native: cache = ${nativeDepsCacheFile.absolutePath}")

tasks.register("refreshNativeDepsCache") {
    group = "build setup"
    description = "Delete the cached native dependency detection result."
    doLast {
        if (nativeDepsCacheFile.delete()) {
            println("egoland-native: cache removed: ${nativeDepsCacheFile.absolutePath}")
        } else {
            println("egoland-native: cache not found: ${nativeDepsCacheFile.absolutePath}")
        }
    }
}

kotlin {
    linuxX64 {
        binaries {
            executable {
                entryPoint = "reverie.egoland.main"
                linkerOpts(*nativeDeps.linkFlags.toTypedArray())
                runTaskProvider?.configure {
                    environment("WLR_BACKENDS", "wayland")
                }
            }
        }

        compilations.getByName("main") {
            cinterops {
                create("wlroots") {
                    defFile(project.file("src/linuxMain/cinterop/wlroots.def"))
                    packageName("wlr")

                    val cinteropDir = project.file("src/linuxMain/cinterop/").absolutePath
                    val sourceCompilerOptions = mutableListOf(
                        "-x",
                        "c",
                        "-DWLR_USE_UNSTABLE",
                        "-DWLR_PRIVATE="
                    )
                    nativeDeps.includeDirs.forEach { sourceCompilerOptions += "-I$it" }
                    sourceCompilerOptions += "-I$cinteropDir"

                    val extraOptions = mutableListOf(
                        "-Xccall-mode", "indirect",
                        "-Xcompile-source",
                        project.file("src/linuxMain/cinterop/wlr_helpers.c").absolutePath
                    )
                    sourceCompilerOptions.forEach {
                        extraOptions += "-Xsource-compiler-option"
                        extraOptions += it
                    }
                    extraOpts(*extraOptions.toTypedArray())

                    val compilerOptions = mutableListOf(
                        "-DWLR_USE_UNSTABLE",
                        "-DWLR_PRIVATE=",
                        "-std=gnu11"
                    )
                    nativeDeps.includeDirs.forEach { compilerOptions += "-I$it" }
                    compilerOptions += "-I$cinteropDir"
                    compilerOpts(*compilerOptions.toTypedArray())
                }
            }
        }
    }
}
