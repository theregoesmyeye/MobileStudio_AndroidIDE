package com.aide.mobilestudio

import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.io.BufferedReader
import java.io.InputStreamReader

// VersionNoticeDialog
//
// Reads /assets/MobileStudioVersion.txt at app start and shows it as a popup.
//
// Source file format (MobileStudioVersion.txt):
//
//    <English>
//    ## 26.6.15 Daisy
//
//    **26.6.15 Daisy** includes the following features:
//
//    - **Gradle** on-device build system
//    - **JDK** built-in Java runtime
//    - **NDK (beta)** C/C++ native build support
//    </English>
//
// Supported markdown:
//    # Heading       large bold heading
//    ## Subheading   medium bold heading
//    **bold**        bold + brighter text
//    - item          bullet point
//    (blank line)    paragraph break
//
// Add to MainActivity.kt onCreate():
//    Handler(Looper.getMainLooper()).postDelayed({
//        VersionNoticeDialog.showIfNeeded(this)
//    }, 400)
object VersionNoticeDialog {

    private const val PREFS        = "ms_version_notice"
    private const val KEY_HIDE_UNTIL = "hide_until"
    private const val ASSET_FILE   = "MobileStudioVersion.txt"
    private const val VERSION_NAME = "26.11.12  ·  Magnolia🌸"
    
