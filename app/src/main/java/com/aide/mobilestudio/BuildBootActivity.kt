package com.aide.mobilestudio

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import com.aide.mobilestudio.terminal.TerminalPtySelfTest

/**
 * Launcher entry point.
 *
 * Goes straight to the IDE — no build-tool downloads, no "check what tools
 * are installed" step. Every tool (JDK / Gradle / NDK / CMake / Ninja / LLVM)
 * is provisioned lazily by [BuildProvisioner] the first time a build actually
 * needs it.
 */
class BuildBootActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "BuildBootActivity"
    }

    private var launchedMain = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // adb (BuildBootActivity is the exported launcher entry point):
        //   adb shell am start -n com.aide.mobilestudio/.BuildBootActivity --ez terminal_self_test true
        // Explicit diagnostic only — never runs on a normal launch.
        if (intent.getBooleanExtra("terminal_self_test", false)) {
            intent.removeExtra("terminal_self_test")
            // The self-test exercises the runtime-tools wrappers (mkdir/ls
            // applets) — install first, then run the tests.
            Thread {
                runCatching { installRuntimeTools() }
            }.start()
        }

        // English-only build: no first-run language selection step.
        // Go straight to the IDE; tools are provisioned at build time.
        runLocalMaintenance()
        launchMain()
    }

    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("MissingSuperCall")
    override fun onBackPressed() {
        MobileStudioCrashGuard.safe(this, "BuildBootActivity.onBackPressed") {
            if (launchedMain) {
                MobileStudioCrashGuard.finishSafely(this)
            } else {
                moveTaskToBack(true)
            }
        }
    }


    /**
     * Cheap, LOCAL-only hygiene (no network): versioned native libs, legacy
     * Gradle-home migration, JDK exec permissions + linker wrappers.
     * All network provisioning moved to build time (BuildProvisioner).
     */
    private fun runLocalMaintenance() {
        Thread {
            runCatching { NativeLibSetup.ensureVersionedLibs(this@BuildBootActivity) }
                .onFailure { Log.w(TAG, "native lib setup failed: ${it.message}") }
            runCatching { BuildToolchain.migrateLegacyGradleUserHome(this@BuildBootActivity) }
                .onFailure { Log.w(TAG, "gradle home migration failed: ${it.message}") }
            runCatching { fixJdkPermissions() }
                .onFailure { Log.w(TAG, "jdk permission fix failed: ${it.message}") }
        }.start()
    }

    private fun fixJdkPermissions() {
        val toolchain = ToolchainManager(this)
        for (ver in toolchain.installedVersions(ToolchainManager.Kind.JDK)) {
            val dir = File(toolchain.kindDir(ToolchainManager.Kind.JDK), ver).takeIf { it.exists() } ?: continue
            val home = toolchain.resolveJdkHome(dir) ?: continue

            // Regenerate linker wrappers if format version changed (e.g. LD_PRELOAD fix)
            runCatching {
                JdkDownloader.regenerateLinkerWrappers(home, { msg -> Log.i(TAG, "jdk: $msg") })
            }

            val javaBin = File(home, "bin/java")
            if (javaBin.isFile && !javaBin.canExecute()) {
                javaBin.setExecutable(true, false)
                Log.i(TAG, "jdk: fixed permissions for $ver")
            }
            File(home, "bin").listFiles()?.forEach { f ->
                if (f.isFile && !f.canExecute()) f.setExecutable(true, false)
            }
        }
    }

    /** Only for the explicit terminal_self_test adb entry point. */
    private fun installRuntimeTools() {
        if (RuntimeToolsInstaller.areAllToolsInstalled(this)) {
            Log.i(TAG, "runtime-tools: ok")
            return
        }
        Log.i(TAG, "runtime-tools: installing busybox, curl, rg, git, tar, unzip...")
        RuntimeToolsInstaller.installAll(this) { msg -> Log.i(TAG, "runtime-tools: $msg") }
        Log.i(TAG, "runtime-tools: done")
    }

    private fun launchMain() {
        if (isFinishing || launchedMain) return
        launchedMain = true
        val next = Intent(this, MainActivity::class.java)
        intent.getStringExtra("project_dir")?.let { next.putExtra("project_dir", it) }
        startActivity(next)
        finish()
    }
}

/**
