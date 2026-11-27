package com.aide.mobilestudio.agpupgrade

import com.aide.mobilestudio.ToolchainManager
import com.aide.mobilestudio.ToolchainSyncManager
import java.io.File
import kotlin.text.Regex

/**
 * Individual migration step implementations.
 * Each step can run independently and supports rollback.
 */
object AgpMigrationSteps {

    /* Migration run result */
    data class MigrationResult(
        val success: Boolean,
        val message: String,
        val changedFiles: List<File>,
        val backup: Map<File, String>,
        val details: List<String> = emptyList(),
    ) {
        companion object {
            fun success(message: String, changedFiles: List<File> = emptyList(), backup: Map<File, String> = emptyMap(), details: List<String> = emptyList()) =
                MigrationResult(true, message, changedFiles, backup, details)
            fun failure(message: String) = MigrationResult(false, message, emptyList(), emptyMap())
        }
    }

    /**
     * 1. Gradle Wrapper upgrade (gradle-wrapper.properties)
     */
    fun upgradeGradleWrapper(projectDir: File, targetGradleVersion: String): MigrationResult {
        val wrapperFile = File(projectDir, "gradle/wrapper/gradle-wrapper.properties")
        val backup = if (wrapperFile.exists()) wrapperFile.readText() else ""

        val newGradleVer = targetGradleVersion.removePrefix("gradle-")
        val newUrl = "https://services.gradle.org/distributions/gradle-$newGradleVer-all.zip"

        val content = if (wrapperFile.exists()) wrapperFile.readText() else """
            distributionBase=GRADLE_USER_HOME
            distributionPath=wrapper/dists
            distributionUrl=$newUrl
            zipStoreBase=GRADLE_USER_HOME
            zipStorePath=wrapper/dists
        """.trimIndent()

        val newContent = content.replace(
            Regex("distributionUrl=.*gradle-(.*)-(bin|all)\\.zip"),
            "distributionUrl=$newUrl"
        )

        wrapperFile.parentFile?.mkdirs()
        wrapperFile.writeText(newContent)

        return MigrationResult(
            success = true,
            message = "Gradle wrapper updated to $targetGradleVersion",
            changedFiles = listOf(wrapperFile),
            backup = mapOf(wrapperFile to backup),
        )
    }

    /**
     * 2. AGP version upgrade (DSL changes: compileSdk→namespace, removing buildToolsVersion, etc.)
     */
    fun upgradeAgpVersion(
        projectDir: File,
        targetAgpVersion: String,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()

        // Update libs.versions.toml
        scanResult.libsTomlPath?.let { file ->
            if (file.exists()) {
                backup[file] = file.readText()
                val content = file.readText()
                val newContent = content.replace(
                    Regex("(?m)^(\\s*agp\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$targetAgpVersion\\$2"
                )
                file.writeText(newContent)
                changedFiles.add(file)
            }
        }

        // Update module build.gradle.kts
        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backup[file] = file.readText()
                var content = file.readText()

                // id("com.android.application") version "x.y.z" pattern
                content = content.replace(
                    Regex("(id\\s*[(\"']com\\.android\\.(?:application|library)[\")']\\s*(?:version\\s*)?[(\")'][^\"']*([\")'])"),
                    "\\$1$targetAgpVersion\\$2"
                )

                // classpath "com.android.tools.build:gradle:x.y.z" pattern
                content = content.replace(
                    Regex("(classpath\\s*\\(?\\s*[\"']com\\.android\\.tools\\.build:gradle:)[^\"']*([\"'])"),
                    "\\$1$targetAgpVersion\\$2"
                )

                file.writeText(content)
                changedFiles.add(file)
            }
        }

