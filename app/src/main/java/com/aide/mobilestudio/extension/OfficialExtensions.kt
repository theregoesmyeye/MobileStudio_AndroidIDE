package com.aide.mobilestudio.extension

import com.aide.mobilestudio.extension.ExtensionManager.RepoEntry

/**
 * The 20 official MobileStudio extensions. Used as the "Available" list when the
 * GitHub Releases registry is unreachable. (They used to seed a committed
 * repository.json index; the Releases list is the registry now.)
 */
object OfficialExtensions {

    private fun e(
        id: String, name: String, version: String, description: String,
        perms: List<String>, langs: List<String>, size: Long
    ) = RepoEntry(
        id = id, name = name, version = version, description = description,
        author = "MobileStudio", download = "", size = size, sha256 = "",
        minStudioVersion = "1.0.0", permissions = perms, languages = langs
    )

    val all: List<RepoEntry> = listOf(
        e("com.mobilestudio.lua", "Lua Game Development", "1.0.0",
            "Lua syntax highlighting, autocomplete, diagnostics, run, LÖVE + Game API, project templates",
            listOf("editor", "project.read", "project.write", "runtime", "storage", "ui"),
            listOf("lua"), 8_400_000),
        e("com.mobilestudio.ndk", "NDK / C++ Development", "1.0.0",
            "C/C++ syntax highlighting, CMake, NDK projects, native build, CMake autocomplete, diagnostics",
            listOf("editor", "project.read", "project.write", "terminal", "build", "storage", "ui"),
            listOf("cpp", "c"), 2_100_000),
        e("com.mobilestudio.python", "Python Development", "1.0.0",
            "Python syntax highlighting, autocomplete, run, project templates, diagnostics",
            listOf("editor", "project.read", "project.write", "runtime", "storage", "ui"),
            listOf("python"), 12_000_000),
        e("com.mobilestudio.web", "Web Development", "1.0.0",
            "HTML/CSS/JS/TS syntax highlighting, autocomplete, preview, local server, project templates",
            listOf("editor", "project.read", "project.write", "ui"),
            listOf("html", "css", "javascript", "typescript"), 900_000),
        e("com.mobilestudio.flutter", "Flutter / Dart", "1.0.0",
            "Dart editor, Flutter projects, pubspec support, Flutter run, basic preview",
            listOf("editor", "project.read", "project.write", "terminal", "build"),
            listOf("dart"), 1_500_000),
        e("com.mobilestudio.database", "Database / SQLite", "1.0.0",
            "SQLite browser, SQL editor, table viewer, query execution, DB import/export",
            listOf("editor", "filesystem", "project.read"),
            listOf("sql"), 700_000),
        e("com.mobilestudio.apkanalyzer", "APK Analyzer+", "1.0.0",
            "Open APKs, Manifest analysis, classes.dex, resources, assets, native libraries, size analysis",
            listOf("filesystem", "project.read"),
            listOf("apk"), 600_000),
        e("com.mobilestudio.git", "Advanced Git", "1.0.0",
            "Git graph, commit history, branch visualization, interactive diff, stash, conflict helper",
            listOf("terminal", "project.read", "filesystem"),
            listOf("git"), 800_000),
        e("com.mobilestudio.ai", "AI Coding Assistant", "1.0.0",
            "Code explanation/generation/editing, error explanations, project analysis. Provider: Local AI, OpenAI-compatible, Ollama",
            listOf("editor", "project.read", "network", "ui"),
            listOf("any"), 1_200_000),
        e("com.mobilestudio.markdown", "Markdown", "1.0.0",
            "Markdown editor, preview, syntax highlighting, GitHub Markdown support",
            listOf("editor", "ui"),
            listOf("markdown"), 300_000),
        e("com.mobilestudio.jsonyaml", "JSON / YAML Tools", "1.0.0",
            "JSON formatter/validation, YAML validation, autocomplete, tree viewer",
            listOf("editor"),
            listOf("json", "yaml"), 250_000),
        e("com.mobilestudio.shell", "Shell Script", "1.0.0",
            "Bash/sh syntax highlighting, diagnostics, terminal execution. Supports .sh files and shebang detection",
            listOf("editor", "terminal", "ui"),
            listOf("shell", "bash", "sh"), 200_000),
        e("com.mobilestudio.java", "Java Advanced Tools", "1.0.0",
            "Advanced inspections, refactoring, import optimizer, code generation",
            listOf("editor", "project.read"),
            listOf("java"), 900_000),
        e("com.mobilestudio.kotlin", "Kotlin Advanced Tools", "1.0.0",
            "Advanced inspections, Kotlin refactoring, code generation, coroutine inspection",
            listOf("editor", "project.read"),
            listOf("kotlin"), 900_000),
        e("com.mobilestudio.gradle", "Gradle Advanced", "1.0.0",
            "Gradle task browser, dependency tree/search, build scan, performance info",
            listOf("terminal", "project.read", "build"),
            listOf("gradle"), 500_000),
        e("com.mobilestudio.http", "HTTP / REST Client", "1.0.0",
            "GET/POST/PUT/DELETE requests, headers, JSON body, response viewer, history",
            listOf("network", "ui"),
            listOf("http"), 400_000),
        e("com.mobilestudio.image", "Image / Asset Tools", "1.0.0",
            "Image viewer, resize, crop, compression, drawable conversion, density resource helper",
            listOf("filesystem", "project.read", "project.write"),
            listOf("image"), 600_000),
        e("com.mobilestudio.protobuf", "Protobuf / gRPC", "1.0.0",
            ".proto syntax highlighting, validation, code generation, Android project integration",
            listOf("editor", "project.read", "project.write", "terminal"),
            listOf("proto"), 400_000),
        e("com.mobilestudio.gametools", "Game Development Tools", "1.0.0",
            "asset manager, sprite/tilemap viewer, game templates, FPS/debug, game build tools",
            listOf("project.read", "project.write", "filesystem", "ui"),
            listOf("any"), 700_000),
        e("com.mobilestudio.performance", "Performance / Memory Tools", "1.0.0",
            "CPU/memory usage, APK size, build time, Gradle performance, log analysis",
            listOf("filesystem", "project.read", "device"),
            listOf("any"), 500_000)
    )

    fun byId(id: String): RepoEntry? = all.firstOrNull { it.id == id }
}
