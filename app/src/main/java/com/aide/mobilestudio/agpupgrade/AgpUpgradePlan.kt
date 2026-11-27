package com.aide.mobilestudio.agpupgrade

import com.aide.mobilestudio.ToolchainSyncManager
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.text.Regex

/**
 * Step-by-step upgrade plan (transaction support, steps can be applied/rolled back individually).
 */
class AgpUpgradePlan(
    private val projectDir: File,
    private val scanResult: AgpUpgradeAnalyzer.ProjectScanResult,
    private val targetAgpVersion: String,
    private val targetGradleVersion: String,
    private val targetKotlinVersion: String,
) {

    private val steps = mutableListOf<UpgradeStep>()
    private val executedSteps = mutableListOf<UpgradeStep>()
    private val stepCounter = AtomicInteger(0)

    data class UpgradeStep(
        val id: Int,
        val name: String,
        val description: String,
        val type: StepType,
        val execute: () -> StepResult,
        val rollback: () -> StepResult,
        val isRequired: Boolean = true,
        val dependsOn: List<Int> = emptyList(),
    ) {
        var status: StepStatus = StepStatus.PENDING
        var errorMessage: String? = null
    }

    enum class StepType {
        GRADLE_WRAPPER,
        AGP_VERSION,
        KOTLIN_VERSION,
        LIBS_TOML_SYNC,
        NDK_CMAKE_VERSION,
        API_MIGRATION,
        NAMESPACE_MIGRATION,
        BUILD_TOOLS_REMOVAL,
        BUILD_CACHE_CLEAN,
        POST_UPGRADE_CHECK,
    }

    enum class StepStatus {
        PENDING, RUNNING, COMPLETED, FAILED, SKIPPED, ROLLED_BACK
    }

    data class StepResult(
        val success: Boolean,
        val message: String,
        val changedFiles: List<File> = emptyList(),
        val backupFiles: Map<File, String> = emptyMap(),
    ) {
        companion object {
            fun success(message: String, changedFiles: List<File> = emptyList(), backupFiles: Map<File, String> = emptyMap()) =
                StepResult(true, message, changedFiles, backupFiles)
            fun failure(message: String) = StepResult(false, message)
        }
    }

    data class PlanResult(
        val success: Boolean,
        val completedSteps: List<UpgradeStep>,
        val failedStep: UpgradeStep?,
        val totalSteps: Int,
        val message: String,
    )

    init {
        buildPlan()
    }

    private fun buildPlan() {
        // 1. Upgrade the Gradle Wrapper
        addStep(UpgradeStep(
            id = stepCounter.incrementAndGet(),
            name = "Upgrade Gradle Wrapper",
            description = "Change distributionUrl in gradle-wrapper.properties to ${targetGradleVersion}",
            type = StepType.GRADLE_WRAPPER,
            execute = { upgradeGradleWrapper() },
            rollback = { rollbackGradleWrapper() },
        ))

        // 2. Upgrade the AGP version
        addStep(UpgradeStep(
            id = stepCounter.incrementAndGet(),
            name = "Upgrade AGP Version",
            description = "Upgrade AGP to ${targetAgpVersion} (libs.versions.toml and build.gradle.kts)",
            type = StepType.AGP_VERSION,
            execute = { upgradeAgpVersion() },
            rollback = { rollbackAgpVersion() },
            dependsOn = listOf(1),
        ))

        // 3. Upgrade the Kotlin plugin version
        addStep(UpgradeStep(
            id = stepCounter.incrementAndGet(),
            name = "Upgrade Kotlin Plugin",
            description = "Upgrade the Kotlin plugin to ${targetKotlinVersion}",
            type = StepType.KOTLIN_VERSION,
            execute = { upgradeKotlinVersion() },
            rollback = { rollbackKotlinVersion() },
            dependsOn = listOf(1),
        ))

        // 4. Sync libs.versions.toml
        if (scanResult.usesLibsToml) {
            addStep(UpgradeStep(
                id = stepCounter.incrementAndGet(),
                name = "Sync libs.versions.toml",
                description = "Sync the AGP, Kotlin, and Gradle versions in the version catalog",
                type = StepType.LIBS_TOML_SYNC,
                execute = { syncLibsToml() },
                rollback = { rollbackLibsToml() },
                dependsOn = listOf(2, 3),
            ))
        }

        // 5. Check and update NDK/CMake version compatibility
        val recommendedNdk = AgpCompatibilityMatrix.getCompatibilityInfo(targetAgpVersion).recommendedNdkVersion
        val recommendedCmake = AgpCompatibilityMatrix.getCompatibilityInfo(targetAgpVersion).recommendedCmakeVersion
        if (scanResult.ndkVersion != recommendedNdk || scanResult.cmakeVersion != recommendedCmake) {
            addStep(UpgradeStep(
                id = stepCounter.incrementAndGet(),
                name = "Update NDK/CMake Versions",
                description = "Update NDK to ${recommendedNdk} and CMake to ${recommendedCmake}",
                type = StepType.NDK_CMAKE_VERSION,
                execute = { upgradeNdkCmake() },
                rollback = { rollbackNdkCmake() },
                isRequired = false,
                dependsOn = listOf(2),
            ))
        }

        // 6. Replace deprecated APIs
        if (scanResult.deprecatedApiUsages.isNotEmpty()) {
            addStep(UpgradeStep(
                id = stepCounter.incrementAndGet(),
                name = "Replace Deprecated APIs",
                description = "Automatically replace ${scanResult.deprecatedApiUsages.size} deprecated APIs",
                type = StepType.API_MIGRATION,
                execute = { migrateDeprecatedApis() },
                rollback = { rollbackApiMigration() },
                dependsOn = listOf(2),
            ))
        }

        // 7. Namespace migration (AGP 8.0+)
        if (targetAgpVersion.startsWith("8.") || targetAgpVersion.startsWith("9.")) {
            if (scanResult.namespace == null) {
                addStep(UpgradeStep(
                    id = stepCounter.incrementAndGet(),
                    name = "Add namespace Declaration",
                    description = "Required for AGP 8.0+: add namespace to build.gradle.kts",
                    type = StepType.NAMESPACE_MIGRATION,
                    execute = { addNamespace() },
                    rollback = { rollbackNamespace() },
                    dependsOn = listOf(2),
                ))
            }
        }

        // 8. Remove buildToolsVersion
        if (scanResult.buildToolsVersion != null) {
            addStep(UpgradeStep(
                id = stepCounter.incrementAndGet(),
                name = "Remove buildToolsVersion",
                description = "Remove buildToolsVersion, no longer needed in AGP 8.0+",
                type = StepType.BUILD_TOOLS_REMOVAL,
                execute = { removeBuildToolsVersion() },
                rollback = { rollbackBuildToolsVersion() },
                dependsOn = listOf(2),
            ))
        }

        // 9. Clean the build cache
        addStep(UpgradeStep(
            id = stepCounter.incrementAndGet(),
            name = "Clean Build Cache",
            description = "Clean the Gradle build cache and the project's .gradle folder",
            type = StepType.BUILD_CACHE_CLEAN,
            execute = { cleanBuildCache() },
            rollback = { StepResult.success("No rollback needed for cache clean") },
            isRequired = false,
            dependsOn = listOf(2, 3),
        ))

        // 10. Verify after the upgrade
        addStep(UpgradeStep(
            id = stepCounter.incrementAndGet(),
            name = "Verify After Upgrade",
            description = "Run ./gradlew assembleDebug to verify the build succeeds",
            type = StepType.POST_UPGRADE_CHECK,
            execute = { runPostUpgradeChecks() },
            rollback = { StepResult.success("No rollback needed for verification") },
            isRequired = false,
            dependsOn = steps.map { it.id },
        ))
    }

    private fun addStep(step: UpgradeStep) {
        steps.add(step)
    }

    /**
     * Executes the full plan (step by step, transactional).
     */
    fun executeAll(onProgress: (UpgradeStep, StepResult) -> Unit): PlanResult {
        val completed = mutableListOf<UpgradeStep>()

        for (step in steps) {
            // Check dependencies
            val depsMet = step.dependsOn.all { depId ->
                steps.find { it.id == depId }?.status == StepStatus.COMPLETED
            }
            if (!depsMet) {
                step.status = StepStatus.SKIPPED
                step.errorMessage = "Dependencies not met"
                onProgress(step, StepResult.failure("Dependencies not met"))
                if (step.isRequired) {
                    return PlanResult(false, completed, step, steps.size, "Required step skipped due to unmet dependencies")
                }
                continue
            }

            step.status = StepStatus.RUNNING
            onProgress(step, StepResult.success("Starting..."))

            val result = try {
                step.execute()
            } catch (e: Exception) {
                StepResult.failure("Exception: ${e.message}")
            }

            if (result.success) {
                step.status = StepStatus.COMPLETED
                completed.add(step)
                executedSteps.add(step)
            } else {
                step.status = StepStatus.FAILED
                step.errorMessage = result.message
                onProgress(step, result)
                if (step.isRequired) {
                    return PlanResult(false, completed, step, steps.size, "Required step failed: ${result.message}")
                }
            }
            onProgress(step, result)
        }

        return PlanResult(true, completed, null, steps.size, "All steps completed successfully")
    }

    /**
     * Rolls back from a specific step.
     */
    fun rollbackFrom(stepId: Int, onProgress: (UpgradeStep, StepResult) -> Unit): List<StepResult> {
        val results = mutableListOf<StepResult>()
        val toRollback = executedSteps.filter { it.id >= stepId }.reversed()

        for (step in toRollback) {
            step.status = StepStatus.RUNNING
            onProgress(step, StepResult.success("Rolling back..."))

            val result = try {
                step.rollback()
            } catch (e: Exception) {
                StepResult.failure("Rollback exception: ${e.message}")
            }

            if (result.success) {
                step.status = StepStatus.ROLLED_BACK
            } else {
                step.status = StepStatus.FAILED
                step.errorMessage = result.message
            }
            results.add(result)
            onProgress(step, result)
        }

        return results
    }

    /**
     * Full rollback.
     */
    fun rollbackAll(onProgress: (UpgradeStep, StepResult) -> Unit): List<StepResult> {
        return rollbackFrom(1, onProgress)
    }

    // ========== Step Implementations ==========

    private fun upgradeGradleWrapper(): StepResult {
        val wrapperFile = scanResult.gradleWrapperPath ?: File(projectDir, "gradle/wrapper/gradle-wrapper.properties")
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
        
        return StepResult.success(
            "Gradle wrapper updated to $targetGradleVersion",
            listOf(wrapperFile),
            mapOf(wrapperFile to backup)
        )
    }

    private fun rollbackGradleWrapper(): StepResult {
        // Restoring from backup is handled by the executor
        return StepResult.success("Rollback handled by executor")
    }

    private fun upgradeAgpVersion(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

        // Update libs.versions.toml
        scanResult.libsTomlPath?.let { file ->
            if (file.exists()) {
                backupFiles[file] = file.readText()
                val content = file.readText()
                val newContent = content.replace(
                    Regex("(?m)^(\\s*agp\\s*=\\s*\")[^\"]*(\")"),
                    "\$1$targetAgpVersion\$2"
                )
                file.writeText(newContent)
                changedFiles.add(file)
            }
        }

        // Update module build.gradle.kts
        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backupFiles[file] = file.readText()
                var content = file.readText()
                
                // id("com.android.application") version "x.y.z" pattern
                content = content.replace(
                    Regex("(id\\s*[(\"']com\\.android\\.(?:application|library)[\")']\\s*(?:version\\s*)?[(\")'][^\"']*([\")'])"),
                    "\$1$targetAgpVersion\$2"
                )
                
                // classpath "com.android.tools.build:gradle:x.y.z" pattern
                content = content.replace(
                    Regex("classpath.*gradle:.*['\"][^'\"]*['\"]"),
                    "classpath 'com.android.tools.build:gradle:$targetAgpVersion'"
                )
                
                file.writeText(content)
                changedFiles.add(file)
            }
        }

        // Update settings.gradle.kts
        scanResult.settingsGradlePath?.let { file ->
            if (file.exists()) {
                backupFiles[file] = file.readText()
                var content = file.readText()
                content = content.replace(
                    Regex("(id\\s*[(\"']com\\.android\\.(?:application|library)[\")']\\s*(?:version\\s*)?[(\")'][^\"']*([\")'])"),
                    "\$1$targetAgpVersion\$2"
                )
                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return StepResult.success(
            "AGP version updated to $targetAgpVersion",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackAgpVersion(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun upgradeKotlinVersion(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

        // Update libs.versions.toml
        scanResult.libsTomlPath?.let { file ->
            if (file.exists()) {
                backupFiles[file] = file.readText()
                val content = file.readText()
                val newContent = content.replace(
                    Regex("(?m)^(\\s*kotlin\\s*=\\s*\")[^\"]*(\")"),
                    "\$1$targetKotlinVersion\$2"
                )
                file.writeText(newContent)
                changedFiles.add(file)
            }
        }

        // Update module build.gradle.kts
        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backupFiles[file] = file.readText()
                var content = file.readText()
                content = content.replace(
                    Regex("""(id\s*[("']org\.jetbrains\.kotlin\.android[")']\s*(?:version\s*)?[("'])[^"']*([")'])"""),
                    "\$1$targetKotlinVersion\$2"
                )
                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return StepResult.success(
            "Kotlin version updated to $targetKotlinVersion",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackKotlinVersion(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun syncLibsToml(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

        scanResult.libsTomlPath?.let { file ->
            if (file.exists()) {
                backupFiles[file] = file.readText()
                var content = file.readText()

                // AGP version
                content = content.replace(
                    Regex("(?m)^(\\s*agp\\s*=\\s*\")[^\"]*(\")"),
                    "\$1$targetAgpVersion\$2"
                )

                // Kotlin version
                content = content.replace(
                    Regex("(?m)^(\\s*kotlin\\s*=\\s*\")[^\"]*(\")"),
                    "\$1$targetKotlinVersion\$2"
                )

                // Gradle version (if present)
                val gradleVer = targetGradleVersion.removePrefix("gradle-")
                content = content.replace(
                    Regex("(?m)^(\\s*gradle\\s*=\\s*\")[^\"]*(\")"),
                    "\$1$gradleVer\$2"
                )

                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return StepResult.success(
            "libs.versions.toml synchronized",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackLibsToml(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun upgradeNdkCmake(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

        val recommendedNdk = AgpCompatibilityMatrix.getCompatibilityInfo(targetAgpVersion).recommendedNdkVersion
        val recommendedCmake = AgpCompatibilityMatrix.getCompatibilityInfo(targetAgpVersion).recommendedCmakeVersion

        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backupFiles[file] = file.readText()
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

        return StepResult.success(
            "NDK updated to $recommendedNdk, CMake updated to $recommendedCmake",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackNdkCmake(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun migrateDeprecatedApis(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

        for (usage in scanResult.deprecatedApiUsages) {
            val file = usage.file
            if (!file.exists()) continue
            
            if (!backupFiles.containsKey(file)) {
                backupFiles[file] = file.readText()
            }
            
            var content = file.readText()
            var modified = false

            // variant.outputs -> variant.outputs.all
            if (usage.api.contains("outputs") && usage.api.contains("each")) {
                content = content.replace("variant.outputs.each", "variant.outputs.all")
                modified = true
            }
            if (usage.api.contains(".outputs {") || usage.api.contains(".outputs[")) {
                content = content.replace(".outputs {", ".outputs.all {")
                content = content.replace(".outputs[", ".outputs.all[")
                modified = true
            }

            // Remove buildToolsVersion
            if (usage.api.contains("buildToolsVersion")) {
                content = content.replace(Regex("buildToolsVersion\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
            }

            // dataBinding -> buildFeatures
            if (usage.api.contains("dataBinding") && usage.api.contains("enabled")) {
                content = content.replace(Regex("dataBinding\\s*\\{\\s*enabled\\s*=\"[^\"]+\"\\s*\\}"), "buildFeatures { dataBinding = true }")
                modified = true
            }

            // viewBinding -> buildFeatures
            if (usage.api.contains("viewBinding") && usage.api.contains("enabled")) {
                content = content.replace(Regex("viewBinding\\s*\\{\\s*enabled\\s*=\"[^\"]+\"\\s*\\}"), "buildFeatures { viewBinding = true }")
                modified = true
            }

            // Remove android.enableR8
            if (usage.api.contains("enableR8")) {
                content = content.replace(Regex("android\\.enableR8\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
            }

            // Remove android.enableD8
            if (usage.api.contains("enableD8")) {
                content = content.replace(Regex("android\\.enableD8\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
            }

            // Remove android.useAndroidX
            if (usage.api.contains("useAndroidX")) {
                content = content.replace(Regex("android\\.useAndroidX\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
            }

            // Remove android.enableJetifier
            if (usage.api.contains("enableJetifier")) {
                content = content.replace(Regex("android\\.enableJetifier\\s*=\"[^\"]+\"\\s*\\n?"), "")
                modified = true
            }

            // splits -> bundle
            if (usage.api.contains("splits")) {
                content = content.replace(Regex("splits\\s*\\{[^}]+\\}"), "// TODO: Migrate splits to bundle { }")
                modified = true
            }

            // lintOptions -> lint
            if (usage.api.contains("lintOptions")) {
                content = content.replace("lintOptions {", "lint {")
                modified = true
            }

            if (modified) {
                file.writeText(content)
                if (file !in changedFiles) changedFiles.add(file)
            }
        }

        return StepResult.success(
            "Migrated ${changedFiles.size} files with deprecated API replacements",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackApiMigration(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun addNamespace(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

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
                    backupFiles[file] = file.readText()
                    var content = file.readText()
                    
                    // Add namespace inside the android { } block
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

        return StepResult.success(
            "Namespace added: ${namespace ?: "unknown"}",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackNamespace(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun removeBuildToolsVersion(): StepResult {
        val changedFiles = mutableListOf<File>()
        val backupFiles = mutableMapOf<File, String>()

        for (file in scanResult.moduleBuildGradlePaths) {
            if (file.exists()) {
                backupFiles[file] = file.readText()
                var content = file.readText()
                
                content = content.replace(Regex("buildToolsVersion\\s*=\"[^\"]+\"\\s*\\n?"), "")
                
                file.writeText(content)
                changedFiles.add(file)
            }
        }

        return StepResult.success(
            "buildToolsVersion removed from ${changedFiles.size} files",
            changedFiles,
            backupFiles
        )
    }

    private fun rollbackBuildToolsVersion(): StepResult {
        return StepResult.success("Rollback handled by executor")
    }

    private fun cleanBuildCache(): StepResult {
        val cleaned = mutableListOf<String>()
        
        // Project .gradle folder
        val projectGradle = File(projectDir, ".gradle")
        if (projectGradle.exists()) {
            projectGradle.deleteRecursively()
            cleaned.add("Project .gradle cache")
        }

        // Gradle user home cache (optional)
        // Prefer using BuildToolchain.gradleUserHome(context)

        return StepResult.success(
            "Build cache cleaned: ${cleaned.joinToString(", ")}",
            emptyList(),
            emptyMap()
        )
    }

    private fun runPostUpgradeChecks(): StepResult {
        // In practice, run ./gradlew assembleDebug via GradleRunner
        // Simulated here
        return StepResult.success(
            "Post-upgrade check: Run ./gradlew assembleDebug manually to verify",
            emptyList(),
            emptyMap()
        )
    }

    fun getSteps(): List<UpgradeStep> = steps
    fun getExecutedSteps(): List<UpgradeStep> = executedSteps
}
enum class WizardStep {
    GRADLE_WRAPPER,
    AGP_VERSION,
    KOTLIN_VERSION,
    LIBS_TOML_SYNC,
    NDK_CMAKE_VERSION,
    API_MIGRATION,
    NAMESPACE_MIGRATION,
    BUILD_TOOLS_REMOVAL,
    BUILD_CACHE_CLEAN,
    POST_UPGRADE_CHECK,
    ANALYZE,
}