    fun showIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() < prefs.getLong(KEY_HIDE_UNTIL, 0L)) return

        val raw      = readAsset(context) ?: defaultContent()
        val body     = parseSection(raw)

        buildAndShow(context, body, prefs)
    }

    // Version notice text comes from the MobileStudioVersion.txt asset; defaultContent() is the fallback when the asset is missing.

    private fun readAsset(context: Context): String? = runCatching {
        context.assets.open(ASSET_FILE).use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
        }
    }.getOrNull()

    private fun parseSection(raw: String): String {
        val tag = "English"
        return Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL)
            .find(raw)?.groupValues?.getOrNull(1)?.trim()
            ?: raw.trim()
    }

    private fun buildAndShow(
        context:  Context,
        body:     String,
        prefs:    SharedPreferences
    ) {
        val dialog = Dialog(context)
        dialog.setCancelable(true)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val density = context.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density + 0.5f).toInt()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(StudioUi.palette.card)
                cornerRadius = px(14).toFloat()
                setStroke(px(1), StudioUi.palette.border)
            }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(18), px(20), px(14))
            background = GradientDrawable().apply {
                setColor(StudioUi.palette.surface2)
                cornerRadii = floatArrayOf(
                    px(14).toFloat(), px(14).toFloat(),
                    px(14).toFloat(), px(14).toFloat(),
                    0f, 0f,
                    0f, 0f
                )
            }
        }

        // Version badge
        header.addView(TextView(context).apply {
            text  = "v$VERSION_NAME"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(StudioUi.palette.success)
            background = GradientDrawable().apply {
                setColor(StudioUi.palette.surface2)
                cornerRadius = px(4).toFloat()
                setStroke(px(1), StudioUi.palette.border)
            }
            setPadding(px(8), px(3), px(8), px(4))
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(10) })

        // Main title
        header.addView(TextView(context).apply {
            text = "What's New"
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
            setTextColor(StudioUi.palette.text)
        })

        // Subtitle
        header.addView(TextView(context).apply {
            text = "MobileStudio Android IDE. What's New"
            textSize = 12f
            setTextColor(StudioUi.palette.muted)
            setPadding(0, px(4), 0, 0)
        })

        card.addView(header, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        fun addDivider() = card.addView(View(context).apply {
            setBackgroundColor(StudioUi.palette.divider)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(1)))

        addDivider()

        val tvBody = TextView(context).apply {
            text = renderMarkdown(body)
            textSize = 13.5f
            setTextColor(StudioUi.palette.textSoft)
            setLineSpacing(px(2).toFloat(), 1.1f)
            setPadding(px(20), px(14), px(20), px(14))
        }

        val screenH    = context.resources.displayMetrics.heightPixels
        val maxScrollH = (screenH * 0.42f).toInt()

        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val bounded = MeasureSpec.makeMeasureSpec(maxScrollH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, bounded)
            }
        }.apply { addView(tvBody) }

        card.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        addDivider()

        val btnArea = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(12), px(16), px(14))
        }

        btnArea.addView(Button(context).apply {
            text     = "Close"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(StudioUi.palette.accent)
                cornerRadius = px(9).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, px(46)
            ).apply { bottomMargin = px(8) }
            setOnClickListener { dialog.dismiss() }
        })

        val suppressRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity     = Gravity.CENTER_VERTICAL
        }

        fun suppressBtn(label: String, days: Long) = Button(context).apply {
            text     = label
            textSize = 11f
            isAllCaps = false
            setTextColor(StudioUi.palette.muted)
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(0, px(38), 1f)
            setOnClickListener {
                prefs.edit()
                    .putLong(KEY_HIDE_UNTIL, System.currentTimeMillis() + days * 86_400_000L)
                    .apply()
                dialog.dismiss()
            }
        }

        fun vSep() = View(context).apply {
            setBackgroundColor(StudioUi.palette.border)
            layoutParams = LinearLayout.LayoutParams(px(1), px(18)).apply {
                gravity = Gravity.CENTER_VERTICAL
                topMargin = px(10)
            }
        }

        suppressRow.addView(suppressBtn("Not today",  1L))
        suppressRow.addView(vSep())
        suppressRow.addView(suppressBtn("3 days",     3L))
        suppressRow.addView(vSep())
        suppressRow.addView(suppressBtn("1 week",     7L))

        btnArea.addView(suppressRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        card.addView(btnArea, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        dialog.setContentView(card)
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.88f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    // Markdown rendering helper
    //
    //  Supported syntax:
    //    # Heading    large text + bold + bright white
    //    ## Subheading medium text + bold + bright white
    //    **text**    bold + bright white
    //    - Bullet      "  •  " bullet
    //    Blank line  paragraph separator

    private fun renderMarkdown(text: String): SpannableStringBuilder {
        val sb = SpannableStringBuilder()

        fun span(start: Int, vararg spans: Any) {
            spans.forEach { sb.setSpan(it, start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }

        fun appendHeading(content: String, sizeMul: Float, colorHex: String = "#DCDFE4") {
            val s = sb.length
            sb.append(content).append("\n")
            span(s,
                StyleSpan(Typeface.BOLD),
                RelativeSizeSpan(sizeMul),
                ForegroundColorSpan(Color.parseColor(colorHex))
            )
        }

        fun appendSubheading(content: String) {
            val s = sb.length
            sb.append(content).append("\n")
            span(s,
                StyleSpan(Typeface.BOLD),
                RelativeSizeSpan(1.05f),
                ForegroundColorSpan(StudioUi.palette.accent)
            )
        }

        fun appendInline(line: String) {
            val boldRx = Regex("""\*\*(.+?)\*\*""")
            var cursor = 0
            for (match in boldRx.findAll(line)) {
                // Plain text before the bold part
                sb.append(line.substring(cursor, match.range.first))
                // **Bold** part
                val s = sb.length
                sb.append(match.groupValues[1])
                span(s,
                    StyleSpan(Typeface.BOLD),
                    ForegroundColorSpan(StudioUi.palette.text)
                )
                cursor = match.range.last + 1
            }
            if (cursor < line.length) sb.append(line.substring(cursor))
        }

        for (raw in text.lines()) {
            val t = raw.trim()
            when {
                t.startsWith("# ") -> appendHeading(t.removePrefix("# "), 1.38f)
                t.startsWith("## ") -> appendHeading(t.removePrefix("## "), 1.18f)
                t.startsWith("### ") -> appendSubheading(t.removePrefix("### "))
                t.startsWith("- ") -> {
                    sb.append("  • ")
                    appendInline(t.removePrefix("- "))
                    sb.append("\n")
                }
                t.isEmpty() -> sb.append("\n")
                else -> { appendInline(t); sb.append("\n") }
            }
        }
        return sb
    }
    
    private fun defaultContent() = """
<English>
## 26.11.12 Magnolia🌸

**MobileStudio 26.11.12 Magnolia🌸** - Advanced Android IDE.

### IDE Shell Improvements (New)

- **New Project** Creates a complete Android project (Gradle wrapper, Manifest, MainActivity, res)
- **Kotlin projects** Auto-generate and open a MainActivity showing "Hello, MobileStudio"
- **Run pipeline** Build -> install APK -> launch app, with stop/rebuild/clean
- **Command Palette** Ctrl+Shift+P to search all commands, keyboard shortcuts
- **Logcat tab** Real logcat output with level filters, pause and copy
- **Status bar** Ln/Col, language, encoding, Git branch and device
- **Themes** Light/Dracula/Monokai/Nord applied instantly across the UI
- **Animations** Drawer, bottom panel and overlay transitions
- **AGP Upgrade Assistant** Real analyze/plan/execute/rollback UI

### Build System

- **Gradle 9.x Support** Now supports the latest Gradle versions including 9.7.0.
- **AGP 9.3.0** Full alignment with the newest Android Gradle Plugin.
- **Windows .EXE Support** Build and run Windows binaries on-device (Box64/Wine).
- **KTS / Groovy** Support for both build.gradle.kts and Groovy formats.
- **NDK 25~28** C/C++ native build support (ARM64).
- **CMake / Ninja** High-performance native build auto-configuration.

### JDK (Java Development Kit)

- **JDK 17 (LTS)** Most stable version for Android development.
- **JDK 21** Recommended for Gradle 8.5+. Fixed download and compatibility issues.
- **JDK 22** Latest Java features available.
- **Standard glibc Integration** Enhanced compatibility and stability for OpenCode (Standard aarch64 build).
- **Fork Loader** Enhanced stability for JDK tools (javac, etc.) on modern Android.

### AI & Terminal

- **OpenCode AI** On-device coding helper. Fixed "Permission denied" errors.
- **Terminal Integration** Now supports the `clear` command and Enter key execution.

### Visual Tools

- **Visual XML Editor** New realistic phone frame, 70% zoom to fit, and bidirectional sync.
- **Live Preview** Real-time XML rendering with auto-save and boundary clamping.
- **Safety Clamping** Components stay safely inside the virtual screen.
</English>
    """.trimIndent()
}