        // Update settings.gradle.kts
        scanResult.settingsGradlePath?.let { file ->
            if (file.exists()) {
                backup[file] = file.readText()
                var content = file.readText()
                content = content.replace(
                    Regex("(id\\s*[(\"']com\\.android\\.(?:application|library)[\")']\\s*(?:version\\s*)?[(\")'][^\"']*([\")'])"),
                    "\\$1$targetAgpVersion\\$2"
                )
                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return MigrationResult(
            success = true,
            message = "AGP version updated to $targetAgpVersion",
            changedFiles = changedFiles,
            backup = backup,
        )
    }

    /**
     * 3. Kotlin plugin version upgrade
     */
    fun upgradeKotlinVersion(
        projectDir: File,
        targetKotlinVersion: String,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()

        // Update libs.versions.toml
        scanResult.libsTomlPath?.let { file ->
            if (file.exists()) {
                backup[file] = file.readText()
                val content = file.readText()
                val newContent = content.replace(
                    Regex("(?m)^(\\s*kotlin\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$targetKotlinVersion\\$2"
                )
                file.writeText(newContent)
                changedFiles.add(file)
            }
        }

        // Update module build.gradle.kts
        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backup[file] = file.readText()
                var content = file.readText()
                content = content.replace(
                    Regex("(id\\s*[(\"']org\\.jetbrains\\.kotlin\\.android[\")']\\s*(?:version\\s*)?[(\")'][^\"']*([\")'])"),
                    "\\$1$targetKotlinVersion\\$2"
                )
                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return MigrationResult(
            success = true,
            message = "Kotlin version updated to $targetKotlinVersion",
            changedFiles = changedFiles,
            backup = backup,
        )
    }

    /**
     * 4. libs.versions.toml sync (using ToolchainSyncManager)
     */
    fun syncLibsToml(
        projectDir: File,
        targetAgpVersion: String,
        targetGradleVersion: String,
        targetKotlinVersion: String,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()

        val compatibilityInfo = AgpCompatibilityMatrix.getCompatibilityInfo(targetAgpVersion)

        scanResult.libsTomlPath?.let { file ->
            if (file.exists()) {
                backup[file] = file.readText()
                var content = file.readText()

                // AGP version
                content = content.replace(
                    Regex("(?m)^(\\s*agp\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$targetAgpVersion\\$2"
                )

                // Kotlin version
                content = content.replace(
                    Regex("(?m)^(\\s*kotlin\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$targetKotlinVersion\\$2"
                )

                // Gradle version (if present)
                val gradleVer = targetGradleVersion.removePrefix("gradle-")
                content = content.replace(
                    Regex("(?m)^(\\s*gradle\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$gradleVer\\$2"
                )

                // NDK version (to the recommended version)
                val recommendedNdk = compatibilityInfo.recommendedNdkVersion
                content = content.replace(
                    Regex("(?m)^(\\s*ndk\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$recommendedNdk\\$2"
                )

                // CMake version
                val recommendedCmake = compatibilityInfo.recommendedCmakeVersion
                content = content.replace(
                    Regex("(?m)^(\\s*cmake\\s*=\\s*\")[^\"]*(\")"),
                    "\\$1$recommendedCmake\\$2"
                )

                file.writeText(content)
                changedFiles.add(file)
            }
        }

        // Also call ToolchainSyncManager to ensure consistency
        val newAgp = ToolchainSyncManager.agpVersionForGradle(targetGradleVersion)
        ToolchainSyncManager.syncGradleWrapperVersion(projectDir, targetGradleVersion)
        ToolchainSyncManager.syncAgpVersion(projectDir, newAgp)
        ToolchainSyncManager.syncKotlinVersion(projectDir, ToolchainSyncManager.kotlinVersionForGradle(targetGradleVersion))
        ToolchainSyncManager.syncNdkVersion(projectDir, compatibilityInfo.recommendedNdkVersion)

        return MigrationResult(
            success = true,
            message = "libs.versions.toml synchronized with target versions",
            changedFiles = changedFiles,
            backup = backup,
        )
    }

    /**
     * 5. NDK/CMake version compatibility check and update
     */
    fun upgradeNdkCmake(
        projectDir: File,
        targetAgpVersion: String,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()

        val compatibilityInfo = AgpCompatibilityMatrix.getCompatibilityInfo(targetAgpVersion)
        val recommendedNdk = compatibilityInfo.recommendedNdkVersion
        val recommendedCmake = compatibilityInfo.recommendedCmakeVersion

        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backup[file] = file.readText()
                var content = file.readText()

                // NDK version
                content = content.replace(
                    Regex("ndkVersion\\s*=\\s*\"[^\"]+\""),
                    "ndkVersion = \"$recommendedNdk\""
                )
                content = content.replace(
                    Regex("ndkVersion\\s*\"[^\"]+\""),
                    "ndkVersion \"$recommendedNdk\""
                )

                // CMake version
                content = content.replace(
                    Regex("cmake\\s*\\{\\s*version\\s+\"[^\"]+\""),
                    "cmake { version = \"$recommendedCmake\""
                )
                content = content.replace(
                    Regex("cmakeVersion\\s*=\\s*\"[^\"]+\""),
                    "cmakeVersion = \"$recommendedCmake\""
                )

                file.writeText(content)
                changedFiles.add(file)
            }
        }

        // Also sync the NDK version in gradle.properties
        val propsFile = File(projectDir, "gradle.properties")
        if (propsFile.exists()) {
            backup[propsFile] = propsFile.readText()
            var content = propsFile.readText()
            content = content.replace(
                Regex("android\\.ndkVersion\\s*=\\s*.+"),
                "android.ndkVersion=$recommendedNdk"
            )
            propsFile.writeText(content)
            changedFiles.add(propsFile)
        }

        return MigrationResult(
            success = true,
            message = "NDK updated to $recommendedNdk, CMake updated to $recommendedCmake",
            changedFiles = changedFiles,
            backup = backup,
        )
    }

    /**
     * 6. Replace deprecated APIs
     */
    fun migrateDeprecatedApis(
        projectDir: File,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()
        val migrations = mutableListOf<String>()

        val allFiles = scanResult.moduleBuildGradlePaths +
            (scanResult.rootBuildGradlePath?.let { listOf(it) } ?: emptyList()) +
            (scanResult.settingsGradlePath?.let { listOf(it) } ?: emptyList()) +
            (scanResult.gradlePropertiesPath?.let { listOf(it) } ?: emptyList())

        for (file in allFiles) {
            if (!file.exists()) continue

            if (!backup.containsKey(file)) {
                backup[file] = file.readText()
            }

            var content = file.readText()
            var modified = false

            // variant.outputs.each { } → variant.outputs.all { }
            if (content.contains("variant.outputs.each")) {
                content = content.replace("variant.outputs.each", "variant.outputs.all")
                modified = true
                migrations.add("variant.outputs.each → variant.outputs.all in ${file.name}")
            }

            // variant.outputs { } → variant.outputs.all { }
            if (content.contains("variant.outputs {") || content.contains("variant.outputs[")) {
                content = content.replace("variant.outputs {", "variant.outputs.all {")
                content = content.replace("variant.outputs[", "variant.outputs.all[")
                modified = true
                migrations.add("variant.outputs → variant.outputs.all in ${file.name}")
            }

            // Remove buildToolsVersion
            if (content.contains("buildToolsVersion")) {
                content = content.replace(Regex("buildToolsVersion\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
                migrations.add("Removed buildToolsVersion in ${file.name}")
            }

            // dataBinding { enabled = true } → buildFeatures { dataBinding = true }
            if (content.contains("dataBinding") && content.contains("enabled")) {
                content = content.replace(
                    Regex("dataBinding\\s*\\{\\s*enabled\\s*=\"[^\"]+\"\\s*\\}"),
                    "buildFeatures { dataBinding = true }"
                )
                modified = true
                migrations.add("dataBinding.enabled → buildFeatures.dataBinding in ${file.name}")
            }

            // viewBinding { enabled = true } → buildFeatures { viewBinding = true }
            if (content.contains("viewBinding") && content.contains("enabled")) {
                content = content.replace(
                    Regex("viewBinding\\s*\\{\\s*enabled\\s*=\"[^\"]+\"\\s*\\}"),
                    "buildFeatures { viewBinding = true }"
                )
                modified = true
                migrations.add("viewBinding.enabled → buildFeatures.viewBinding in ${file.name}")
            }

            // Remove android.enableR8 (default in AGP 8+)
            if (content.contains("android.enableR8")) {
                content = content.replace(Regex("android\\.enableR8\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
                migrations.add("Removed android.enableR8 in ${file.name}")
            }

            // Remove android.enableD8
            if (content.contains("android.enableD8")) {
                content = content.replace(Regex("android\\.enableD8\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
                migrations.add("Removed android.enableD8 in ${file.name}")
            }

            // Remove android.useAndroidX (default true)
            if (content.contains("android.useAndroidX")) {
                content = content.replace(Regex("android\\.useAndroidX\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
                migrations.add("Removed android.useAndroidX in ${file.name}")
            }

            // Remove android.enableJetifier (default true)
            if (content.contains("android.enableJetifier")) {
                content = content.replace(Regex("android\\.enableJetifier\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
                migrations.add("Removed android.enableJetifier in ${file.name}")
            }

            // splits { } → bundle { } (guide via comment)
            if (content.contains("splits {")) {
                content = content.replace(
                    Regex("splits\\s*\\{[^}]+\\}"),
                    "// TODO: Migrate splits to bundle { }\\n// splits configuration removed - use bundle { } instead"
                )
                modified = true
                migrations.add("splits → bundle migration needed in ${file.name}")
            }

            // lintOptions → lint
            if (content.contains("lintOptions")) {
                content = content.replace("lintOptions {", "lint {")
                modified = true
                migrations.add("lintOptions → lint in ${file.name}")
            }

            // testOptions { } → testOptions { unitTests { } }
            if (content.contains("testOptions {") && !content.contains("unitTests {")) {
                content = content.replace(
                    Regex("testOptions\\s*\\{"),
                    "testOptions {\\n        unitTests {\\n            // unit test options here\\n        }"
                )
                modified = true
                migrations.add("testOptions → testOptions.unitTests in ${file.name}")
            }

            // Remove renderScriptSupportMode
            if (content.contains("renderscriptSupportMode")) {
                content = content.replace(Regex("renderscriptSupportMode\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
                migrations.add("Removed renderscriptSupportMode in ${file.name}")
            }

            // Remove renderScriptTargetApi
            if (content.contains("renderscriptTargetApi")) {
                content = content.replace(Regex("renderscriptTargetApi\\s*=\\d+\\s*\\n?"), "")
                modified = true
                migrations.add("Removed renderscriptTargetApi in ${file.name}")
            }

            // useProguard → isMinifyEnabled
            if (content.contains("useProguard")) {
                content = content.replace(
                    Regex("useProguard\\s*=\"[^\"]+\""),
                    "isMinifyEnabled = true"
                )
                modified = true
                migrations.add("useProguard → isMinifyEnabled in ${file.name}")
            }

            // runProguard → isMinifyEnabled
            if (content.contains("runProguard")) {
                content = content.replace(
                    Regex("runProguard\\s*=\"[^\"]+\""),
                    "isMinifyEnabled = true"
                )
                modified = true
                migrations.add("runProguard → isMinifyEnabled in ${file.name}")
            }

            // ndk { moduleName } → ndk { abiFilters }
            if (content.contains("ndk {") && content.contains("moduleName")) {
                content = content.replace(
                    Regex("ndk\\s*\\{\\s*moduleName\\s*=\"[^\"]+\"\\s*\\}"),
                    "ndk { abiFilters = [] } // TODO: Specify abiFilters"
                )
                modified = true
                migrations.add("ndk.moduleName → ndk.abiFilters in ${file.name}")
            }

            if (modified) {
                file.writeText(content)
                if (file !in changedFiles) changedFiles.add(file)
            }
        }

        return MigrationResult(
            success = true,
            message = "Applied ${migrations.size} deprecated API migrations",
            changedFiles = changedFiles,
            backup = backup,
            details = migrations,
        )
    }

    /**
     * 7. Clean the build cache and sync
     */
    fun cleanBuildCache(projectDir: File): MigrationResult {
        val cleaned = mutableListOf<String>()

        // Project .gradle folder
        val projectGradle = File(projectDir, ".gradle")
        if (projectGradle.exists()) {
            projectGradle.deleteRecursively()
            cleaned.add("Project .gradle cache")
        }

        // Per-module build folders
        projectDir.walkTopDown()
            .onEnter { it.name !in setOf(".gradle", ".idea", ".git", "node_modules", ".cxx", "captures", "out") }
            .filter { it.name == "build" && it.isDirectory }
            .forEach { buildDir ->
                buildDir.deleteRecursively()
                cleaned.add("Module build: ${buildDir.parentFile.name}")
            }

        // Gradle wrapper download cache (optional)
        val wrapperDists = File(projectDir, "gradle/wrapper/dists")
        if (wrapperDists.exists()) {
            // Keep it — so it is not downloaded again
            cleaned.add("Kept wrapper dists cache")
        }

        return MigrationResult(
            success = true,
            message = "Build cache cleaned: ${cleaned.joinToString(", ")}",
            changedFiles = emptyList(),
            backup = emptyMap(),
            details = cleaned,
        )
    }

    /**
     * 8. Namespace migration (required for AGP 8.0+)
     */
    fun migrateNamespace(
        projectDir: File,
        targetAgpVersion: String,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        // Skip if below AGP 8.0
        val majorVersion = targetAgpVersion.split(".").first().toIntOrNull() ?: 0
        if (majorVersion < 8) {
            return MigrationResult(
                success = true,
                message = "Namespace migration not required for AGP $targetAgpVersion",
                changedFiles = emptyList(),
                backup = emptyMap(),
            )
        }

        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()

        // Infer namespace from applicationId
        var namespace = scanResult.namespace
        if (namespace == null) {
            for (file in scanResult.moduleBuildGradlePaths) {
                val content = file.readText()
                val match = Regex("applicationId\\s*=\\s*\"([^\"]+)\"").find(content)
                if (match != null) {
                    namespace = match.groupValues[1]
                    break
                }
            }
        }

        namespace?.let { ns ->
            for (file in scanResult.moduleBuildGradlePaths) {
                if (file.exists()) {
                    backup[file] = file.readText()
                    var content = file.readText()

                    // Add namespace inside the android { } block (if not already present)
                    if (!content.contains("namespace")) {
                        content = content.replace(
                            Regex("(android\\s*\\{)"),
                            "\\$1\\n    namespace = \"$ns\""
                        )
                        file.writeText(content)
                        changedFiles.add(file)
                    }
                }
            }
        }

        return MigrationResult(
            success = true,
            message = "Namespace added: ${namespace ?: "unknown (could not determine)"}",
            changedFiles = changedFiles,
            backup = backup,
        )
    }

    /**
     * 9. Remove buildToolsVersion (unnecessary in AGP 8.0+)
     */
    fun removeBuildToolsVersion(
        projectDir: File,
        scanResult: AgpUpgradeAnalyzer.ProjectScanResult
    ): MigrationResult {
        val changedFiles = mutableListOf<File>()
        val backup = mutableMapOf<File, String>()

        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backup[file] = file.readText()
                var content = file.readText()

                content = content.replace(Regex("buildToolsVersion\\s*=\"[^\"]+\"\\s*\\n?"), "")

                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return MigrationResult(
            success = true,
            message = "buildToolsVersion removed from ${changedFiles.size} files",
            changedFiles = changedFiles,
            backup = backup,
        )
    }
}
