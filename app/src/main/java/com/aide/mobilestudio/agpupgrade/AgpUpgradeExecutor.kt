package com.aide.mobilestudio.agpupgrade

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Safe AGP upgrade application (backup, transactions, rollback).
 * Stores timestamped backups in the .agp-upgrade-backup/ directory.
 */
class AgpUpgradeExecutor(
    private val projectDir: File,
    private val context: Context,
) {

    private val backupRoot = File(projectDir, ".agp-upgrade-backup")
    private val currentBackupDir: File? = null
    private val executedSteps = mutableListOf<ExecutedStep>()
    private val fileBackups = ConcurrentHashMap<File, String>()

    data class ExecutedStep(
        val stepId: Int,
        val stepName: String,
        val backupFiles: Map<File, String>,
        val changedFiles: List<File>,
        val timestamp: Long = System.currentTimeMillis(),
    )

    data class ExecutionResult(
        val success: Boolean,
        val message: String,
        val backupDir: File?,
        val executedSteps: List<ExecutedStep>,
        val failedStep: ExecutedStep?,
    ) {
        companion object {
            fun success(message: String, backupDir: File, executedSteps: List<ExecutedStep>) =
                ExecutionResult(true, message, backupDir, executedSteps, null)
            fun failure(message: String, backupDir: File?, executedSteps: List<ExecutedStep>, failedStep: ExecutedStep?) =
                ExecutionResult(false, message, backupDir, executedSteps, failedStep)
        }
    }

    init {
        backupRoot.mkdirs()
        // Clean up old backups (older than 30 days)
        cleanOldBackups()
    }

    /**
     * Executes the full upgrade plan (transactional).
     */
    fun executePlan(
        plan: AgpUpgradePlan,
        onStepProgress: (AgpUpgradePlan.UpgradeStep, AgpUpgradePlan.StepResult) -> Unit,
    ): ExecutionResult {
        val timestamp = System.currentTimeMillis()
        val backupDir = File(backupRoot, SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date(timestamp)))
        backupDir.mkdirs()

        val planResult = plan.executeAll { step, result ->
            // Save backup
            if (result.success && result.backupFiles.isNotEmpty()) {
                val executedStep = ExecutedStep(
                    stepId = step.id,
                    stepName = step.name,
                    backupFiles = result.backupFiles,
                    changedFiles = result.changedFiles,
                )
                executedSteps.add(executedStep)
                
                // Save the backup files to the backup directory
                for ((file, content) in result.backupFiles) {
                    saveBackupToDir(backupDir, file, content)
                    fileBackups[file] = content
                }
            }
            onStepProgress(step, result)
        }

        if (planResult.success) {
            // Save backup metadata on success
            saveBackupMetadata(backupDir, planResult.completedSteps)
            return ExecutionResult.success(
                "Upgrade completed successfully. Backup saved to ${backupDir.name}",
                backupDir,
                executedSteps,
            )
        } else {
            // Auto-rollback on failure
            rollbackAll(backupDir)
            val failedExecutedStep = planResult.failedStep?.let { step ->
                ExecutedStep(
                    stepId = step.id,
                    stepName = step.name,
                    backupFiles = emptyMap(),
                    changedFiles = emptyList(),
                    timestamp = System.currentTimeMillis(),
                )
            }
            return ExecutionResult.failure(
                "Upgrade failed at step ${planResult.failedStep?.name}: ${planResult.failedStep?.errorMessage}",
                backupDir,
                executedSteps,
                failedExecutedStep,
            )
        }
    }

    /**
     * Rolls back from a specific step.
     */
    fun rollbackFrom(stepId: Int, backupDir: File, onProgress: (AgpUpgradePlan.UpgradeStep, AgpUpgradePlan.StepResult) -> Unit): List<AgpUpgradePlan.StepResult> {
        val results = mutableListOf<AgpUpgradePlan.StepResult>()
        val toRollback = executedSteps.filter { it.stepId >= stepId }.reversed()

        for (executedStep in toRollback) {
            // Restore from backup
            for ((file, content) in executedStep.backupFiles) {
                if (file.exists()) {
                    file.writeText(content)
                }
            }
            
            executedStep.changedFiles.forEach { file ->
                if (!executedStep.backupFiles.containsKey(file)) {
                    // If there is no backup (newly created file), delete it
                    if (file.exists()) file.delete()
                }
            }

            val result = AgpUpgradePlan.StepResult.success("Rolled back: ${executedStep.stepName}")
            results.add(result)
            onProgress(
                AgpUpgradePlan.UpgradeStep(
                    id = executedStep.stepId,
                    name = executedStep.stepName,
                    description = "",
                    type = AgpUpgradePlan.StepType.GRADLE_WRAPPER,
                    execute = { AgpUpgradePlan.StepResult.success("") },
                    rollback = { AgpUpgradePlan.StepResult.success("") },
                ),
                result
            )
        }

        return results
    }

    /**
     * Full rollback.
     */
    fun rollbackAll(backupDir: File? = null): Boolean {
        val targetBackupDir = backupDir ?: findLatestBackup()
        if (targetBackupDir == null) {
            Log.e("AgpUpgradeExecutor", "No backup found for rollback")
            return false
        }

        // Read the list of files to restore from metadata
        val metadataFile = File(targetBackupDir, "backup_metadata.json")
        if (metadataFile.exists()) {
            // Parse JSON and restore (simple implementation)
            restoreFromBackupDir(targetBackupDir)
        } else {
            // Roll back the executed steps in reverse order
            for (executedStep in executedSteps.reversed()) {
                for ((file, content) in executedStep.backupFiles) {
                    if (file.exists()) {
                        file.writeText(content)
                    }
                }
                executedStep.changedFiles.forEach { file ->
                    if (!executedStep.backupFiles.containsKey(file) && file.exists()) {
                        file.delete()
                    }
                }
            }
        }

        executedSteps.clear()
        return true
    }

    /**
     * Restores from the backup directory.
     */
    private fun restoreFromBackupDir(backupDir: File) {
        val originalProject = File(backupDir, "project")
        if (originalProject.exists()) {
            // Copy the backed-up project files back to their original locations
            copyRecursively(originalProject, projectDir)
        }
    }

    private fun copyRecursively(source: File, target: File) {
        if (source.isDirectory) {
            target.mkdirs()
            source.listFiles()?.forEach { child ->
                copyRecursively(child, File(target, child.name))
            }
        } else {
            target.parentFile?.mkdirs()
            source.copyTo(target, overwrite = true)
        }
    }

    /**
     * Saves a file to the backup directory.
     */
    private fun saveBackupToDir(backupDir: File, file: File, content: String) {
        val relativePath = projectDir.toPath().relativize(file.toPath()).toString()
        val backupFile = File(backupDir, "project/$relativePath")
        backupFile.parentFile?.mkdirs()
        backupFile.writeText(content)
    }

    /**
     * Saves backup metadata.
     */
    private fun saveBackupMetadata(backupDir: File, completedSteps: List<AgpUpgradePlan.UpgradeStep>) {
        val metadata = StringBuilder()
        metadata.appendLine("{")
        metadata.appendLine("  \"timestamp\": ${System.currentTimeMillis()},")
        metadata.appendLine("  \"projectDir\": \"${projectDir.absolutePath}\",")
        metadata.appendLine("  \"steps\": [")
        completedSteps.forEachIndexed { index, step ->
            metadata.appendLine("    {")
            metadata.appendLine("      \"id\": ${step.id},")
            metadata.appendLine("      \"name\": \"${step.name}\",")
            metadata.appendLine("      \"type\": \"${step.type}\",")
            metadata.appendLine("      \"status\": \"${step.status}\"")
            metadata.appendLine("    }${if (index < completedSteps.lastIndex) "," else ""}")
        }
        metadata.appendLine("  ]")
        metadata.appendLine("}")
        
        File(backupDir, "backup_metadata.json").writeText(metadata.toString())
    }

    /**
     * Cleans up backups older than 30 days.
     */
    private fun cleanOldBackups() {
        val cutoffTime = System.currentTimeMillis() - (30L * 24 * 60 * 60 * 1000)
        backupRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
            val dirTime = dir.lastModified()
            if (dirTime < cutoffTime) {
                dir.deleteRecursively()
            }
        }
    }

    /**
     * Finds the most recent backup.
     */
    private fun findLatestBackup(): File? {
        return backupRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.maxByOrNull { it.lastModified() }
    }

    /**
     * Lists backups.
     */
    fun getAvailableBackups(): List<BackupInfo> {
        return backupRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedByDescending { it.lastModified() }
            ?.map { dir ->
                val metadataFile = File(dir, "backup_metadata.json")
                val metadata = if (metadataFile.exists()) metadataFile.readText() else "{}"
                BackupInfo(
                    dir = dir,
                    timestamp = dir.lastModified(),
                    metadata = metadata,
                )
            } ?: emptyList()
    }

    data class BackupInfo(
        val dir: File,
        val timestamp: Long,
        val metadata: String,
    ) {
        val formattedDate: String
            get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp))
    }

    /**
     * Restores to a specific backup.
     */
    fun restoreBackup(backupInfo: BackupInfo): Boolean {
        return try {
            restoreFromBackupDir(backupInfo.dir)
            true
        } catch (e: Exception) {
            Log.e("AgpUpgradeExecutor", "Failed to restore backup", e)
            false
        }
    }

    /**
     * Deletes a backup.
     */
    fun deleteBackup(backupInfo: BackupInfo): Boolean {
        return backupInfo.dir.deleteRecursively()
    }
}