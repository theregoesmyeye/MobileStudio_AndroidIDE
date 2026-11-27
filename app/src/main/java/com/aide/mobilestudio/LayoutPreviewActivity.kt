package com.aide.mobilestudio

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.content.*
import android.graphics.*
import android.graphics.drawable.*
import android.net.Uri
import android.os.Bundle
import android.os.FileObserver
import android.text.InputType
import android.text.SpannableString
import android.text.TextUtils
import android.os.Handler
import android.os.Looper
import android.text.*
import kotlin.math.roundToInt
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.util.Xml
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.toColorInt
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.constraintlayout.widget.ConstraintLayout
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.*
import java.io.File
import java.io.StringReader

/**
 * LayoutPreviewActivity — unified XML preview & editor
 *
 * - Preview: renders XML as real Android widgets (live) + high-quality LayoutLib rendering (background)
 * - Background: assets/smartphone.png (a phone photo the user made) used as the phone frame
 * - Pencil icon: switches to interactive edit mode (move/resize widgets, long-press menu)
 * - Output tab: LayoutLib run log + Copy All button
 */
class LayoutPreviewActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_FILE = "extra_file_path"
        private const val TAG = "LayoutPreview"
        const val REQ_VISUAL_EDIT = 5001

        const val ANCHOR_LEFT = 1; const val ANCHOR_RIGHT = 2
        const val ANCHOR_TOP = 4; const val ANCHOR_BOTTOM = 8

        private const val COLOR_PRIMARY = "#6200EE"
        private const val COLOR_ON_PRIMARY = "#FFFFFF"
        private val CONTAINER_TAGS = setOf(
            "LinearLayout", "FrameLayout", "RelativeLayout", "ConstraintLayout",
            "ScrollView", "HorizontalScrollView", "NestedScrollView", "CoordinatorLayout",
            "CardView", "MaterialCardView", "RadioGroup", "TableLayout", "TableRow",
            "GridLayout", "AppBarLayout", "Toolbar", "TabLayout", "BottomNavigationView"
        )

        fun start(context: Context, file: File) {
            context.startActivity(Intent(context, LayoutPreviewActivity::class.java)
                .putExtra(EXTRA_FILE, file.absolutePath))
        }
    }

    // --- XML node model ---
    private class XmlNode(
        var tagName: String,
        val attrs: LinkedHashMap<String, String> = LinkedHashMap(),
        val children: MutableList<XmlNode> = mutableListOf()
    ) {
        var parent: XmlNode? = null
        var view: View? = null // Holds the rendered view for real-time updates
        var rect = Rect()
        // Natural size (size measured without scaling) — baseline for resizing with scaleX/Y, e.g. checkboxes
        var naturalW = 0
        var naturalH = 0
        val isLayout: Boolean get() = CONTAINER_TAGS.contains(tagName)
        val isRoot: Boolean get() = parent == null
        fun attr(key: String): String? = attrs[key]
        fun setAttr(key: String, value: String?) {
            if (value == null) attrs.remove(key) else attrs[key] = value
        }
        val id: String? get() = attr("android:id")?.removePrefix("@+id/")?.removePrefix("@id/")
        fun depth(): Int {
            var d = 0; var p = parent
            while (p != null) { d++; p = p.parent }
            return d
        }
    }

    private var targetFile: File? = null

    /**
     * Resolves the previewed project's own @dimen/@color/@string references.
     * Built lazily per file and cached, since one preview session usually
     * renders a handful of layouts from the same module.
     */
    private var resResolver: PreviewResourceResolver? = null
    private var resResolverBuilt = false

    /**
     * Every `res/` directory on the way up from [file]. A layout lives at
     * `<module>/src/main/res/layout/x.xml`, but library modules and projects
     * using a non-standard layout put resources elsewhere, so the walk looks
     * for a res directory at each level rather than assuming the depth.
     */
    private fun resRootsFor(file: File): List<File> {
        val roots = LinkedHashSet<File>()
        var dir: File? = file.parentFile
        var up = 0
        while (dir != null && up < 6) {
            File(dir, "src/main/res").takeIf { it.isDirectory }?.let { roots.add(it) }
            // A res directory itself: its parent holds the source set dirs.
            if (dir.name == "res") {
                roots.add(dir)
                dir.parentFile?.listFiles()
                    ?.filter { it.isDirectory && File(it, "res").isDirectory }
                    ?.forEach { roots.add(File(it, "res")) }
            }
            dir = dir.parentFile
            up++
        }
        return roots.toList()
    }

    /** Resolver for [file], or null when the project declares no resources. */
    private fun resolverFor(file: File?): PreviewResourceResolver? {
        // parseDimen/parseColor run once per attribute, so the directory walk
        // must happen exactly once rather than per lookup.
        if (resResolverBuilt) return resResolver
        resResolverBuilt = true
        file ?: return null
        val roots = resRootsFor(file)
        if (roots.isEmpty()) return null
        val dark = (resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return PreviewResourceResolver(roots, dark).also { resResolver = it }
    }

    /**
     * Dereferences a raw attribute value through the project's resources.
     * Returns the original text when it is not a project reference - framework
     * (`@android:...`) and theme (`?attr/...`) values keep flowing to the
     * built-in handling below - and null when a project reference cannot be
     * resolved, so the caller keeps its default.
     */
    private fun resolveRef(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (!text.startsWith("@")) return text
        if (text.startsWith("@android:") || text.startsWith("@null") || text.startsWith("@empty")) {
            return text
        }
        val resolved = resolverFor(targetFile)?.resolve(text) ?: return null
        return resolved.ifEmpty { null }
    }
    private var rootNode: XmlNode? = null
    private var selectedNode: XmlNode? = null
    private var isEditMode = false
    private var previewFile: File? = null

    private lateinit var mainContainer: FrameLayout
    private lateinit var previewImage: ImageView
    /** True once a real (native or LayoutLib) render bitmap was produced. */
    private var hasRenderedBitmap = false
    private lateinit var designCanvas: DesignCanvas
    private lateinit var editToggleBtn: ImageButton
    private lateinit var outputText: TextView
    private lateinit var sourceText: TextView
    private lateinit var phoneFrame: android.graphics.Bitmap
    private var widgetHost: FrameLayout? = null

    // --- Visual editor state ---
    private val undoStack = ArrayDeque<String>()
    private val redoStack = ArrayDeque<String>()
    private var suppressFileObserver = false
    private var fileObserver: FileObserver? = null
    private var widgetPalette: View? = null
    private var editToolbar: View? = null
    private var zoomLabel: TextView? = null
    private var undoBtn: View? = null
    private var redoBtn: View? = null
    private var phoneScreenWidth = 0f
    private var phoneScreenHeight = 0f

    // --- Advanced preview state ---
    private var isDarkTheme = true
    private var deviceSize = "phone" // phone, tablet, foldable
    private var liveSyncEnabled = true
    private var isLandscape = false
    private var minSdkVersion: Int? = null
    private var deviceSkin = "pixel" // pixel, galaxy, iphone, generic

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val filePath = intent.getStringExtra(EXTRA_FILE)
        val file = filePath?.let { File(it) }
        targetFile = filePath?.let { File(it) }

        if (file == null || !file.exists()) {
            showError("File not found.")
            return
        }

        // Read project minSdkVersion
        minSdkVersion = readMinSdkVersion(targetFile)

        when (file.extension.lowercase()) {
            "xml" -> if (isDrawableResource(file)) showDrawablePreview(file) else showXmlPreview(file)
            "png", "jpg", "jpeg", "webp", "gif" -> showDrawablePreview(file)
            "kt", "java", "c", "cpp", "h", "hpp" -> showCodeViewer(file)
            else -> showCodeViewer(file)
        }
    }

    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("MissingSuperCall")
    override fun onBackPressed() {
        MobileStudioCrashGuard.finishSafely(this)
    }

    private fun showXmlPreview(file: File) {
        loadPhoneFrameForSkin()

        buildUI()
        loadXmlToNodes()
        renderDesign()
        renderLayoutLibInBackground()
    }

    /**
     * Loads the phone frame image for the device skin.
     * Skins not present in assets/ use a default blank bitmap.
     */
    private fun loadPhoneFrameForSkin() {
        val assetName = when (deviceSkin) {
            "pixel" -> "smartphone.png"
            "galaxy" -> "smartphone_galaxy.png"
            "iphone" -> "smartphone_iphone.png"
            else -> "smartphone.png"
        }
        phoneFrame = try {
            assets.open(assetName).use { BitmapFactory.decodeStream(it) }
                ?: createDefaultPhoneBitmap()
        } catch (e: Exception) {
            Log.e(TAG, "Load $assetName failed", e)
            createDefaultPhoneBitmap()
        }
    }

    private fun createDefaultPhoneBitmap(): Bitmap {
        return Bitmap.createBitmap(719, 1560, Bitmap.Config.ARGB_8888)
    }

    // =========================================================================
    // Main UI
    // =========================================================================

    private fun buildUI() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#1E2227".toColorInt())
        }

        // --- Top bar ---
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(8))
            setBackgroundColor("#21252B".toColorInt())

            addView(TextView(this@LayoutPreviewActivity).apply {
                text = targetFile?.name ?: "Layout"
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })

            // Pencil icon (edit mode toggle)
            editToggleBtn = ImageButton(this@LayoutPreviewActivity).apply {
                setImageResource(android.R.drawable.ic_menu_edit)
                setBackgroundColor(Color.TRANSPARENT)
                setColorFilter(Color.WHITE)
                setOnClickListener { toggleEditMode() }
            }
            addView(editToggleBtn)

            addView(Button(this@LayoutPreviewActivity).apply {
                text = "Save"
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundColor("#1A5C3A".toColorInt())
                setOnClickListener { saveXml() }
            })

            // Theme toggle (light/dark)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = if (isDarkTheme) "🌙 Dark" else "☀️ Light"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    isDarkTheme = !isDarkTheme
                    text = if (isDarkTheme) "🌙 Dark" else "☀️ Light"
                    renderDesign()
                    refreshWidgetPreview()
                }
            })

            // Device size selection
            addView(Button(this@LayoutPreviewActivity).apply {
                text = when (deviceSize) {
                    "phone" -> "📱 Phone"
                    "tablet" -> "📟 Tablet"
                    "foldable" -> "📱📱 Foldable"
                    else -> "📱 Phone"
                }
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    deviceSize = when (deviceSize) {
                        "phone" -> "tablet"
                        "tablet" -> "foldable"
                        else -> "phone"
                    }
                    text = when (deviceSize) {
                        "phone" -> "📱 Phone"
                        "tablet" -> "📟 Tablet"
                        "foldable" -> "📱📱 Foldable"
                        else -> "📱 Phone"
                    }
                    renderDesign()
                    refreshWidgetPreview()
                }
            })

            // Template gallery (create layouts easily without knowing XML)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "🎨 Templates"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { showTemplateGallery() }
            })

            // Layout variants (Variants: land, night, etc.)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "🔀 Variants"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { showLayoutVariantsDialog() }
            })

            // Live sync toggle (real-time source ↔ design sync)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = if (liveSyncEnabled) "🔄 Sync On" else "🔄 Sync Off"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(if (liveSyncEnabled) 0xFF1A5C3A.toInt() else 0xFF2B3140.toInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    liveSyncEnabled = !liveSyncEnabled
                    text = if (liveSyncEnabled) "🔄 Sync On" else "🔄 Sync Off"
                    setBackgroundColor(if (liveSyncEnabled) 0xFF1A5C3A.toInt() else 0xFF2B3140.toInt())
                    Toast.makeText(this@LayoutPreviewActivity,
                        "Live Sync ${if (liveSyncEnabled) "On" else "Off"}",
                        Toast.LENGTH_SHORT).show()
                }
            })

            // Manual sync button (source → design)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "↻ Sync → Design"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { syncSourceToDesign() }
            })

            // Screen rotation toggle
            addView(Button(this@LayoutPreviewActivity).apply {
                text = if (isLandscape) "🔁 Landscape" else "🔁 Portrait"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    isLandscape = !isLandscape
                    text = if (isLandscape) "🔁 Landscape" else "🔁 Portrait"
                    renderDesign()
                    refreshWidgetPreview()
                    Toast.makeText(this@LayoutPreviewActivity,
                        "Rotation: ${if (isLandscape) "Landscape" else "Portrait"}",
                        Toast.LENGTH_SHORT).show()
                }
            })

            // DPI (density) selector — changes real Android density metrics
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "DPI ${(previewDensity * 160).toInt()}"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                val densities = listOf(0.75f, 1f, 1.5f, 2f, 3f)
                setOnClickListener {
                    val idx = densities.indexOf(previewDensity).let { if (it < 0) 1 else it }
                    previewDensity = densities[(idx + 1) % densities.size]
                    text = "DPI ${(previewDensity * 160).toInt()}"
                    renderDesign()
                    refreshWidgetPreview()
                    renderNativePreviewToBitmap()
                }
            })

            // API level selector — affects framework resource resolution
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "API $previewApiLevel"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                val levels = listOf(24, 28, 30, 33, 34, 36)
                setOnClickListener {
                    val idx = levels.indexOf(previewApiLevel).let { if (it < 0) 4 else it }
                    previewApiLevel = levels[(idx + 1) % levels.size]
                    text = "API $previewApiLevel"
                    renderDesign()
                    refreshWidgetPreview()
                    renderNativePreviewToBitmap()
                }
            })

            // Device skin picker (Pixel, Galaxy, iPhone, Generic)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = when (deviceSkin) {
                    "pixel" -> "📱 Pixel"
                    "galaxy" -> "📱 Galaxy"
                    "iphone" -> "📱 iPhone"
                    else -> "📱 Generic"
                }
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    deviceSkin = when (deviceSkin) {
                        "pixel" -> "galaxy"
                        "galaxy" -> "iphone"
                        "iphone" -> "generic"
                        else -> "pixel"
                    }
                    text = when (deviceSkin) {
                        "pixel" -> "📱 Pixel"
                        "galaxy" -> "📱 Galaxy"
                        "iphone" -> "📱 iPhone"
                        else -> "📱 Generic"
                    }
                    loadPhoneFrameForSkin()
                    renderDesign()
                    refreshWidgetPreview()
                    Toast.makeText(this@LayoutPreviewActivity,
                        "Device: $deviceSkin",
                        Toast.LENGTH_SHORT).show()
                }
            })

            // Theme editor (edit primary/background/surface colors)
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "🎨 Theme"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener { showThemeEditor() }
            })
        }
        root.addView(topBar)

        // --- Tab bar (Design, Source, Output) ---
        val tabBar = LinearLayout(this).apply { setBackgroundColor("#1B1F24".toColorInt()) }
        val tabs = listOf("Design", "Source", "Output").mapIndexed { i, label ->
            TextView(this).apply {
                text = label; setPadding(dp(20), dp(10), dp(20), dp(10)); textSize = 12f
                setTextColor(if (i == 0) Color.WHITE else Color.LTGRAY)
                setBackgroundColor(if (i == 0) "#4F8EF7".toColorInt() else Color.TRANSPARENT)
                setOnClickListener { switchTab(i) }
            }.also { tabBar.addView(it) }
        }
        root.addView(tabBar)

        // --- Edit toolbar (shown only in edit mode) ---
        editToolbar = LinearLayout(this).apply {
            tag = "edit_toolbar"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor("#161A20".toColorInt())

            fun makeToolButton(text: String, onClick: () -> Unit): TextView = TextView(this@LayoutPreviewActivity).apply {
                this.text = text
                textSize = 12f
                setTextColor(Color.WHITE)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setBackgroundColor("#2B3140".toColorInt())
                setOnClickListener { onClick() }
            }

            undoBtn = makeToolButton("← Undo") { undoEdit() }
            addView(undoBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

            redoBtn = makeToolButton("Redo →") { redoEdit() }
            addView(redoBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })

            zoomLabel = TextView(this@LayoutPreviewActivity).apply {
                text = "100%"
                textSize = 12f
                setTextColor("#4F8EF7".toColorInt())
                setPadding(dp(8), 0, dp(8), 0)
            }
            addView(zoomLabel, LinearLayout.LayoutParams(0, -2, 1f).apply {
                gravity = Gravity.CENTER
            })

            addView(makeToolButton("Fit") { designCanvas?.resetView() }, LinearLayout.LayoutParams(-2, -2))

            // Design → source sync button
            addView(makeToolButton("↻ → Source") { syncDesignToSource() }, LinearLayout.LayoutParams(-2, -2))
        }
        root.addView(editToolbar)

        // --- Main content area ---
        mainContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        // 1. Design panel (smartphone.png background + real widget preview + edit canvas)
        val designPanel = buildDesignPanel()
        mainContainer.addView(designPanel)

        // 2. Source code viewer
        val sourceView = ScrollView(this).apply {
            tag = "source_scroll"
            visibility = View.GONE
            sourceText = TextView(this@LayoutPreviewActivity).apply {
                tag = "source_text"
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextColor("#C9D1D9".toColorInt())
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setTextIsSelectable(true)
            }
            // Live sync: reflect source edits in the design in real time
            sourceText.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (liveSyncEnabled) {
                        // Reflect immediately without debouncing (suitable for small files)
                        sourceText.postDelayed({ syncSourceToDesign() }, 500)
                    }
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
            addView(sourceText)
        }
        mainContainer.addView(sourceView)

        // 3. Output log (includes Copy All button)
        val outputScroll = buildOutputPanel()
        mainContainer.addView(outputScroll)

        root.addView(mainContainer)
        setContentView(root)

        // Activate Design tab
        switchTab(0)
        // Preload the original file source (for saving the whole file)
        loadXmlToNodes()
    }

    /**
     * Design tab panel: on top of the smartphone.png phone frame
     *  - View mode: real widget rendering (widgetHost) or the LayoutLib rendered image
     *  - Edit mode: preview kept + DesignCanvas overlay (select/resize/rotate/zoom)
     *  - Bottom: widget palette (shown in edit mode)
     */
    private fun buildDesignPanel(): View {
        val dPanel = LinearLayout(this).apply {
            tag = "design_panel"
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor("#0F1218".toColorInt())
        }

        // Left: node tree (component tree)
        val nodeTree = buildNodeTreePanel()
        dPanel.addView(nodeTree, LinearLayout.LayoutParams(dp(220), -1))

        // Right: design canvas + preview
        val designArea = FrameLayout(this).apply {
            setBackgroundColor("#0F1218".toColorInt())

            // Edit canvas (aligned to the smartphone screen area, transparent background)
            designCanvas = DesignCanvas(this@LayoutPreviewActivity).apply {
                visibility = View.GONE
                onNodeLongPressed = { showNodeMenu(it) }
                onGeometryCommitted = { commitNodeGeometry(it) }
            }

            // Preview (smartphone.png + real widgets + LayoutLib image)
            val screenArea = buildScreenArea(
                this@LayoutPreviewActivity.targetFile ?: return@apply, designCanvas
            )
            addView(screenArea, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))

            // Bottom widget palette (shown only in edit mode)
            widgetPalette = buildWidgetPalette().apply { visibility = View.GONE }
            addView(widgetPalette, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(132),
                Gravity.BOTTOM
            ))
        }
        dPanel.addView(designArea, LinearLayout.LayoutParams(0, -1, 1f))

        return dPanel
    }

    /**
     * Node tree panel (Android Studio Component Tree style).
     * Shows the XML hierarchy as a tree; clicking an item selects/highlights the corresponding node.
     */
    private fun buildNodeTreePanel(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#161A20".toColorInt())
        }

        // Header
        container.addView(TextView(this).apply {
            text = "Component Tree"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(8))
            setBackgroundColor("#21252B".toColorInt())
        })

        // Tree scroll
        val treeScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            setBackgroundColor("#161A20".toColorInt())
        }
        val treeRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        treeScroll.addView(treeRoot)
        container.addView(treeScroll)

        // Refresh button
        container.addView(Button(this).apply {
            text = "Refresh Tree"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor("#2B3140".toColorInt())
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(6); bottomMargin = dp(6)
                gravity = Gravity.CENTER_HORIZONTAL
            }
            setOnClickListener { refreshNodeTree(treeRoot) }
        })

        // Initial rendering
        refreshNodeTree(treeRoot)

        return container
    }

    private fun refreshNodeTree(treeRoot: LinearLayout) {
        treeRoot.removeAllViews()
        val root = rootNode
        if (root == null) {
            treeRoot.addView(TextView(this).apply {
                text = "No nodes"
                textSize = 12f
                setTextColor("#8B949E".toColorInt())
                setPadding(dp(12), dp(12), dp(12), dp(12))
            })
            return
        }
        addNodeTreeItems(treeRoot, root, 0)
    }

    private fun addNodeTreeItems(parent: LinearLayout, node: XmlNode, depth: Int) {
        val isSelected = selectedNode == node

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12 + depth * 12), dp(6), dp(8), dp(6))
            setBackgroundColor(if (isSelected) 0xFF4F8EF7.toInt() else 0xFF161A20.toInt())
            setOnClickListener {
                selectedNode = node
                designCanvas.select(node)
                refreshNodeTree(parent)
                Toast.makeText(this@LayoutPreviewActivity, "<${node.tagName}> selected", Toast.LENGTH_SHORT).show()
            }
        }

        // Depth indicator
        if (depth > 0) {
            row.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(4), dp(4))
                setBackgroundColor("#4F8EF7".toColorInt())
            })
        }

        // Icon + tag name
        val icon = if (node.isLayout) "▭" else "○"
        row.addView(TextView(this).apply {
            text = icon
            textSize = 12f
            setTextColor(if (isSelected) Color.WHITE else "#C9D1D9".toColorInt())
            setPadding(0, 0, dp(4), 0)
        })
        row.addView(TextView(this).apply {
            text = "<${node.tagName}${node.id?.let { " #$it" } ?: ""}"
            textSize = 12f
            setTextColor(if (isSelected) Color.WHITE else "#C9D1D9".toColorInt())
            typeface = Typeface.MONOSPACE
        })

        parent.addView(row)

        // Recurse into child nodes
        node.children.forEach { child ->
            addNodeTreeItems(parent, child, depth + 1)
        }
    }

    /**
     * Computes the screen area of smartphone.png (preserving aspect ratio) and places the real widget preview on top of it.
     * The edit canvas is aligned to the same screen area as an overlay above the preview.
     */
    private fun buildScreenArea(file: File, canvas: DesignCanvas): View {
        val wrapper = FrameLayout(this).apply {
            setBackgroundColor("#0F1218".toColorInt())
        }

        // Phone frame image (keep aspect ratio, center-aligned)
        val imgW = phoneFrame.width.toFloat()
        val imgH = phoneFrame.height.toFloat()

        wrapper.post {
            val availW = wrapper.width.toFloat()
            val availH = wrapper.height.toFloat()
            val scale = minOf(availW / imgW, availH / imgH)
            val phoneW = imgW * scale
            val phoneH = imgH * scale
            val left = (availW - phoneW) / 2f
            val top = (availH - phoneH) / 2f

            val phoneBg = ImageView(this@LayoutPreviewActivity).apply {
                setImageBitmap(phoneFrame)
                scaleType = ImageView.ScaleType.FIT_XY
            }
            wrapper.removeAllViews()
            wrapper.addView(phoneBg, FrameLayout.LayoutParams(
                phoneW.toInt(), phoneH.toInt(), Gravity.TOP or Gravity.LEFT
            ).apply { setMargins(left.toInt(), top.toInt(), 0, 0) })

            // Screen area (top notch / bottom nav margins)
            val statusBarH = (32f * resources.displayMetrics.density)
            val navBarH = (42f * resources.displayMetrics.density)
            val screenW = phoneW
            val screenH = phoneH - statusBarH - navBarH
            val screenLeft = left
            val screenTop = top + statusBarH

            val previewHost = FrameLayout(this@LayoutPreviewActivity)
            previewHost.tag = "widget_host"
            val content = buildLightweightPreviewContent(file)
            previewHost.addView(content, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))

            // LayoutLib rendered image (overwrites on success)
            previewImage = ImageView(this@LayoutPreviewActivity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
                setBackgroundColor(Color.WHITE)
            }
            previewHost.addView(previewImage, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))

            wrapper.addView(previewHost, FrameLayout.LayoutParams(
                screenW.toInt(), screenH.toInt(), Gravity.TOP or Gravity.LEFT
            ).apply { setMargins(screenLeft.toInt(), screenTop.toInt(), 0, 0) })

            // Edit canvas: overlay on the same screen area as the preview
            wrapper.addView(canvas, FrameLayout.LayoutParams(
                screenW.toInt(), screenH.toInt(), Gravity.TOP or Gravity.LEFT
            ).apply { setMargins(screenLeft.toInt(), screenTop.toInt(), 0, 0) })

            widgetHost = previewHost
            phoneScreenWidth = screenW
            phoneScreenHeight = screenH
            renderDesign()
        }
        return wrapper
    }

    private fun toggleEditMode() {
        isEditMode = !isEditMode
        editToggleBtn.setColorFilter(if (isEditMode) "#4F8EF7".toColorInt() else Color.WHITE)

        if (isEditMode) {
            // Enable edit mode
            previewImage.visibility = View.GONE
            designCanvas.visibility = View.VISIBLE
            widgetPalette?.visibility = View.VISIBLE
            editToolbar?.visibility = View.VISIBLE
            loadXmlToNodes()
            renderDesign()
            refreshWidgetPreview() 
            startFileObserver()
        } else {
            // Disable edit mode (preview mode)
            designCanvas.visibility = View.GONE
            widgetPalette?.visibility = View.GONE
            editToolbar?.visibility = View.GONE
            stopFileObserver()
            
            // Request high-quality preview with the latest state
            renderLayoutLibInBackground()
            
            // Keep the lightweight preview if no high-quality image is available
            if (hasRenderedBitmap && previewImage.drawable != null) {
                previewImage.visibility = View.VISIBLE
                widgetHost?.findViewById<ScrollView>(R.id.widget_scroll)?.visibility = View.GONE
            } else {
                previewImage.visibility = View.GONE
                widgetHost?.findViewById<ScrollView>(R.id.widget_scroll)?.visibility = View.VISIBLE
            }
        }
        updateUndoRedoButtons()
    }

    private fun switchTab(index: Int) {
        val designPanel = mainContainer.findViewWithTag<View>("design_panel")
        val sourceView = mainContainer.findViewWithTag<ScrollView>("source_scroll")
        val outputScroll = mainContainer.findViewWithTag<ScrollView>("output_scroll")
        
        designPanel?.visibility = if (index == 0) View.VISIBLE else View.GONE
        sourceView?.visibility = if (index == 1) View.VISIBLE else View.GONE
        outputScroll?.visibility = if (index == 2) View.VISIBLE else View.GONE

        if (index == 0) {
            // Reflect source changes when returning to the Design tab (Source → Design)
            loadXmlToNodes()
            renderDesign()
            refreshWidgetPreview()
        } else if (index == 1) {
            // Reflect the current design state when going to the Source tab (Design → Source)
            val currentRoot = rootNode
            val currentXml = if (currentRoot != null) buildXmlFromNodes(currentRoot, 0) else targetFile?.readText() ?: ""
            applyXmlSyntaxHighlighting(sourceText, currentXml)
        }

        // Update tab button styles
        val tabBar = (mainContainer.parent as? LinearLayout)?.getChildAt(1) as? LinearLayout
        tabBar?.let { highlightTab(it.getChildAt(0).parent as LinearLayout, index) }
    }

    private fun highlightTab(bar: LinearLayout, index: Int) {
        for (i in 0 until bar.childCount) {
            val tv = bar.getChildAt(i) as? TextView ?: continue
            tv.setTextColor(if (i == index) Color.WHITE else Color.LTGRAY)
            tv.setBackgroundColor(if (i == index) "#4F8EF7".toColorInt() else Color.TRANSPARENT)
        }
    }

    // =========================================================================
    // Bidirectional source ↔ design sync
    // =========================================================================

    /**
     * Parses the source code and reflects it in the design preview (Source → Design).
     * Called from the manual sync button or live sync after editing in the Source tab.
     */
    private fun syncSourceToDesign() {
        val xml = sourceText.text.toString()
        if (xml.isBlank()) {
            Toast.makeText(this, "Source is empty.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            // Parse directly from memory without temporarily updating the file
            val newRoot = parseXmlToNodes(xml)
            if (newRoot == null) {
                Toast.makeText(this, "XML parse failed - cannot update design",
                    Toast.LENGTH_SHORT).show()
                return
            }
            rootNode = newRoot
            // Persist the edited source immediately so the file (and any other
            // open editor) sees the same XML, then re-render everything.
            suppressFileObserver = true
            targetFile?.writeText(xml)
            suppressFileObserver = false
            renderDesign()
            refreshWidgetPreview()
            renderNativePreviewToBitmap()
            Toast.makeText(this, "Source → Design synced", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e(TAG, "syncSourceToDesign error", e)
            Toast.makeText(this, "Sync error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Reflects the design state back into source code (Design → Source).
     * Generates XML from the current rootNode and shows it in the source view.
     */
    private fun syncDesignToSource() {
        val currentRoot = rootNode
        if (currentRoot == null) return
        val xml = buildXmlFromNodes(currentRoot, 0)
        applyXmlSyntaxHighlighting(sourceText, xml)
        Toast.makeText(this, "Design → Source synced", Toast.LENGTH_SHORT).show()
    }

    /**
     * Applies simple syntax highlighting to the XML source (tags, attributes, values, comments).
     * Called when the source is shown in the source view.
     */
    private fun applyXmlSyntaxHighlighting(textView: TextView, xml: String) {
        val spannable = SpannableString(xml)
        val tagColor = 0xFF4F8EF7.toInt()      // Blue - tags
        val attrColor = 0xFF9B5DE5.toInt()     // Purple - attribute names
        val valColor = 0xFF00C853.toInt()      // Green - attribute values
        val commentColor = 0xFF8B949E.toInt()  // Gray - comments

        // Tag highlighting: <tagname>
        val tagRegex = Regex("<(/)?(\\w+[\\w.-]*)")
        for (match in tagRegex.findAll(xml)) {
            spannable.setSpan(android.text.style.ForegroundColorSpan(tagColor),
                match.range.first, match.range.last + 1,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        // Attribute name: name="
        val attrRegex = Regex("(\\w+):?(\\w+)=\"")
        for (match in attrRegex.findAll(xml)) {
            val attrName = match.groupValues[0].removeSuffix("=\"")
            val nameEnd = match.range.first + attrName.length
            spannable.setSpan(android.text.style.ForegroundColorSpan(attrColor),
                match.range.first, nameEnd,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        // Attribute value: "value"
        val valRegex = Regex("\"([^\"]*)\"")
        for (match in valRegex.findAll(xml)) {
            spannable.setSpan(android.text.style.ForegroundColorSpan(valColor),
                match.range.first, match.range.last + 1,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        // Comment: <!-- ... -->
        val commentRegex = Regex("<!--.*?-->")
        for (match in commentRegex.findAll(xml)) {
            spannable.setSpan(android.text.style.ForegroundColorSpan(commentColor),
                match.range.first, match.range.last + 1,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        textView.setText(spannable, android.widget.TextView.BufferType.SPANNABLE)
    }

    // =========================================================================
    // Real widget rendering (lightweight, works without LayoutLib)
    // =========================================================================

    private fun buildLightweightPreviewContent(file: File): View {
        val scrollView = ScrollView(this).apply {
            id = R.id.widget_scroll
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(if (isDarkTheme) "#0F1218".toColorInt() else Color.WHITE)
        }
        try {
            val rootView = parseAndBuildView(file.readText())
            if (rootView != null) {
                scrollView.addView(
                    rootView,
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
            } else {
                scrollView.addView(makeFallbackView("XML parse failed: no root element"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "lightweight XML render error", e)
            scrollView.addView(makeFallbackView("Render error: ${e.message}"))
        }
        return scrollView
    }

    private fun parseAndBuildView(xmlContent: String): View? {
        return try {
            val parser = Xml.newPullParser()
            parser.setInput(xmlContent.reader())
            var event = parser.eventType
            while (event != XmlPullParser.START_TAG && event != XmlPullParser.END_DOCUMENT) {
                event = parser.next()
            }
            if (event == XmlPullParser.END_DOCUMENT) return null
            buildViewFromParser(parser)
        } catch (e: Exception) {
            Log.e(TAG, "parseAndBuildView error", e)
            null
        }
    }

    private fun buildViewFromParser(parser: XmlPullParser): View? {
        val tag = parser.name ?: return null
        val attrs = collectAttrs(parser)
        return if (isLayoutTag(tag)) {
            buildLayoutView(tag, attrs, parser)
        } else {
            val v = buildWidgetView(tag, attrs)
            consumeUntilEndTag(parser, tag)
            v
        }
    }

    private fun collectAttrs(parser: XmlPullParser): Map<String, String> {
        val attrs = mutableMapOf<String, String>()
        for (i in 0 until parser.attributeCount) {
            val prefix = parser.getAttributePrefix(i)
            val local = parser.getAttributeName(i)
            val value = parser.getAttributeValue(i) ?: continue
            val name = if (prefix.isNullOrEmpty()) local else "$prefix:$local"
            attrs[name] = value
            // Also store the bare local name so attribute helpers that look up
            // e.g. attrs["text"] work with real Android XML (android:text).
            if (!prefix.isNullOrEmpty() && !attrs.containsKey(local)) attrs[local] = value
        }
        return attrs
    }

    private fun consumeUntilEndTag(parser: XmlPullParser, tag: String) {
        var event = parser.next()
        var depth = 1
        while (event != XmlPullParser.END_DOCUMENT && depth > 0) {
            when (event) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> {
                    depth--
                    if (depth == 0 && parser.name == tag) return
                }
            }
            event = parser.next()
        }
    }

    // =========================================================================
    // Build layout container
    // =========================================================================

    private fun buildLayoutView(tag: String, attrs: Map<String, String>, parser: XmlPullParser): ViewGroup {
        val container: ViewGroup = createContainerForTag(tag, attrs)
        applyCommonAttrs(container, attrs)
        applyContainerAttrs(container, attrs, tag)

        var event = parser.next()
        while (!(event == XmlPullParser.END_TAG && parser.name == tag)) {
            if (event == XmlPullParser.START_TAG) {
                val childTag = parser.name ?: ""
                val childAttrs = collectAttrs(parser)
                val child: View? = if (isLayoutTag(childTag)) {
                    buildLayoutView(childTag, childAttrs, parser)
                } else {
                    val w = buildWidgetView(childTag, childAttrs)
                    consumeUntilEndTag(parser, childTag)
                    w
                }
                child?.let {
                    try {
                        applyChildLayoutParams(container, it, childAttrs)
                        container.addView(it)
                    } catch (e: Exception) {
                        Log.w(TAG, "addView failed: $childTag (${e.message})")
                    }
                }
            }
            if (event == XmlPullParser.END_DOCUMENT) break
            event = parser.next()
        }
        return container
    }

    private fun createContainerForTag(tag: String, attrs: Map<String, String>): ViewGroup {
        val low = tag.lowercase()
        return when {
            low.endsWith("radiogroup") -> RadioGroup(this).apply {
                orientation = if (attrs["orientation"]?.lowercase() == "horizontal")
                    LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            low.endsWith("linearlayout") -> LinearLayout(this).apply {
                orientation = if (attrs["orientation"]?.lowercase() == "horizontal")
                    LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            low.endsWith("tablelayout") -> LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            low.endsWith("tablerow") -> LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            low.endsWith("gridlayout") -> LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            low.endsWith("nestedscrollview") || low.endsWith("scrollview") -> ScrollView(this)
            low.endsWith("horizontalscrollview") -> HorizontalScrollView(this)
            low.contains("toolbar") -> LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(COLOR_PRIMARY.toColorInt())
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
                minimumHeight = dp(56)
            }
            low.contains("appbarlayout") -> LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(COLOR_PRIMARY.toColorInt())
                elevation = dp(4f)
            }
            low.contains("tablayout") -> LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(COLOR_PRIMARY.toColorInt())
                minimumHeight = dp(48)
            }
            low.contains("bottomnavigation") -> LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.WHITE)
                elevation = dp(8f)
                minimumHeight = dp(56)
            }
            low.contains("cardview") -> FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(4f)
                }
                elevation = dp(2f)
            }
            low.contains("constraintlayout") -> androidx.constraintlayout.widget.ConstraintLayout(this)
            else -> FrameLayout(this)
        }
    }

    // =========================================================================
    // Build widgets
    // =========================================================================

    private fun buildWidgetView(tag: String, attrs: Map<String, String>): View? {
        val low = tag.lowercase()
        val view: View = when {
            low.endsWith("multiautocompletetextview") -> MultiAutoCompleteTextView(this)
            low.endsWith("autocompletetextview") -> AutoCompleteTextView(this)
            low.endsWith("edittext") -> EditText(this)
            low.endsWith("materialbutton") -> Button(this).apply {
                setBackgroundColor(COLOR_PRIMARY.toColorInt())
                setTextColor(COLOR_ON_PRIMARY.toColorInt())
            }
            low.endsWith("imagebutton") -> ImageButton(this)
            low.endsWith("button") -> Button(this)
            low.endsWith("imageview") -> ImageView(this).apply {
                setBackgroundColor("#E0E0E0".toColorInt())
                minimumWidth = dp(48)
                minimumHeight = dp(48)
            }
            low.endsWith("checkbox") -> CheckBox(this)
            low.endsWith("radiobutton") -> RadioButton(this)
            low.endsWith("togglebutton") -> ToggleButton(this)
            low.endsWith("materialswitch") ||
                    low.endsWith("switchcompat") ||
                    low.endsWith("switch") -> Switch(this)
            low.endsWith("seekbar") -> SeekBar(this)
            low.endsWith("ratingbar") -> RatingBar(this)
            low.endsWith("progressbar") -> {
                val style = attrs["style"]?.lowercase() ?: ""
                if (style.contains("horizontal"))
                    ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                else ProgressBar(this)
            }
            low.endsWith("spinner") -> Spinner(this).apply {
                adapter = ArrayAdapter(
                    this@LayoutPreviewActivity,
                    R.layout.spinner_dark_item,
                    listOf(attrs["text"] ?: "Item 1", "Item 2", "Item 3")
                ).also { it.setDropDownViewResource(R.layout.spinner_dark_dropdown_item) }
            }
            low.endsWith("numberpicker") -> NumberPicker(this).apply { minValue = 0; maxValue = 10 }
            low.endsWith("searchview") -> SearchView(this).apply {
                queryHint = attrs["queryHint"] ?: attrs["hint"] ?: "Search"
            }
            low.endsWith("chronometer") -> Chronometer(this)
            low.endsWith("analogclock") -> @Suppress("DEPRECATION") AnalogClock(this)
            low.endsWith("space") -> Space(this)
            low.endsWith("webview") -> placeholderBox("WebView", "#FFE0B2")
            low.endsWith("videoview") ||
                    low.endsWith("surfaceview") ||
                    low.endsWith("textureview") -> placeholderBox(tag.substringAfterLast('.'), "#212121")
            low.endsWith("recyclerview") ||
                    low.endsWith("listview") ||
                    low.endsWith("gridview") -> placeholderBox(tag.substringAfterLast('.'), "#F5F5F5")
            low == "view" -> View(this).apply {
                if (attrs["background"] == null) setBackgroundColor("#BDBDBD".toColorInt())
            }
            else -> TextView(this).apply {
                text = attrs["text"] ?: tag.substringAfterLast('.')
            }
        }
        applyCommonAttrs(view, attrs)
        applyTextAttrs(view, attrs)
        applyImageAttrs(view, attrs)
        applyCheckableAttrs(view, attrs)
        applyProgressAttrs(view, attrs)
        return view
    }

    private fun placeholderBox(label: String, bg: String): View {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(bg.toColorInt())
            minimumWidth = dp(120)
            minimumHeight = dp(80)
        }
        frame.addView(TextView(this).apply {
            text = label
            setTextColor(Color.DKGRAY)
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        })
        return frame
    }

    // =========================================================================
    // Apply attributes
    // =========================================================================

    private fun applyCommonAttrs(v: View, attrs: Map<String, String>) {
        attrs["background"]?.let { raw ->
            parseColor(raw)?.let { v.setBackgroundColor(it) }
        }
        attrs["backgroundTint"]?.let { raw ->
            parseColor(raw)?.let { v.background?.setColorFilter(it, PorterDuff.Mode.SRC_IN) }
        }
        applyPadding(v, attrs)
        attrs["visibility"]?.let {
            v.visibility = when (it.lowercase()) {
                "gone" -> View.GONE
                "invisible" -> View.INVISIBLE
                else -> View.VISIBLE
            }
        }
        attrs["alpha"]?.toFloatOrNull()?.let { v.alpha = it }
        attrs["rotation"]?.toFloatOrNull()?.let { v.rotation = it }
        attrs["scaleX"]?.toFloatOrNull()?.let { v.scaleX = it }
            ?: attrs["android:scaleX"]?.toFloatOrNull()?.let { v.scaleX = it }
        attrs["scaleY"]?.toFloatOrNull()?.let { v.scaleY = it }
            ?: attrs["android:scaleY"]?.toFloatOrNull()?.let { v.scaleY = it }
        parseDimen(attrs["elevation"])?.let { v.elevation = it }
        attrs["enabled"]?.let { v.isEnabled = it.equals("true", true) }
        attrs["clickable"]?.let { v.isClickable = it.equals("true", true) }
        attrs["focusable"]?.let { v.isFocusable = it.equals("true", true) }
        parseDimen(attrs["minWidth"])?.let { v.minimumWidth = it.toInt() }
        parseDimen(attrs["minHeight"])?.let { v.minimumHeight = it.toInt() }
        attrs["contentDescription"]?.let { v.contentDescription = it }
        attrs["gravity"]?.let { applyGravity(v, it) }
    }

    private fun applyPadding(v: View, attrs: Map<String, String>) {
        val all = parseDimen(attrs["padding"])?.toInt()
        var l = all ?: v.paddingLeft
        var t = all ?: v.paddingTop
        var r = all ?: v.paddingRight
        var b = all ?: v.paddingBottom
        parseDimen(attrs["paddingLeft"])?.toInt()?.let { l = it }
        parseDimen(attrs["paddingStart"])?.toInt()?.let { l = it }
        parseDimen(attrs["paddingTop"])?.toInt()?.let { t = it }
        parseDimen(attrs["paddingRight"])?.toInt()?.let { r = it }
        parseDimen(attrs["paddingEnd"])?.toInt()?.let { r = it }
        parseDimen(attrs["paddingBottom"])?.toInt()?.let { b = it }
        parseDimen(attrs["paddingHorizontal"])?.toInt()?.let { l = it; r = it }
        parseDimen(attrs["paddingVertical"])?.toInt()?.let { t = it; b = it }
        v.setPadding(l, t, r, b)
    }

    private fun applyGravity(v: View, raw: String) {
        val g = parseGravity(raw)
        when (v) {
            is TextView -> v.gravity = g
            is LinearLayout -> v.gravity = g
            is FrameLayout -> v.foregroundGravity = g
        }
    }

    private fun applyContainerAttrs(c: ViewGroup, attrs: Map<String, String>, tag: String) {
        if (c is LinearLayout) {
            attrs["orientation"]?.let {
                c.orientation = if (it.lowercase() == "horizontal")
                    LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            }
            attrs["weightSum"]?.toFloatOrNull()?.let { c.weightSum = it }
            attrs["baselineAligned"]?.let { c.isBaselineAligned = it.equals("true", true) }
        }
        if (tag.lowercase().contains("card")) {
            val radius = parseDimen(attrs["cardCornerRadius"]) ?: parseDimen(attrs["cornerRadius"])
            val elev = parseDimen(attrs["cardElevation"])
            val cardBg = parseColor(attrs["cardBackgroundColor"])
            if (radius != null || cardBg != null) {
                val drawable = GradientDrawable().apply {
                    setColor(cardBg ?: Color.WHITE)
                    cornerRadius = radius ?: dp(4f)
                }
                c.background = drawable
            }
            elev?.let { c.elevation = it }
        }
    }

    private fun applyTextAttrs(v: View, attrs: Map<String, String>) {
        if (v !is TextView) return
        // @string/... resolves through the project's res/values; anything else
        // is left exactly as written (the helper returns the input verbatim).
        attrs["text"]?.let { v.text = unescape(resolveRef(it) ?: it) }
        attrs["hint"]?.let { v.hint = unescape(resolveRef(it) ?: it) }
        parseDimen(attrs["textSize"])?.let {
            v.setTextSize(TypedValue.COMPLEX_UNIT_PX, it)
        }
        parseColor(attrs["textColor"])?.let { v.setTextColor(it) }
        parseColor(attrs["textColorHint"])?.let { v.setHintTextColor(it) }
        attrs["textStyle"]?.let { style ->
            val flags = style.split('|').fold(Typeface.NORMAL) { acc, s ->
                acc or when (s.trim().lowercase()) {
                    "bold" -> Typeface.BOLD
                    "italic" -> Typeface.ITALIC
                    "bold_italic", "bolditalic" -> Typeface.BOLD_ITALIC
                    else -> Typeface.NORMAL
                }
            }
            v.setTypeface(v.typeface, flags)
        }
        attrs["fontFamily"]?.let { fam ->
            val tf = when (fam.lowercase()) {
                "monospace", "sans-serif-monospace" -> Typeface.MONOSPACE
                "serif" -> Typeface.SERIF
                "sans-serif", "sans" -> Typeface.SANS_SERIF
                else -> null
            }
            tf?.let { v.typeface = it }
        }
        attrs["textAllCaps"]?.let { v.isAllCaps = it.equals("true", true) }
        attrs["letterSpacing"]?.toFloatOrNull()?.let { v.letterSpacing = it }
        attrs["lineSpacingMultiplier"]?.toFloatOrNull()?.let {
            v.setLineSpacing(v.lineSpacingExtra, it)
        }
        parseDimen(attrs["lineSpacingExtra"])?.let {
            v.setLineSpacing(it, v.lineSpacingMultiplier)
        }
        attrs["maxLines"]?.toIntOrNull()?.let { v.maxLines = it }
        attrs["lines"]?.toIntOrNull()?.let { v.setLines(it) }
        attrs["minLines"]?.toIntOrNull()?.let { v.minLines = it }
        attrs["singleLine"]?.let { if (it.equals("true", true)) v.setSingleLine() }
        attrs["ellipsize"]?.let {
            v.ellipsize = when (it.lowercase()) {
                "start" -> TextUtils.TruncateAt.START
                "middle" -> TextUtils.TruncateAt.MIDDLE
                "end" -> TextUtils.TruncateAt.END
                "marquee" -> TextUtils.TruncateAt.MARQUEE
                else -> null
            }
        }
        attrs["inputType"]?.let { v.inputType = parseInputType(it) }
        parseDimen(attrs["drawablePadding"])?.toInt()?.let { v.compoundDrawablePadding = it }
    }

    private fun parseInputType(raw: String): Int {
        var type = InputType.TYPE_CLASS_TEXT
        raw.split('|').forEach {
            type = type or when (it.trim().lowercase()) {
                "textpassword" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                "numberpassword" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                "number" -> InputType.TYPE_CLASS_NUMBER
                "numberdecimal" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                "numbersigned" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                "phone" -> InputType.TYPE_CLASS_PHONE
                "datetime" -> InputType.TYPE_CLASS_DATETIME
                "date" -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
                "time" -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
                "textemailaddress" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                "texturi" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                "textmultiline" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                "textcapsentences" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                "textcapwords" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                "textcapcharacters" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                else -> 0
            }
        }
        return type
    }

    private fun applyImageAttrs(v: View, attrs: Map<String, String>) {
        if (v !is ImageView) return
        val hasSrc = attrs["src"] != null || attrs["srcCompat"] != null
        if (hasSrc && v.drawable == null) {
            v.setImageDrawable(ColorDrawable("#90CAF9".toColorInt()))
        }
        parseColor(attrs["tint"])?.let {
            v.setColorFilter(it, PorterDuff.Mode.SRC_IN)
        }
        attrs["scaleType"]?.let {
            val st = when (it.lowercase()) {
                "center" -> ImageView.ScaleType.CENTER
                "centercrop" -> ImageView.ScaleType.CENTER_CROP
                "centerinside" -> ImageView.ScaleType.CENTER_INSIDE
                "fitcenter" -> ImageView.ScaleType.FIT_CENTER
                "fitstart" -> ImageView.ScaleType.FIT_START
                "fitend" -> ImageView.ScaleType.FIT_END
                "fitxy" -> ImageView.ScaleType.FIT_XY
                "matrix" -> ImageView.ScaleType.MATRIX
                else -> null
            }
            st?.let { v.scaleType = it }
        }
    }

    private fun applyCheckableAttrs(v: View, attrs: Map<String, String>) {
        attrs["checked"]?.let { raw ->
            val c = raw.equals("true", true)
            when (v) {
                is CompoundButton -> v.isChecked = c
                is ToggleButton -> v.isChecked = c
            }
        }
    }

    private fun applyProgressAttrs(v: View, attrs: Map<String, String>) {
        when (v) {
            is RatingBar -> {
                attrs["numStars"]?.toIntOrNull()?.let { v.numStars = it }
                attrs["rating"]?.toFloatOrNull()?.let { v.rating = it }
                attrs["stepSize"]?.toFloatOrNull()?.let { v.stepSize = it }
                attrs["isIndicator"]?.let { v.setIsIndicator(it.equals("true", true)) }
            }
            is SeekBar -> {
                attrs["max"]?.toIntOrNull()?.let { v.max = it }
                attrs["progress"]?.toIntOrNull()?.let { v.progress = it }
            }
            is ProgressBar -> {
                attrs["max"]?.toIntOrNull()?.let { v.max = it }
                attrs["progress"]?.toIntOrNull()?.let { v.progress = it }
                attrs["indeterminate"]?.let { v.isIndeterminate = it.equals("true", true) }
            }
        }
    }

    private fun applyChildLayoutParams(parent: ViewGroup, child: View, attrs: Map<String, String>) {
        val width = parseSize(attrs["layout_width"], ViewGroup.LayoutParams.WRAP_CONTENT)
        val height = parseSize(attrs["layout_height"], ViewGroup.LayoutParams.WRAP_CONTENT)
        val lp: ViewGroup.LayoutParams = when (parent) {
            is LinearLayout -> {
                val weight = attrs["layout_weight"]?.toFloatOrNull() ?: 0f
                LinearLayout.LayoutParams(width, height, weight).also { p ->
                    attrs["layout_gravity"]?.let { p.gravity = parseGravity(it) }
                }
            }
            is FrameLayout -> FrameLayout.LayoutParams(width, height).also { p ->
                attrs["layout_gravity"]?.let { p.gravity = parseGravity(it) }
            }
            is ConstraintLayout -> {
                ConstraintLayout.LayoutParams(width, height).also { p ->
                    applyConstraintLayoutParams(p, attrs)
                }
            }
            else -> ViewGroup.MarginLayoutParams(width, height)
        }
        if (lp is ViewGroup.MarginLayoutParams) applyMargins(lp, attrs)
        child.layoutParams = lp
    }

    /**
     * Parses ConstraintLayout constraint attributes and applies them to ConstraintLayout.LayoutParams.
     * Supported: toTopOf/toBottomOf/toLeftOf/toRightOf/toStartOf/toEndOf,
     * horizontal/vertical_bias, dimension ratio, gone margin.
     */
    private fun applyConstraintLayoutParams(p: ConstraintLayout.LayoutParams, attrs: Map<String, String>) {
        // Top constraints
        attrs["layout_constraintTop_toTopOf"]?.let { p.topToTop = resolveConstraintId(it) }
        attrs["layout_constraintTop_toBottomOf"]?.let { p.topToBottom = resolveConstraintId(it) }
        // Bottom constraints
        attrs["layout_constraintBottom_toTopOf"]?.let { p.bottomToTop = resolveConstraintId(it) }
        attrs["layout_constraintBottom_toBottomOf"]?.let { p.bottomToBottom = resolveConstraintId(it) }
        // Left/Start constraints
        attrs["layout_constraintLeft_toLeftOf"]?.let { p.leftToLeft = resolveConstraintId(it) }
        attrs["layout_constraintLeft_toRightOf"]?.let { p.leftToRight = resolveConstraintId(it) }
        attrs["layout_constraintStart_toStartOf"]?.let { p.startToStart = resolveConstraintId(it) }
        attrs["layout_constraintStart_toEndOf"]?.let { p.startToEnd = resolveConstraintId(it) }
        // Right/End constraints
        attrs["layout_constraintRight_toLeftOf"]?.let { p.rightToLeft = resolveConstraintId(it) }
        attrs["layout_constraintRight_toRightOf"]?.let { p.rightToRight = resolveConstraintId(it) }
        attrs["layout_constraintEnd_toStartOf"]?.let { p.endToStart = resolveConstraintId(it) }
        attrs["layout_constraintEnd_toEndOf"]?.let { p.endToEnd = resolveConstraintId(it) }
        // Baseline
        attrs["layout_constraintBaseline_toBaselineOf"]?.let { p.baselineToBaseline = resolveConstraintId(it) }
        // Bias
        attrs["layout_constraintHorizontal_bias"]?.toFloatOrNull()?.let { p.horizontalBias = it }
        attrs["layout_constraintVertical_bias"]?.toFloatOrNull()?.let { p.verticalBias = it }
        // Dimension
        attrs["layout_constraintWidth"]?.let {
            when (it.lowercase()) {
                "wrap_content" -> p.width = ConstraintLayout.LayoutParams.WRAP_CONTENT
                "match_parent", "0dp", "match_constraint" -> p.width = ConstraintLayout.LayoutParams.MATCH_CONSTRAINT
                else -> parseDimen(it)?.toInt()?.let { p.width = it }
            }
        }
        attrs["layout_constraintHeight"]?.let {
            when (it.lowercase()) {
                "wrap_content" -> p.height = ConstraintLayout.LayoutParams.WRAP_CONTENT
                "match_parent", "0dp", "match_constraint" -> p.height = ConstraintLayout.LayoutParams.MATCH_CONSTRAINT
                else -> parseDimen(it)?.toInt()?.let { p.height = it }
            }
        }
        // Gone margins
        attrs["layout_goneMarginTop"]?.toFloatOrNull()?.let { p.goneTopMargin = it.toInt() }
        attrs["layout_goneMarginBottom"]?.toFloatOrNull()?.let { p.goneBottomMargin = it.toInt() }
        attrs["layout_goneMarginLeft"]?.toFloatOrNull()?.let { p.goneLeftMargin = it.toInt() }
        attrs["layout_goneMarginRight"]?.toFloatOrNull()?.let { p.goneRightMargin = it.toInt() }
        attrs["layout_goneMarginStart"]?.toFloatOrNull()?.let { p.goneStartMargin = it.toInt() }
        attrs["layout_goneMarginEnd"]?.toFloatOrNull()?.let { p.goneEndMargin = it.toInt() }
        // Chains
        attrs["layout_constraintHorizontal_chainStyle"]?.let {
            p.horizontalChainStyle = when (it.lowercase()) {
                "spread" -> ConstraintLayout.LayoutParams.CHAIN_SPREAD
                "spread_inside" -> ConstraintLayout.LayoutParams.CHAIN_SPREAD_INSIDE
                "packed" -> ConstraintLayout.LayoutParams.CHAIN_PACKED
                else -> ConstraintLayout.LayoutParams.CHAIN_SPREAD
            }
        }
        attrs["layout_constraintVertical_chainStyle"]?.let {
            p.verticalChainStyle = when (it.lowercase()) {
                "spread" -> ConstraintLayout.LayoutParams.CHAIN_SPREAD
                "spread_inside" -> ConstraintLayout.LayoutParams.CHAIN_SPREAD_INSIDE
                "packed" -> ConstraintLayout.LayoutParams.CHAIN_PACKED
                else -> ConstraintLayout.LayoutParams.CHAIN_SPREAD
            }
        }
        // Weight
        attrs["layout_constraintHorizontal_weight"]?.toFloatOrNull()?.let { p.horizontalWeight = it }
        attrs["layout_constraintVertical_weight"]?.toFloatOrNull()?.let { p.verticalWeight = it }
        // Dimension ratio
        attrs["layout_constraintDimensionRatio"]?.let { p.dimensionRatio = it }
    }

    /**
     * Converts a constraint target ID string ("@+id/foo", "@id/foo", "parent") to a view ID int.
     * Should be replaced by resolveConstraintIdToViewId once the real view ID map is built.
     */
    private fun resolveConstraintId(ref: String?): Int {
        if (ref.isNullOrBlank()) return ConstraintLayout.LayoutParams.UNSET
        val s = ref.trim()
        return when {
            s.equals("parent", ignoreCase = true) -> ConstraintLayout.LayoutParams.PARENT_ID
            s.startsWith("@+id/") || s.startsWith("@id/") -> {
                val idName = s.removePrefix("@+id/").removePrefix("@id/")
                // Real view IDs are mapped in the buildViewTreeRecursive step.
                // Placeholder here: re-determined in applyConstraintLayout after the view is created.
                idName.hashCode().toInt()
            }
            else -> ConstraintLayout.LayoutParams.UNSET
        }
    }

    private fun applyMargins(p: ViewGroup.MarginLayoutParams, attrs: Map<String, String>) {
        parseDimen(attrs["layout_margin"])?.toInt()?.let { p.setMargins(it, it, it, it) }
        parseDimen(attrs["layout_marginLeft"])?.toInt()?.let { p.leftMargin = it }
        parseDimen(attrs["layout_marginStart"])?.toInt()?.let { p.leftMargin = it }
        parseDimen(attrs["layout_marginTop"])?.toInt()?.let { p.topMargin = it }
        parseDimen(attrs["layout_marginRight"])?.toInt()?.let { p.rightMargin = it }
        parseDimen(attrs["layout_marginEnd"])?.toInt()?.let { p.rightMargin = it }
        parseDimen(attrs["layout_marginBottom"])?.toInt()?.let { p.bottomMargin = it }
        parseDimen(attrs["layout_marginHorizontal"])?.toInt()?.let {
            p.leftMargin = it; p.rightMargin = it
        }
        parseDimen(attrs["layout_marginVertical"])?.toInt()?.let {
            p.topMargin = it; p.bottomMargin = it
        }
    }

    private fun isLayoutTag(tag: String): Boolean {
        val low = tag.lowercase()
        return low.endsWith("layout") ||
                low.endsWith("scrollview") ||
                low.endsWith("horizontalscrollview") ||
                low.endsWith("nestedscrollview") ||
                low.endsWith("radiogroup") ||
                low.endsWith("tablerow") ||
                low.endsWith("cardview") ||
                low.contains("toolbar") ||
                low.contains("appbar") ||
                low.contains("tablayout") ||
                low.contains("bottomnavigation")
    }

    private fun parseSize(raw: String?, default: Int): Int {
        if (raw == null) return default
        return when (raw.lowercase()) {
            "match_parent", "fill_parent" -> ViewGroup.LayoutParams.MATCH_PARENT
            "wrap_content" -> ViewGroup.LayoutParams.WRAP_CONTENT
            else -> parseDimen(raw)?.toInt() ?: default
        }
    }

    private fun parseDimen(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        // @dimen/foo and @android:dimen/foo dereference through the project's
        // own res/values before any literal parsing happens.
        val s = resolveRef(raw)?.trim() ?: return null
        val m = resources.displayMetrics
        fun applyUnit(value: Float, unit: Int) = TypedValue.applyDimension(unit, value, m)
        return when {
            s.endsWith("dp") || s.endsWith("dip") ->
                s.dropLast(if (s.endsWith("dip")) 3 else 2).toFloatOrNull()
                    ?.let { applyUnit(it, TypedValue.COMPLEX_UNIT_DIP) }
            s.endsWith("sp") ->
                s.dropLast(2).toFloatOrNull()?.let { applyUnit(it, TypedValue.COMPLEX_UNIT_SP) }
            s.endsWith("px") -> s.dropLast(2).toFloatOrNull()
            s.endsWith("pt") ->
                s.dropLast(2).toFloatOrNull()?.let { applyUnit(it, TypedValue.COMPLEX_UNIT_PT) }
            s.endsWith("mm") ->
                s.dropLast(2).toFloatOrNull()?.let { applyUnit(it, TypedValue.COMPLEX_UNIT_MM) }
            s.endsWith("in") ->
                s.dropLast(2).toFloatOrNull()?.let { applyUnit(it, TypedValue.COMPLEX_UNIT_IN) }
            else -> s.toFloatOrNull()
        }
    }

    private fun parseColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        // @color/foo (including chains like @color/accent -> @color/brand)
        // resolves through the project's res/values first.
        val s = resolveRef(raw)?.trim() ?: return null
        return try {
            when {
                s.startsWith("#") -> s.toColorInt()
                s.startsWith("@android:color/") -> when (s.removePrefix("@android:color/")) {
                    "white" -> Color.WHITE
                    "black" -> Color.BLACK
                    "transparent" -> Color.TRANSPARENT
                    "red" -> Color.RED
                    "green" -> Color.GREEN
                    "blue" -> Color.BLUE
                    "darker_gray" -> Color.DKGRAY
                    "holo_blue_light" -> "#33B5E5".toColorInt()
                    "holo_red_light" -> "#FF4444".toColorInt()
                    "holo_green_light" -> "#99CC00".toColorInt()
                    "holo_orange_light" -> "#FFBB33".toColorInt()
                    else -> null
                }
                else -> null
            }
        } catch (_: Exception) { null }
    }

    private fun parseGravity(raw: String?): Int {
        var g = 0
        raw?.split('|')?.forEach {
            g = g or when (it.trim().lowercase()) {
                "left" -> Gravity.LEFT
                "right" -> Gravity.RIGHT
                "start" -> Gravity.START
                "end" -> Gravity.END
                "top" -> Gravity.TOP
                "bottom" -> Gravity.BOTTOM
                "center" -> Gravity.CENTER
                "center_horizontal" -> Gravity.CENTER_HORIZONTAL
                "center_vertical" -> Gravity.CENTER_VERTICAL
                "fill" -> Gravity.FILL
                "fill_horizontal" -> Gravity.FILL_HORIZONTAL
                "fill_vertical" -> Gravity.FILL_VERTICAL
                "clip_horizontal" -> Gravity.CLIP_HORIZONTAL
                "clip_vertical" -> Gravity.CLIP_VERTICAL
                else -> 0
            }
        }
        return g
    }

    private fun unescape(raw: String): String =
        raw.replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\\"", "\"")
            .replace("\\'", "'")

    // =========================================================================
    // LayoutLib high-quality rendering (background) + Output log
    // =========================================================================

    /**
     * Renders the current layout through the real Android View pipeline
     * (measure -> layout -> draw -> Bitmap). Used as the primary preview when
     * LayoutLib native libraries are unavailable on this host/device.
     */
    private fun renderNativePreviewToBitmap() {
        val file = targetFile ?: return
        val requestId = renderRequestCounter.incrementAndGet()
        val requestedVersion = LayoutLibPreviewEngine.contentVersion(file)
        android.util.Log.d("LayoutLibRender", "native request #$requestId version=$requestedVersion")
        val d = resources.displayMetrics.density
        val (wDp, hDp) = when (deviceSize) {
            "tablet" -> 800 to 1200
            "foldable" -> 1200 to 800
            else -> 360 to 694
        }
        val finalW = if (isLandscape) hDp else wDp
        val finalH = if (isLandscape) wDp else hDp
        val config = NativeLayoutRenderEngine.DeviceConfig(
            widthDp = finalW,
            heightDp = finalH,
            density = previewDensity,
            apiLevel = previewApiLevel,
        )
        Thread {
            val result = NativeLayoutRenderEngine.render(this, file, config) { tag, attrs, parser, _ ->
                try {
                    // Reuse the activity's real View-tree builder (handles all
                    // container/widget tags and their children recursively).
                    buildViewFromParser(parser)
                } catch (e: Exception) {
                    Log.w(TAG, "native view factory failed for $tag", e)
                    null
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val isCurrent = requestId == renderRequestCounter.get()
                val currentVersion = targetFile?.let { LayoutLibPreviewEngine.contentVersion(it) } ?: ""
                val versionOk = currentVersion == requestedVersion
                addOutput("· ${result.message} (${result.viewCount} views) #$requestId current=$isCurrent versionOk=$versionOk")
                android.util.Log.d("LayoutLibRender", "native result #$requestId current=$isCurrent versionOk=$versionOk")
                if (!isCurrent || !versionOk) {
                    addOutput("· Discarding stale native render #$requestId")
                    return@runOnUiThread
                }
                result.bitmap?.let { bmp ->
                    previewImage.setImageBitmap(bmp)
                    hasRenderedBitmap = true
                    previewImage.visibility = View.VISIBLE
                    widgetHost?.findViewById<ScrollView>(R.id.widget_scroll)?.visibility = View.GONE
                }
            }
        }.apply { name = "MobileStudioNativePreview"; isDaemon = true; start() }
    }

    private var previewDensity: Float = 1f
    private var previewApiLevel: Int = 34

    /** Monotonic render request id. Only the newest request may publish a
     *  bitmap, so a slow old render can never overwrite a newer preview. */
    private val renderRequestCounter = java.util.concurrent.atomic.AtomicLong(0)

    private fun renderLayoutLibInBackground() {
        val file = targetFile ?: return
        val requestId = renderRequestCounter.incrementAndGet()
        val requestedVersion = LayoutLibPreviewEngine.contentVersion(file)
        addOutput("LayoutLib bridge: preparing render #$requestId (xml=$requestedVersion)")
        android.util.Log.d("LayoutLibRender", "request #$requestId version=$requestedVersion file=${file.name}")
        Thread {
            try {
                val width = resources.displayMetrics.widthPixels.coerceAtLeast(dp(320))
                val height = (resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast(dp(520))
                val result = LayoutLibPreviewEngine(this).render(file, width, height)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val isCurrent = requestId == renderRequestCounter.get()
                    val versionOk = result.sourceVersion.isEmpty() || result.sourceVersion == requestedVersion
                    addOutput("render #$requestId finished: ${result.status}, xml=${result.sourceVersion}, current=$isCurrent, versionOk=$versionOk")
                    android.util.Log.d("LayoutLibRender", "result #$requestId version=${result.sourceVersion} current=$isCurrent versionOk=$versionOk")
                    if (!isCurrent || !versionOk) {
                        addOutput("· Discarding stale render #$requestId")
                        return@runOnUiThread
                    }
                    addOutput(buildLayoutLibOutput(result))
                    when (result.status) {
                        LayoutLibPreviewEngine.Status.RENDERED -> {
                            if (result.imageFile != null) {
                                val bmp = BitmapFactory.decodeFile(result.imageFile.absolutePath)
                                if (bmp != null) {
                                    previewImage.setImageBitmap(bmp)
                                    if (!isEditMode) {
                                        previewImage.visibility = View.VISIBLE
                                        widgetHost?.findViewById<ScrollView>(R.id.widget_scroll)?.visibility = View.GONE
                                    }
                                } else {
                                    addOutput("LayoutLib rendered, but bitmap decode failed.")
                                }
                            }
                        }
                        LayoutLibPreviewEngine.Status.UNAVAILABLE -> {
                            addOutput("· ${result.message}")
                            addOutput("· Falling back to real Android View renderer…")
                            renderNativePreviewToBitmap()
                        }
                        LayoutLibPreviewEngine.Status.FAILED -> {
                            val detail = result.detail.lineSequence()
                                .map { it.trim() }
                                .filter { it.isNotBlank() }
                                .toList()
                                .takeLast(4)
                                .joinToString(" | ")
                            addOutput("· ${result.message}${if (detail.isNotBlank()) " · $detail" else ""}")
                            addOutput("· Falling back to real Android View renderer…")
                            renderNativePreviewToBitmap()
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { addOutput("LayoutLib render exception: ${e.message}") }
            }
        }.apply {
            name = "MobileStudioLayoutLibPreview"
            isDaemon = true
            start()
        }
    }

    private fun buildLayoutLibOutput(result: LayoutLibPreviewEngine.Result): String = buildString {
        appendLine("----- LayoutLib result -----")
        appendLine("status: ${result.status}")
        appendLine("message: ${result.message}")
        result.imageFile?.let { appendLine("image: ${it.absolutePath}") }
        if (result.detail.isNotBlank()) {
            appendLine()
            appendLine(result.detail)
        }
    }

    private fun addOutput(text: String) {
        val current = outputText.text?.toString().orEmpty()
        outputText.text = buildString {
            append(current.trimEnd())
            if (isNotEmpty()) appendLine()
            append(text.trimEnd())
            appendLine()
        }
    }

    private fun clearOutput() {
        outputText.text = ""
    }

    // =========================================================================
    // Output tab panel (Copy All button)
    // =========================================================================

    private fun buildOutputPanel(): View {
        val scroll = ScrollView(this).apply {
            tag = "output_scroll"
            visibility = View.GONE
            setBackgroundColor("#0F1218".toColorInt())
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Copy All button
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor("#191D25".toColorInt())
            addView(TextView(this@LayoutPreviewActivity).apply {
                text = "LayoutLib Output"
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor("#E6EDF3".toColorInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(Button(this@LayoutPreviewActivity).apply {
                text = "Copy All"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor("#1A3A5C".toColorInt())
                setOnClickListener { copyOutput() }
            })
        })

        outputText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor("#C9D1D9".toColorInt())
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(18))
            text = "LayoutLib output will appear here.\n"
        }
        content.addView(outputText)
        scroll.addView(content)
        return scroll
    }

    private fun copyOutput() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("LayoutLib Output", outputText.text))
        Toast.makeText(this, "LayoutLib output copied", Toast.LENGTH_SHORT).show()
    }

    // =========================================================================
    // Interactive edit canvas (smartphone.png background)
    // =========================================================================

    private fun renderDesign() {
        val root = rootNode ?: return
        val d = resources.displayMetrics.density
        // Device skin + size specific content area
        val (designW, designH) = when (deviceSize) {
            "tablet" -> Pair((800 * d).toInt(), (1200 * d).toInt())
            "foldable" -> Pair((1200 * d).toInt(), (800 * d).toInt())
            else -> when (deviceSkin) {
                "pixel" -> Pair((360 * d).toInt(), (640 * d).toInt())
                "galaxy" -> Pair((340 * d).toInt(), (720 * d).toInt())
                "iphone" -> Pair((330 * d).toInt(), (700 * d).toInt())
                else -> Pair(
                    if (phoneScreenWidth > 0) phoneScreenWidth.toInt() else (360 * d).toInt(),
                    if (phoneScreenHeight > 0) phoneScreenHeight.toInt() else (694 * d).toInt()
                )
            }
        }
        
        // Landscape: swap width/height
        val finalW = if (isLandscape) designH else designW
        val finalH = if (isLandscape) designW else designH
        
        computeBounds(root, Rect(0, 0, finalW, finalH))
        designCanvas.setNodes(root)
        refreshWidgetPreview()
        updateZoomLabel()
    }

    private fun computeBounds(node: XmlNode, parentRect: Rect) {
        val d = resources.displayMetrics.density
        val w = node.attrs["android:layout_width"]
        val h = node.attrs["android:layout_height"]
        val rw = if (w == "match_parent" || w == "fill_parent") parentRect.width()
                 else ((w?.replace("dp", "")?.replace("px", "")?.toFloatOrNull() ?: 100f) * d).toInt()
        val rh = if (h == "match_parent" || h == "fill_parent") parentRect.height()
                 else ((h?.replace("dp", "")?.replace("px", "")?.toFloatOrNull() ?: 50f) * d).toInt()
        node.rect.set(parentRect.left, parentRect.top, parentRect.left + rw, parentRect.top + rh)
        var offset = 0
        node.children.forEach { child ->
            computeBounds(child, Rect(node.rect.left, node.rect.top + offset, node.rect.right, node.rect.bottom))
            offset += child.rect.height()
        }
    }

    private inner class DesignCanvas(context: Context) : View(context) {
        private val MIN_ZOOM = 1.0f
        private val MAX_ZOOM = 3.0f

        private var nodes = mutableListOf<XmlNode>()
        private var rootNode: XmlNode? = null
        var onNodeLongPressed: ((XmlNode) -> Unit)? = null
        var onGeometryCommitted: ((XmlNode) -> Unit)? = null

        var panX = 0f
        var panY = 0f
        var scale = 1f

        // Touch state
        private var touchMode = 0          // 0 none, 1 drag, 2 resize, 3 constraint, 4 pan, 5 rotate
        private var touchNode: XmlNode? = null
        private var touchHandle = 0        // 1..8 resize, 9 rotate, 11-16 constraint handles
        private var lastX = 0f
        private var lastY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var startRect = Rect()
        private var touchStartDesign = 0f  // For rotation angle calculation

        private val pinchDetector = ScaleGestureDetector(context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val newScale = (scale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    val k = newScale / scale
                    val fx = detector.focusX
                    val fy = detector.focusY
                    panX = fx - (fx - panX) * k
                    panY = fy - (fy - panY) * k
                    scale = newScale
                    updateZoomLabel()
                    invalidate()
                    return true
                }
            })

        private val longPressHandler = Handler(Looper.getMainLooper())
        private val longPressRunnable = Runnable {
            if (touchMode == 1 && touchNode != null && touchNode != rootNode) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onNodeLongPressed?.invoke(touchNode!!)
                touchMode = 0
            }
        }

        // Double-tap (zoom reset)
        private var lastTapTime = 0L
        private val tapThreshold = 300L

        private val selectPaint = Paint().apply {
            color = "#4F8EF7".toColorInt()
            strokeWidth = 2f
            style = Paint.Style.STROKE
        }
        private val handleFill = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val handleStroke = Paint().apply {
            color = "#4F8EF7".toColorInt()
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        private val rotateLine = Paint().apply {
            color = "#4F8EF7".toColorInt()
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        private val textPaint = Paint().apply {
            color = "#C9D1D9".toColorInt()
            textSize = 11f
        }
        private val nodeStroke = Paint().apply {
            color = "#55FFFFFF".toColorInt()
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }
        private val constraintHandlePaint = Paint().apply {
            color = "#00E676".toColorInt()
            style = Paint.Style.FILL
        }
        private val constraintHandleStroke = Paint().apply {
            color = "#00E676".toColorInt()
            strokeWidth = 1.5f
            style = Paint.Style.STROKE
        }
        private val constraintLinePaint = Paint().apply {
            color = "#00E676".toColorInt()
            strokeWidth = 1f
            style = Paint.Style.STROKE
            setPathEffect(android.graphics.DashPathEffect(floatArrayOf(6f, 6f), 0f))
        }
        private val constraintTargetPaint = Paint().apply {
            color = "#00E676".toColorInt()
            style = Paint.Style.FILL
        }

        fun setNodes(root: XmlNode?) {
            this.rootNode = root
            nodes.clear()
            root?.let { collect(it) }
            invalidate()
        }

        fun resetView() {
            scale = 1f
            panX = 0f
            panY = 0f
            updateZoomLabel()
            invalidate()
        }

        fun select(node: XmlNode?) {
            selectedNode = node
            invalidate()
        }

        private fun collect(n: XmlNode) {
            nodes.add(n)
            n.children.forEach { collect(it) }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Edit overlay: transparent since the preview stays underneath (widgets/LayoutLib)
            canvas.drawColor(Color.TRANSPARENT)
            canvas.save()
            canvas.translate(panX, panY)
            canvas.scale(scale, scale)

            // Whole-node outline (guide)
            nodes.forEach { n ->
                if (n.isRoot) return@forEach
                canvas.drawRect(n.rect, nodeStroke)
            }

            // ConstraintLayout constraint lines (dotted lines between connected views)
            drawConstraintLines(canvas)

            // Selection overlay
            val sel = selectedNode
            if (sel != null && !sel.isRoot) {
                drawSelectionOverlay(canvas, sel)
            }
            canvas.restore()
        }

        private fun drawSelectionOverlay(canvas: Canvas, n: XmlNode) {
            val r = n.rect
            val d = resources.displayMetrics.density
            canvas.drawRect(r, selectPaint)

            // Rotation handle (top center)
            val rotCX = r.centerX().toFloat()
            val rotCY = r.top.toFloat() - 28f * d
            canvas.drawLine(r.centerX().toFloat(), r.top.toFloat(), rotCX, rotCY, rotateLine)
            canvas.drawCircle(rotCX, rotCY, 7f * d, handleFill)
            canvas.drawCircle(rotCX, rotCY, 7f * d, handleStroke)

            // Resize handles (8) - PowerPoint style squares
            val hs = 6f * d
            val handles = listOf(
                1 to (r.left.toFloat() to r.top.toFloat()),
                2 to (r.right.toFloat() to r.top.toFloat()),
                3 to (r.left.toFloat() to r.bottom.toFloat()),
                4 to (r.right.toFloat() to r.bottom.toFloat()),
                5 to (r.centerX().toFloat() to r.top.toFloat()),
                6 to (r.centerX().toFloat() to r.bottom.toFloat()),
                7 to (r.left.toFloat() to r.centerY().toFloat()),
                8 to (r.right.toFloat() to r.centerY().toFloat())
            )
            handles.forEach { (_, p) ->
                val (cx, cy) = p
                canvas.drawRect(cx - hs, cy - hs, cx + hs, cy + hs, handleFill)
                canvas.drawRect(cx - hs, cy - hs, cx + hs, cy + hs, handleStroke)
            }

            // ConstraintLayout constraint handles (6: top, bottom, left, right, start, end)
            // Show only when the parent is a ConstraintLayout
            val isConstraintChild = n.parent != null &&
                n.parent?.tagName?.lowercase()?.contains("constraintlayout") == true
            if (isConstraintChild) {
                val ch = 7f * d
                val chandles = listOf(
                    11 to (r.centerX().toFloat() to r.top.toFloat()),      // top
                    12 to (r.centerX().toFloat() to r.bottom.toFloat()),    // bottom
                    13 to (r.left.toFloat() to r.centerY().toFloat()),      // left
                    14 to (r.right.toFloat() to r.centerY().toFloat()),     // right
                    15 to (r.left.toFloat() to r.centerY().toFloat()),      // start
                    16 to (r.right.toFloat() to r.centerY().toFloat())      // end
                )
                chandles.forEach { (id, p) ->
                    val (cx, cy) = p
                    canvas.drawCircle(cx, cy, ch, constraintHandlePaint)
                    canvas.drawCircle(cx, cy, ch + 1.5f, constraintHandleStroke)
                }
            }

            // Show rotation angle
            val rot = n.attrs["android:rotation"]?.toFloatOrNull() ?: 0f
            if (rot != 0f) {
                val tp = Paint(textPaint).apply { color = "#4F8EF7".toColorInt() }
                canvas.drawText("${Math.round(rot)}°", r.right.toFloat(), r.top.toFloat() - 40f * d, tp)
            }
            // Show size (dip)
            val d2 = d.toDouble()
            val dims = "${(r.width() / d2).roundToInt()}x${(r.height() / d2).roundToInt()} dp"
            val dimPaint = Paint(textPaint).apply { textSize = 11f * d; color = "#4F8EF7".toColorInt() }
            canvas.drawText(dims, r.left.toFloat(), r.top.toFloat() - 28f * d, dimPaint)
            // Show tag
            canvas.drawText(n.tagName, r.left + 4f, r.bottom - 4f, textPaint)
        }

        private fun hitResizeHandle(n: XmlNode, x: Float, y: Float): Int {
            val r = n.rect
            val h = 20f
            val corners = mapOf(
                1 to Pair(r.left.toFloat(), r.top.toFloat()),
                2 to Pair(r.right.toFloat(), r.top.toFloat()),
                3 to Pair(r.left.toFloat(), r.bottom.toFloat()),
                4 to Pair(r.right.toFloat(), r.bottom.toFloat()),
                5 to Pair(r.centerX().toFloat(), r.top.toFloat()),
                6 to Pair(r.centerX().toFloat(), r.bottom.toFloat()),
                7 to Pair(r.left.toFloat(), r.centerY().toFloat()),
                8 to Pair(r.right.toFloat(), r.centerY().toFloat())
            )
            corners.forEach { (id, p) ->
                if (Math.abs(x - p.first) < h && Math.abs(y - p.second) < h) return id
            }
            // Rotation handle
            val d = resources.displayMetrics.density
            val rotCX = r.centerX().toFloat()
            val rotCY = r.top.toFloat() - 28f * d
            if (Math.abs(x - rotCX) < h && Math.abs(y - rotCY) < h) return 9
            return 0
        }

        private fun resizeNode(n: XmlNode, rx: Int, ry: Int, handle: Int) {
            val r = n.rect
            when (handle) {
                1 -> { r.left = rx; r.top = ry }
                2 -> { r.right = rx; r.top = ry }
                3 -> { r.left = rx; r.bottom = ry }
                4 -> { r.right = rx; r.bottom = ry }
                5 -> r.top = ry
                6 -> r.bottom = ry
                7 -> r.left = rx
                8 -> r.right = rx
            }
            if (r.left >= r.right) r.right = r.left + 1
            if (r.top >= r.bottom) r.bottom = r.top + 1
        }

        private fun drawConstraintLines(canvas: Canvas) {
            val d = resources.displayMetrics.density
            nodes.forEach { n ->
                if (n.isRoot) return@forEach
                val parent = n.parent ?: return@forEach
                if (parent.tagName.lowercase().contains("constraintlayout") != true) return@forEach

                val from = n.rect
                val attrs = n.attrs

                fun drawLineTo(ref: String?, fromX: Float, fromY: Float, toX: Float, toY: Float) {
                    if (ref.isNullOrBlank()) return
                    val s = ref.trim()
                    if (s.equals("parent", ignoreCase = true)) {
                        // Draw to parent edge
                        canvas.drawLine(fromX, fromY, toX, toY, constraintLinePaint)
                        canvas.drawCircle(toX, toY, 5f * d, constraintTargetPaint)
                        return
                    }
                    if (s.startsWith("@+id/") || s.startsWith("@id/")) {
                        val idName = s.removePrefix("@+id/").removePrefix("@id/")
                        val target = nodes.firstOrNull { it.attrs["android:id"] == "@+id/$idName" ||
                            it.attrs["android:id"] == "@id/$idName" }
                        if (target != null && target !== n) {
                            val tr = target.rect
                            canvas.drawLine(fromX, fromY, tr.centerX().toFloat(), tr.centerY().toFloat(), constraintLinePaint)
                            canvas.drawCircle(tr.centerX().toFloat(), tr.centerY().toFloat(), 5f * d, constraintTargetPaint)
                        }
                    }
                }

                // Top constraint
                attrs["layout_constraintTop_toTopOf"]?.let {
                    drawLineTo(it, from.centerX().toFloat(), from.top.toFloat(),
                        from.centerX().toFloat(), 0f)
                }
                attrs["layout_constraintTop_toBottomOf"]?.let { ref ->
                    val target = nodes.firstOrNull { it.attrs["android:id"] == ref.removePrefix("@+id/").removePrefix("@id/") }
                    if (target != null) {
                        drawLineTo(ref, from.centerX().toFloat(), from.top.toFloat(),
                            target.rect.centerX().toFloat(), target.rect.bottom.toFloat())
                    }
                }
                // Bottom constraint
                attrs["layout_constraintBottom_toTopOf"]?.let { ref ->
                    val target = nodes.firstOrNull { it.attrs["android:id"] == ref.removePrefix("@+id/").removePrefix("@id/") }
                    if (target != null) {
                        drawLineTo(ref, from.centerX().toFloat(), from.bottom.toFloat(),
                            target.rect.centerX().toFloat(), target.rect.top.toFloat())
                    }
                }
                attrs["layout_constraintBottom_toBottomOf"]?.let {
                    drawLineTo(it, from.centerX().toFloat(), from.bottom.toFloat(),
                        from.centerX().toFloat(), (from.top + parent.rect.height()).toFloat())
                }
                // Left constraint
                attrs["layout_constraintLeft_toLeftOf"]?.let {
                    drawLineTo(it, from.left.toFloat(), from.centerY().toFloat(),
                        0f, from.centerY().toFloat())
                }
                attrs["layout_constraintLeft_toRightOf"]?.let { ref ->
                    val target = nodes.firstOrNull { it.attrs["android:id"] == ref.removePrefix("@+id/").removePrefix("@id/") }
                    if (target != null) {
                        drawLineTo(ref, from.left.toFloat(), from.centerY().toFloat(),
                            target.rect.right.toFloat(), target.rect.centerY().toFloat())
                    }
                }
                // Right constraint
                attrs["layout_constraintRight_toLeftOf"]?.let { ref ->
                    val target = nodes.firstOrNull { it.attrs["android:id"] == ref.removePrefix("@+id/").removePrefix("@id/") }
                    if (target != null) {
                        drawLineTo(ref, from.right.toFloat(), from.centerY().toFloat(),
                            target.rect.left.toFloat(), target.rect.centerY().toFloat())
                    }
                }
                attrs["layout_constraintRight_toRightOf"]?.let {
                    drawLineTo(it, from.right.toFloat(), from.centerY().toFloat(),
                        parent.rect.width().toFloat(), from.centerY().toFloat())
                }
            }
        }

        private fun hitConstraintHandle(n: XmlNode, x: Float, y: Float): Int {
            if (n.parent?.tagName?.lowercase()?.contains("constraintlayout") != true) return 0
            val r = n.rect
            val ch = 20f
            val handles = mapOf(
                11 to Pair(r.centerX().toFloat(), r.top.toFloat()),
                12 to Pair(r.centerX().toFloat(), r.bottom.toFloat()),
                13 to Pair(r.left.toFloat(), r.centerY().toFloat()),
                14 to Pair(r.right.toFloat(), r.centerY().toFloat()),
                15 to Pair(r.left.toFloat(), r.centerY().toFloat()),
                16 to Pair(r.right.toFloat(), r.centerY().toFloat())
            )
            handles.forEach { (id, p) ->
                if (Math.abs(x - p.first) < ch && Math.abs(y - p.second) < ch) return id
            }
            return 0
        }

        private fun hitNode(x: Float, y: Float): XmlNode? {
            for (i in nodes.indices.reversed()) {
                val n = nodes[i]
                if (n.isRoot) continue
                if (n.rect.contains(x.toInt(), y.toInt())) return n
            }
            return null
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            pinchDetector.onTouchEvent(event)
            if (pinchDetector.isInProgress) return true
            val x = (event.x - panX) / scale
            val y = (event.y - panY) / scale
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = x; lastY = y
                    lastRawX = event.x; lastRawY = event.y
                    val sel = selectedNode
                    if (sel != null && !sel.isRoot) {
                        // Check ConstraintLayout constraint handles (highest priority)
                        val ch = hitConstraintHandle(sel, x, y)
                        if (ch != 0) {
                            touchMode = 3
                            touchHandle = ch
                            touchNode = sel
                            startRect.set(sel.rect)
                            return true
                        }
                        val h = hitResizeHandle(sel, x, y)
                        if (h != 0) {
                            touchMode = if (h == 9) 5 else 2
                            touchHandle = h
                            touchNode = sel
                            startRect.set(sel.rect)
                            touchStartDesign = if (h == 9) angleOf(sel, x, y) else 0f
                            return true
                        }
                    }
                    val hit = hitNode(x, y)
                    if (hit != null) {
                        touchMode = 1
                        touchNode = hit
                        startRect.set(hit.rect)
                        if (selectedNode !== hit) {
                            selectedNode = hit
                            invalidate()
                        }
                        longPressHandler.postDelayed(longPressRunnable, 500)
                        return true
                    }
                    touchMode = 4
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = x - lastX
                    val dy = y - lastY
                    if (touchMode == 1 && (Math.abs(dx) > 10 || Math.abs(dy) > 10)) {
                        longPressHandler.removeCallbacks(longPressRunnable)
                    }
                    when (touchMode) {
                        1 -> {
                            val n = touchNode ?: return true
                            n.rect.offset(dx.toInt(), dy.toInt())
                            
                            // Real-time view update (PowerPoint style)
                            val v = n.view
                            if (v != null) {
                                val lp = v.layoutParams as? FrameLayout.LayoutParams
                                if (lp != null) {
                                    lp.leftMargin = n.rect.left
                                    lp.topMargin = n.rect.top
                                    v.layoutParams = lp
                                }
                            }
                            
                            lastX = x; lastY = y
                            invalidate()
                            return true
                        }
                        2 -> {
                            val n = touchNode ?: return true
                            // Corrected resize logic: use current touch x/y as the new handle position
                            resizeNode(n, x.toInt(), y.toInt(), touchHandle)
                            
                            // Real-time view update (PowerPoint style)
                            val v = n.view
                            if (v != null) {
                                val lp = v.layoutParams as? FrameLayout.LayoutParams
                                if (lp != null) {
                                    lp.width = n.rect.width()
                                    lp.height = n.rect.height()
                                    lp.leftMargin = n.rect.left
                                    lp.topMargin = n.rect.top
                                    v.layoutParams = lp
                                    // Checkboxes etc.: scale the actual content (text/checkbox) too
                                    // (scaleX/Y relative to natural size, anchored top-left)
                                    if (v is CompoundButton && n.naturalW > 0 && n.naturalH > 0) {
                                        v.pivotX = 0f
                                        v.pivotY = 0f
                                        v.scaleX = n.rect.width().toFloat() / n.naturalW
                                        v.scaleY = n.rect.height().toFloat() / n.naturalH
                                    }
                                }
                            }
                            
                            invalidate()
                            return true
                        }
                        5 -> {
                            val n = touchNode ?: return true
                            val deg = Math.toDegrees(
                                Math.atan2((y - n.rect.centerY()).toDouble(), (x - n.rect.centerX()).toDouble())
                            )
                            n.setAttr("android:rotation", Math.round(deg).toString())
                            invalidate()
                            return true
                        }
                        3 -> {
                            val n = touchNode ?: return true
                            // Constraint drag: visual feedback only (lines drawn during drag via invalidate)
                            invalidate()
                            return true
                        }
                        4 -> {
                            panX += event.x - lastRawX
                            panY += event.y - lastRawY
                            lastRawX = event.x; lastRawY = event.y
                            invalidate()
                            return true
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    when (touchMode) {
                        1 -> {
                            val n = touchNode
                            if (n != null && n.rect != startRect) {
                                onGeometryCommitted?.invoke(n)
                            } else if (n != null) {
                                // Tap → select (unless it was a long-press menu)
                                selectedNode = n
                            }
                        }
                        2 -> {
                            val n = touchNode
                            if (n != null && n.rect != startRect) {
                                onGeometryCommitted?.invoke(n)
                            }
                        }
                        5 -> {
                            val n = touchNode
                            if (n != null) onGeometryCommitted?.invoke(n)
                        }
                        3 -> {
                            val n = touchNode
                            if (n != null) {
                                // Constraint drag end: create constraints based on drag position
                                commitConstraintFromDrag(n, x, y, touchHandle)
                                onGeometryCommitted?.invoke(n)
                            }
                        }
                        4 -> {
                            val now = System.currentTimeMillis()
                            if (now - lastTapTime < tapThreshold) {
                                resetView()
                            }
                            lastTapTime = now
                        }
                    }
                    touchMode = 0
                    touchNode = null
                    touchHandle = 0
                    invalidate()
                    return true
                }
            }
            return true
        }

        private fun angleOf(n: XmlNode, x: Float, y: Float): Float {
            return Math.toDegrees(
                Math.atan2((y - n.rect.centerY()).toDouble(), (x - n.rect.centerX()).toDouble())
            ).toFloat()
        }

        /**
         * Writes the constraint attribute to the XML node when a constraint handle drag ends.
         * handle: 11=top, 12=bottom, 13=left, 14=right, 15=start, 16=end
         * (x, y) is the drag-end point (canvas coordinates, after scale/pan)
         */
        private fun commitConstraintFromDrag(n: XmlNode, x: Float, y: Float, handle: Int) {
            val parent = n.parent ?: return
            if (parent.tagName.lowercase().contains("constraintlayout") != true) return

            val d = resources.displayMetrics.density
            val threshold = 15f * d

            // Find which view the drag-end point is closest to
            val targetNode = nodes.firstOrNull { tn ->
                tn !== n && tn.rect.contains(x.toInt(), y.toInt())
            }

            val attrKey = when (handle) {
                11 -> "layout_constraintTop_toTopOf"
                12 -> "layout_constraintBottom_toBottomOf"
                13, 15 -> "layout_constraintLeft_toLeftOf" // left/start (LTR)
                14, 16 -> "layout_constraintRight_toRightOf" // right/end (LTR)
                else -> return
            }

            if (targetNode != null) {
                val targetId = targetNode.attrs["android:id"]
                if (targetId != null && targetId.isNotEmpty()) {
                    n.setAttr(attrKey, targetId)
                }
            } else {
                // Attach to parent (nearest parent edge)
                val pr = parent.rect
                val distTop = Math.abs(y - pr.top.toFloat())
                val distBottom = Math.abs(y - pr.bottom.toFloat())
                val distLeft = Math.abs(x - pr.left.toFloat())
                val distRight = Math.abs(x - pr.right.toFloat())
                val minDist = minOf(distTop, distBottom, distLeft, distRight)

                if (minDist <= threshold * 2) {
                    when {
                        handle == 11 && distTop == minDist -> n.setAttr(attrKey, "parent")
                        handle == 12 && distBottom == minDist -> n.setAttr(attrKey, "parent")
                        handle == 13 && distLeft == minDist -> n.setAttr(attrKey, "parent")
                        handle == 14 && distRight == minDist -> n.setAttr(attrKey, "parent")
                        handle == 15 && distLeft == minDist -> n.setAttr(attrKey, "parent")
                        handle == 16 && distRight == minDist -> n.setAttr(attrKey, "parent")
                    }
                }
            }
        }
    }

    // =========================================================================
    // Widget palette (~30, preview cells)
    // =========================================================================

    private data class PaletteItem(val tag: String, val label: String)

    private val paletteItems = listOf(
        PaletteItem("TextView", "Text"),
        PaletteItem("Button", "Button"),
        PaletteItem("EditText", "Input"),
        PaletteItem("ImageView", "Image"),
        PaletteItem("ImageButton", "Icon Button"),
        PaletteItem("CheckBox", "Checkbox"),
        PaletteItem("RadioButton", "Radio"),
        PaletteItem("Switch", "Switch"),
        PaletteItem("ToggleButton", "Toggle"),
        PaletteItem("ProgressBar", "Loading"),
        PaletteItem("SeekBar", "Slider"),
        PaletteItem("RatingBar", "Rating"),
        PaletteItem("Spinner", "Dropdown"),
        PaletteItem("Space", "Spacer"),
        PaletteItem("View", "Divider"),
        PaletteItem("LinearLayout", "Linear Layout"),
        PaletteItem("FrameLayout", "Frame"),
        PaletteItem("RelativeLayout", "Relative Layout"),
        PaletteItem("ScrollView", "Scroll"),
        PaletteItem("HorizontalScrollView", "Horizontal Scroll"),
        PaletteItem("CardView", "Card"),
        PaletteItem("RadioGroup", "Radio Group"),
        PaletteItem("TableLayout", "Table"),
        PaletteItem("TableRow", "Table Row"),
        PaletteItem("GridLayout", "Grid"),
        PaletteItem("Toolbar", "Toolbar"),
        PaletteItem("TabLayout", "Tab Bar"),
        PaletteItem("BottomNavigationView", "Bottom Navigation"),
        PaletteItem("RecyclerView", "List"),
        PaletteItem("ListView", "List View"),
        PaletteItem("GridView", "Grid View"),
        PaletteItem("WebView", "Web View"),
        PaletteItem("SearchView", "Search"),
        PaletteItem("Chronometer", "Stopwatch"),
        PaletteItem("androidx.constraintlayout.widget.ConstraintLayout", "Constraint Layout")
    )

    private fun buildWidgetPalette(): View {
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor("#161A20".toColorInt())
            setHorizontalScrollBarEnabled(false)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        for (item in paletteItems) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setBackgroundColor("#232936".toColorInt())
                setOnClickListener { addWidgetFromPalette(item) }
            }
            val preview = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(dp(64), dp(48))
                setBackgroundColor("#0F1218".toColorInt())
            }
            val mini = buildWidgetPreview(item.tag)
            preview.addView(mini, FrameLayout.LayoutParams(dp(56), dp(40), Gravity.CENTER))
            cell.addView(preview)
            cell.addView(TextView(this).apply {
                text = item.label
                textSize = 9f
                setTextColor("#8B949E".toColorInt())
                maxLines = 1
            })
            row.addView(cell, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(4) })
        }
        scroll.addView(row)
        return scroll
    }

    private fun buildWidgetPreview(tag: String): View {
        return when (tag) {
            "TextView" -> TextView(this).apply { text = "Text"; textSize = 8f }
            "Button" -> Button(this).apply { text = "Btn"; textSize = 7f; setPadding(dp(2), 0, dp(2), 0) }
            "EditText" -> EditText(this).apply { hint = ".."; textSize = 7f }
            "ImageView" -> ImageView(this).apply { setBackgroundColor("#2D3139".toColorInt()) }
            "ImageButton" -> ImageButton(this).apply { setBackgroundColor("#2D3139".toColorInt()) }
            "CheckBox" -> CheckBox(this).apply { text = "C"; textSize = 7f }
            "RadioButton" -> RadioButton(this).apply { text = "R"; textSize = 7f }
            "Switch" -> Switch(this)
            "ToggleButton" -> ToggleButton(this).apply { textOn = ""; textOff = ""; textSize = 6f }
            "ProgressBar" -> ProgressBar(this)
            "SeekBar" -> SeekBar(this)
            "RatingBar" -> RatingBar(this).apply { numStars = 5; stepSize = 1f }
            "Spinner" -> Spinner(this)
            "Space" -> Space(this)
            "View" -> View(this).apply { setBackgroundColor("#BDBDBD".toColorInt()) }
            "SearchView" -> SearchView(this)
            "Chronometer" -> Chronometer(this).apply { textSize = 7f }
            "LinearLayout" -> LinearLayout(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "FrameLayout" -> FrameLayout(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "RelativeLayout" -> FrameLayout(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "ScrollView" -> ScrollView(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "HorizontalScrollView" -> HorizontalScrollView(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "CardView" -> FrameLayout(this).apply {
                setBackgroundColor(Color.WHITE)
                elevation = dp(1f)
            }
            "androidx.constraintlayout.widget.ConstraintLayout" -> ConstraintLayout(this).apply {
                setBackgroundColor("#3E4451".toColorInt())
            }
            "RadioGroup" -> RadioGroup(this)
            "TableLayout" -> LinearLayout(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "TableRow" -> LinearLayout(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "GridLayout" -> LinearLayout(this).apply { setBackgroundColor("#3E4451".toColorInt()) }
            "Toolbar" -> LinearLayout(this).apply { setBackgroundColor(COLOR_PRIMARY.toColorInt()) }
            "TabLayout" -> LinearLayout(this).apply { setBackgroundColor(COLOR_PRIMARY.toColorInt()) }
            "BottomNavigationView" -> LinearLayout(this).apply { setBackgroundColor(Color.WHITE) }
            "RecyclerView" -> placeholderBox("List", "#F5F5F5")
            "ListView" -> placeholderBox("List", "#F5F5F5")
            "GridView" -> placeholderBox("Grid", "#F5F5F5")
            "WebView" -> placeholderBox("Web", "#FFE0B2")
            else -> TextView(this).apply { text = tag; textSize = 7f }
        }
    }

    private fun addWidgetFromPalette(item: PaletteItem) {
        val root = rootNode ?: return
        pushUndo()
        val node = XmlNode(item.tag)
        node.setAttr("android:layout_width", "wrap_content")
        node.setAttr("android:layout_height", "wrap_content")
        if (item.tag == "Button") node.setAttr("android:text", "Button")
        if (item.tag == "TextView") node.setAttr("android:text", "Text")
        if (item.tag == "EditText") node.setAttr("android:hint", "Input")
        if (item.tag == "CheckBox" || item.tag == "RadioButton") node.setAttr("android:text", item.tag)
        node.parent = root
        root.children.add(node)
        selectedNode = node
        commitChange()
        designCanvas.select(node)
        Toast.makeText(this, "${item.label} " + "added", Toast.LENGTH_SHORT).show()
    }

    // =========================================================================
    // Parse / save XML nodes
    // =========================================================================

    private fun loadXmlToNodes() {
        val xml = targetFile?.readText() ?: ""
        rootNode = parseXmlToNodes(xml)
        showApiCompatibilityWarnings(rootNode)
    }

    private fun parseXmlToNodes(xml: String): XmlNode? {
        var root: XmlNode? = null
        try {
            val parser = Xml.newPullParser()
            parser.setInput(xml.reader())
            val stack = java.util.ArrayDeque<XmlNode>()
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    val node = XmlNode(parser.name)
                    for (i in 0 until parser.attributeCount) {
                        val prefix = parser.getAttributePrefix(i)
                        val key = if (prefix.isNullOrEmpty()) parser.getAttributeName(i) else "$prefix:${parser.getAttributeName(i)}"
                        node.attrs[key] = parser.getAttributeValue(i)
                    }
                    val parent = stack.peekLast()
                    if (parent != null) { node.parent = parent; parent.children.add(node) }
                    else if (root == null) root = node
                    stack.addLast(node)
                } else if (event == XmlPullParser.END_TAG) {
                    stack.removeLast()
                }
                event = parser.next()
            }
        } catch (e: Exception) { Log.e(TAG, "Parse error", e) }
        return root
    }

    private fun saveXml() {
        val node = rootNode
        if (node == null) {
            Log.e(TAG, "saveXml failed: rootNode is null")
            ErrorLogDialog.show(
                this,
                "Save Failed",
                "Save failed: layout not loaded"
            )
            return
        }
        
        try {
            val xml = buildXmlFromNodes(node, 0)
            if (xml.isBlank()) {
                Log.e(TAG, "saveXml failed: generated XML is blank")
                return
            }
            
            suppressFileObserver = true
            targetFile?.writeText(xml)
            suppressFileObserver = false

            // Notify the caller (Compose shell) so its editor re-reads the file.
            setResult(REQ_VISUAL_EDIT, Intent().putExtra(EXTRA_FILE, targetFile?.absolutePath))

            Toast.makeText(this, "Saved: ${targetFile?.name}", Toast.LENGTH_SHORT).show()
            Log.i(TAG, "XML saved successfully to ${targetFile?.absolutePath}")
            
            // Refresh high-quality preview after saving
            renderLayoutLibInBackground()
        } catch (e: Exception) {
            Log.e(TAG, "saveXml exception", e)
            ErrorLogDialog.show(
                this,
                "Save Error",
                "Save error: ${e.message}"
            )
        }
    }

    private fun autoSave() {
        val node = rootNode ?: return
        val xml = buildXmlFromNodes(node, 0)
        if (xml.isNotBlank()) {
            suppressFileObserver = true
            targetFile?.writeText(xml)
            suppressFileObserver = false
            setResult(REQ_VISUAL_EDIT, Intent().putExtra(EXTRA_FILE, targetFile?.absolutePath))
            Log.i(TAG, "autoSave success")
        }
    }

    private fun buildXmlFromNodes(node: XmlNode, depth: Int): String {
        val sb = StringBuilder()
        val indent = "    ".repeat(depth)
        sb.append("$indent<${node.tagName}")
        
        if (depth == 0) {
            // Ensure essential namespaces are present
            if (node.attrs.none { it.key == "xmlns:android" }) {
                sb.append("\n        xmlns:android=\"http://schemas.android.com/apk/res/android\"")
            }
            if (node.attrs.none { it.key == "xmlns:app" }) {
                sb.append("\n        xmlns:app=\"http://schemas.android.com/apk/res-auto\"")
            }
            // Add all existing xmlns attributes
            node.attrs.filter { it.key.startsWith("xmlns:") }.forEach { (k, v) ->
                sb.append("\n        $k=\"$v\"")
            }
        }
        
        // Add other attributes
        node.attrs.filter { !it.key.startsWith("xmlns:") }.forEach { (k, v) ->
            sb.append("\n$indent    $k=\"$v\"")
        }
        
        if (node.children.isEmpty()) {
            sb.append(" />\n")
        } else {
            sb.append(">\n")
            node.children.forEach { sb.append(buildXmlFromNodes(it, depth + 1)) }
            sb.append("$indent</${node.tagName}>\n")
        }
        return sb.toString()
    }

    private fun showNodeMenu(node: XmlNode) {
        val options = arrayOf("Duplicate", "Delete", "Properties", "Convert to...",
            "Extract to Resource...", "Convert to ConstraintLayout")
        AlertDialog.Builder(this)
            .setTitle("<${node.tagName}> ${node.id ?: ""}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        pushUndo()
                        duplicateNode(node)
                        commitChange()
                    }
                    1 -> {
                        pushUndo()
                        deleteNode(node)
                        commitChange()
                    }
                    2 -> showNodePropertyEditor(node)
                    3 -> showConvertNodeDialog(node)
                    4 -> showExtractToResourceDialog(node)
                    5 -> convertLayoutToConstraintLayout(node)
                }
            }.show()
    }

    /**
     * Extract to Resource (Android Studio refactoring).
     * Extracts a selected node's hardcoded attribute values (text, color, dimen, etc.) into res/values/strings.xml
     * or colors.xml, and replaces the attribute with an @string/name or @color/name reference.
     */
    private fun showExtractToResourceDialog(node: XmlNode) {

        // Candidate attributes for extraction (string, color, dimension values)
        val extractable = mutableListOf<Pair<String, String>>()
        val resourceKeys = listOf(
            "android:text" to "string",
            "android:hint" to "string",
            "android:contentDescription" to "string",
            "android:textColor" to "color",
            "android:background" to "color",
            "android:backgroundTint" to "color",
            "android:tint" to "color",
            "android:layout_width" to "dimen",
            "android:layout_height" to "dimen",
            "android:layout_margin" to "dimen",
            "android:layout_marginLeft" to "dimen",
            "android:layout_marginTop" to "dimen",
            "android:layout_marginRight" to "dimen",
            "android:layout_marginBottom" to "dimen",
            "android:padding" to "dimen",
            "android:paddingLeft" to "dimen",
            "android:paddingTop" to "dimen",
            "android:paddingRight" to "dimen",
            "android:paddingBottom" to "dimen",
            "android:textSize" to "dimen"
        )
        for ((attr, resType) in resourceKeys) {
            node.attrs[attr]?.let { value ->
                if (value.isNotEmpty() && !value.startsWith("@")) {
                    extractable.add(attr to value)
                }
            }
        }

        if (extractable.isEmpty()) {
            Toast.makeText(this, "No extractable attributes.",
                Toast.LENGTH_SHORT).show()
            return
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }

        body.addView(TextView(this).apply {
            text = "Select Attribute to Extract"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        })

        val selectedAttr = mutableListOf<String>(extractable.first().first)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        scroll.addView(body)

        for ((attr, value) in extractable) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            val rb = android.widget.RadioButton(this).apply {
                text = "$attr = \"$value\""
                textSize = 13f
                setTextColor(Color.WHITE)
                if (attr == selectedAttr.first()) isChecked = true
                setOnClickListener { selectedAttr[0] = attr }
            }
            row.addView(rb)
            body.addView(row)
        }

        val nameInput = EditText(this).apply {
            hint = "Resource name (e.g. app_name)"
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor("#8B949E".toColorInt())
            setBackgroundColor("#232936".toColorInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        body.addView(nameInput)

        AlertDialog.Builder(this)
            .setView(scroll)
            .setTitle("Extract to Resource")
            .setPositiveButton("Extract") { _, _ ->
                val attrName = selectedAttr.first()
                val resName = nameInput.text.toString().trim()
                if (resName.isEmpty()) {
                    Toast.makeText(this, "Enter a name.",
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                pushUndo()
                val oldValue = node.attrs[attrName] ?: ""
                val resType = resourceKeys.firstOrNull { it.first == attrName }?.second ?: "string"
                val resFile = when (resType) {
                    "color" -> "values/colors.xml"
                    "dimen" -> "values/dimens.xml"
                    else -> "values/strings.xml"
                }
                // Find the project's res directory
                val resDir = findResDir(targetFile)
                if (resDir == null) {
                    Toast.makeText(this, "res directory not found.",
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val targetResFile = File(resDir, resFile)
                try {
                    // Read existing resource files
                    var existingXml = ""
                    if (targetResFile.exists()) existingXml = targetResFile.readText()

                    // Add new resource entry (avoid duplicates)
                    val resourceEntry = when (resType) {
                        "string" -> """    <string name="$resName">$oldValue</string>"""
                        "color" -> """    <color name="$resName">$oldValue</color>"""
                        else -> """    <dimen name="$resName">$oldValue</dimen>"""
                    }

                    val newXml = if (existingXml.isBlank() || !existingXml.contains("<resources>")) {
                        """<?xml version="1.0" encoding="utf-8"?>
<resources>
$resourceEntry
</resources>"""
                    } else {
                        // Insert before the closing </resources> tag
                        existingXml.replace("</resources>", "$resourceEntry\n</resources>")
                    }

                    targetResFile.parentFile.mkdirs()
                    targetResFile.writeText(newXml)

                    // Change node attributes to @type/name references
                    node.setAttr(attrName, "@$resType/$resName")
                    commitChange()

                    Toast.makeText(this,
                        "Extracted: @$resType/$resName",
                        Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Log.e(TAG, "Extract to resource error", e)
                    Toast.makeText(this, "Extract failed: ${e.message}",
                        Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    /**
     * Searches the target file's project res directory.
     */
    private fun findResDir(file: File?): File? {
        file ?: return null
        var dir: File? = file.parentFile
        var up = 0
        while (dir != null && up < 6) {
            val res = File(dir, "src/main/res")
            if (res.isDirectory) return res
            dir = dir.parentFile
            up++
        }
        return null
    }

    /**
     * Visual property inspector for a single XmlNode. Lets users edit attributes
     * without touching XML source — Android Studio-style property panel.
     */
    private fun showNodePropertyEditor(node: XmlNode) {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }

        // Header
        body.addView(TextView(this).apply {
            text = "Property Inspector"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        })
        body.addView(TextView(this).apply {
            text = "<${node.tagName}>${node.id?.let { " android:id=\"$it\"" } ?: ""}"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor("#4F8EF7".toColorInt())
            setPadding(0, 0, 0, dp(16))
        })

        // Common attributes with labels, hints
        data class AttrDef(val attr: String, val label: String, val hint: String)

        val commonAttrs = listOf(
            AttrDef("android:id", "ID", "@+id/..."),
            AttrDef("android:layout_width", "Width", "wrap_content / match_parent / dp"),
            AttrDef("android:layout_height", "Height", "wrap_content / match_parent / dp"),
            AttrDef("android:layout_margin", "Margin", "dp value"),
            AttrDef("android:layout_marginLeft", "Margin Left", "dp"),
            AttrDef("android:layout_marginTop", "Margin Top", "dp"),
            AttrDef("android:layout_marginRight", "Margin Right", "dp"),
            AttrDef("android:layout_marginBottom", "Margin Bottom", "dp"),
            AttrDef("android:padding", "Padding", "dp value"),
            AttrDef("android:paddingLeft", "Padding Left", "dp"),
            AttrDef("android:paddingTop", "Padding Top", "dp"),
            AttrDef("android:paddingRight", "Padding Right", "dp"),
            AttrDef("android:paddingBottom", "Padding Bottom", "dp"),
            AttrDef("android:text", "Text", "Label text"),
            AttrDef("android:hint", "Hint", "Placeholder"),
            AttrDef("android:textSize", "Text Size", "sp value"),
            AttrDef("android:textColor", "Text Color", "#RRGGBB"),
            AttrDef("android:background", "Background", "#RRGGBB or drawable"),
            AttrDef("android:backgroundTint", "Tint", "#RRGGBB"),
            AttrDef("android:gravity", "Gravity", "center | start | end | top | bottom"),
            AttrDef("android:visibility", "Visibility", "visible | gone | invisible"),
            AttrDef("android:enabled", "Enabled", "true | false"),
            AttrDef("android:clickable", "Clickable", "true | false"),
        )

        val editors = mutableMapOf<String, EditText>()

        for (def in commonAttrs) {
            val attr = def.attr
            val label = def.label
            val hint = def.hint
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor("#C9D1D9".toColorInt())
                layoutParams = LinearLayout.LayoutParams(dp(120), -2)
            })
            val current = node.attrs[attr] ?: ""
            val input = EditText(this).apply {
                setText(current)
                setHint(hint)
                textSize = 12f
                setTextColor(Color.WHITE)
                setHintTextColor("#8B949E".toColorInt())
                setBackgroundColor("#232936".toColorInt())
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            editors[attr] = input
            row.addView(input)
            body.addView(row)
        }

        // Custom attribute adder
        body.addView(TextView(this).apply {
            text = "Add Custom Attribute"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(16), 0, dp(8))
        })
        val customKey = EditText(this).apply {
            hint = "attribute name (e.g. android:src)"
            textSize = 12f
            setSingleLine(true)
            setBackgroundColor("#232936".toColorInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val customVal = EditText(this).apply {
            hint = "value"
            textSize = 12f
            setSingleLine(true)
            setBackgroundColor("#232936".toColorInt())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(16))
        }
        addRow.addView(customKey)
        addRow.addView(customVal)
        body.addView(addRow)
        body.addView(Button(this).apply {
            text = "Add Attribute"
            textSize = 12f
            setBackgroundColor("#1A5C3A".toColorInt())
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) }
            setOnClickListener {
                val k = customKey.text.toString().trim()
                val v = customVal.text.toString().trim()
                if (k.isNotEmpty() && v.isNotEmpty()) {
                    node.setAttr(k, v)
                    customKey.text.clear()
                    customVal.text.clear()
                    commitChange()
                    Toast.makeText(this@LayoutPreviewActivity, "$k added", Toast.LENGTH_SHORT).show()
                }
            }
        })

        // Apply button
        body.addView(Button(this).apply {
            text = "Apply Changes"
            textSize = 14f
            setBackgroundColor("#4F8EF7".toColorInt())
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(16); gravity = Gravity.CENTER_HORIZONTAL
            }
            setOnClickListener {
                pushUndo()
                for ((attr, input) in editors) {
                    val v = input.text.toString().trim()
                    if (v.isEmpty()) node.attrs.remove(attr) else node.setAttr(attr, v)
                }
                commitChange()
                Toast.makeText(this@LayoutPreviewActivity, "Properties applied", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })

        scroll.addView(body)
        AlertDialog.Builder(this)
            .setTitle(node.tagName)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    /**
     * Reads minSdkVersion from the project's build.gradle.
     * Searches the app module's build.gradle or the uses-sdk in AndroidManifest.xml.
     */
    private fun readMinSdkVersion(file: File?): Int? {
        file ?: return null
        var dir: File? = file.parentFile
        var up = 0
        while (dir != null && up < 8) {
            // build.gradle.kts or build.gradle
            val buildGradle = File(dir, "build.gradle.kts")
            val buildGradleGroovy = File(dir, "build.gradle")
            val manifest = File(dir, "src/main/AndroidManifest.xml")

            for (bg in listOf(buildGradle, buildGradleGroovy)) {
                if (bg.isFile) {
                    try {
                        val content = bg.readText()
                        val sdkRegex = Regex("""(?i)minSdk\s*(version)?\s*[:=]\s*(\d+)""")
                        val m = sdkRegex.find(content)
                        if (m != null) {
                            return m.groupValues[2].toIntOrNull()
                        }
                        // minSdkVersion = 21 (groovy)
                        val sdkRegex2 = Regex("""minSdkVersion\s*=\s*(\d+)""")
                        val m2 = sdkRegex2.find(content)
                        if (m2 != null) {
                            return m2.groupValues[1].toIntOrNull()
                        }
                    } catch (_: Exception) { }
                }
            }

            // uses-sdk in AndroidManifest.xml
            if (manifest.isFile) {
                try {
                    val content = manifest.readText()
                    val sdkRegex = Regex("""android:minSdkVersion\s*=\s*["'](\d+)["']""")
                    val m = sdkRegex.find(content)
                    if (m != null) {
                        return m.groupValues[1].toIntOrNull()
                    }
                } catch (_: Exception) { }
            }

            dir = dir.parentFile
            up++
        }
        return null
    }

    /**
     * Walks the XML node tree to find attributes that need an API level
     * higher than minSdkVersion and returns warning messages.
     */
    private fun checkApiCompatibility(node: XmlNode): List<String> {
        val warnings = mutableListOf<String>()
        val minSdk = minSdkVersion ?: return warnings

        // Map generic attributes → min API level
        val apiGatedAttrs = mapOf(
            "android:layout_marginStart" to 17,
            "android:layout_marginEnd" to 17,
            "android:layout_marginHorizontal" to 17,
            "android:layout_marginVertical" to 17,
            "android:layout_constraintStart_toStartOf" to 17,
            "android:layout_constraintStart_toEndOf" to 17,
            "android:layout_constraintEnd_toStartOf" to 17,
            "android:layout_constraintEnd_toEndOf" to 17,
            "android:autoSizeTextType" to 26,
            "android:autoSizeText" to 26,
            "android:fontFamily" to 16,
            "android:textFontWeight" to 28,
            "android:letterSpacing" to 21,
            "android:lineSpacingAdditional" to 21,
            "android:lineSpacingMultiplier" to 21,
            "android:textAppearance" to 23,
            "android:importantForAccessibility" to 16,
            "android:importantForAutofill" to 26,
            "android:autofillHints" to 26,
            "android:tooltipText" to 26,
            "android:elevation" to 21,
            "android:translationZ" to 21,
            "android:stateListAnimator" to 21,
            "android:outlineProvider" to 21,
            "android:ripple" to 21,
            "android:backgroundTint" to 21,
            "android:backgroundTintMode" to 21,
            "android:clickable" to 14,
            "android:focusable" to 14
        )

        fun checkNode(n: XmlNode) {
            for ((attr, minApi) in apiGatedAttrs) {
                if (n.attrs[attr] != null && minApi > minSdk) {
                    warnings.add("<${n.tagName}> ${attr} requires API $minApi (minSdk=$minSdk)")
                }
            }
            n.children.forEach { checkNode(it) }
        }

        checkNode(node)
        return warnings
    }

    /**
     * Shows API compatibility warnings in the Output panel.
     */
    private fun showApiCompatibilityWarnings(root: XmlNode?) {
        if (root == null) return
        val warnings = checkApiCompatibility(root)
        if (warnings.isNotEmpty()) {
            val header = "----- API Compatibility Warnings (minSdk=${minSdkVersion}) -----\n"
            val body = warnings.joinToString("\n") { "⚠ $it" }
            addOutput("$header$body")
        }
    }

    /**
     * Convert the selected node to a different tag type (keeps children + most attrs).
     */
    private fun showConvertNodeDialog(node: XmlNode) {
        val input = EditText(this).apply {
            hint = "New tag (e.g. ConstraintLayout, CardView)"
            setSingleLine(true)
            setText(node.tagName)
            setTextColor(Color.WHITE)
            setHintTextColor("#8B949E".toColorInt())
            setBackgroundColor("#232936".toColorInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        AlertDialog.Builder(this)
            .setTitle("Convert Node Type")
            .setMessage("Keeps children and most attributes.")
            .setView(input)
            .setPositiveButton("Convert") { _, _ ->
                val newTag = input.text.toString().trim()
                if (newTag.isNotEmpty() && newTag != node.tagName) {
                    pushUndo()
                    val oldTag = node.tagName
                    val parent = node.parent
                    val idx = parent?.children?.indexOf(node) ?: -1
                    if (idx >= 0) {
                        val newNode = XmlNode(newTag).apply {
                            attrs.putAll(node.attrs)
                            this.parent = node.parent
                            this.children.addAll(node.children)
                        }
                        newNode.children.forEach { it.parent = newNode }
                        parent?.children?.set(idx, newNode)
                        selectedNode = newNode
                        commitChange()
                        designCanvas.select(newNode)
                    }
                    Toast.makeText(this@LayoutPreviewActivity, "$oldTag → $newTag", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Convert to ConstraintLayout (Android Studio style layout conversion).
     * Converts LinearLayout/RelativeLayout, etc. to ConstraintLayout,
     * automatically adding position-based constraints (layout_constraint*_) to each child.
     */
    private fun convertLayoutToConstraintLayout(node: XmlNode) {
        val low = node.tagName.lowercase()
        if (!low.contains("linearlayout") && !low.contains("rellativelayout") &&
            !low.contains("framelayout") && !low.contains("relativelayout")) {
            Toast.makeText(this, "Only layout containers can be converted.", Toast.LENGTH_SHORT).show()
            return
        }

        pushUndo()
        val oldTag = node.tagName
        val newTag = "androidx.constraintlayout.widget.ConstraintLayout"

        // Change tag
        node.tagName = newTag

        // Add xmlns:app (if missing)
        if (node.attrs.none { it.key == "xmlns:app" }) {
            node.attrs["xmlns:app"] = "http://schemas.android.com/apk/res-auto"
        }

        // Remove ConstraintLayout-unsupported attributes (layout_weight, etc.)
        node.attrs.remove("android:layout_weight")
        node.attrs.remove("android:orientation")

        // Add constraints to children
        val children = node.children.toList()
        for ((idx, child) in children.withIndex()) {
            // By default, constrain both sides to the parent
            child.setAttr("layout_constraintTop_toTopOf", "parent")
            child.setAttr("layout_constraintBottom_toBottomOf", "parent")
            child.setAttr("layout_constraintStart_toStartOf", "parent")
            child.setAttr("layout_constraintEnd_toEndOf", "parent")

            // If the linear arrangement is vertical, connect top and bottom (chain)
            if (low.contains("linearlayout")) {
                val orient = node.attrs["android:orientation"]
                if (orient == "vertical" || orient == null) {
                    if (idx > 0) {
                        val prev = children[idx - 1]
                        val prevId = prev.attrs["android:id"]
                        if (prevId != null && prevId.isNotEmpty()) {
                            child.setAttr("layout_constraintTop_toBottomOf", prevId)
                            child.setAttr("layout_constraintTop_toTopOf", null)
                        }
                    }
                    if (idx == 0) {
                        child.setAttr("layout_constraintTop_toTopOf", "parent")
                    }
                } else {
                    // horizontal
                    if (idx > 0) {
                        val prev = children[idx - 1]
                        val prevId = prev.attrs["android:id"]
                        if (prevId != null && prevId.isNotEmpty()) {
                            child.setAttr("layout_constraintStart_toEndOf", prevId)
                            child.setAttr("layout_constraintStart_toStartOf", null)
                        }
                    }
                    if (idx == 0) {
                        child.setAttr("layout_constraintStart_toStartOf", "parent")
                    }
                }
            }

            // Clean up layout-related attributes (attributes that conflict with ConstraintLayout)
            child.attrs.remove("android:layout_weight")
        }

        commitChange()
        designCanvas.select(node)

        Toast.makeText(this@LayoutPreviewActivity,
            "$oldTag → ConstraintLayout converted",
            Toast.LENGTH_SHORT).show()
    }

    // =========================================================================
    // Template gallery (create layouts easily without knowing XML)
    // =========================================================================

    private data class LayoutTemplate(
        val name: String,
        val desc: String,
        val xml: String
    )

    private val layoutTemplates = listOf(
        LayoutTemplate(
            "Empty Activity",
            "Simple ConstraintLayout with centered text",
            """<?xml version="1.0" encoding="utf-8"?>
<androidx.constraintlayout.widget.ConstraintLayout xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:app="http://schemas.android.com/apk/res-auto"
    android:layout_width="match_parent"
    android:layout_height="match_parent">

    <TextView
        android:id="@+id/textHello"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:text="Hello, World!"
        android:textSize="18sp"
        android:textStyle="bold"
        app:layout_constraintBottom_toBottomOf="parent"
        app:layout_constraintEnd_toEndOf="parent"
        app:layout_constraintStart_toStartOf="parent"
        app:layout_constraintTop_toTopOf="parent" />

</androidx.constraintlayout.widget.ConstraintLayout>"""
        ),
        LayoutTemplate(
            "Login Form",
            "Card with email/password fields and login button",
            """<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:padding="24dp"
    android:gravity="center">

    <com.google.android.material.card.MaterialCardView
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:layout_margin="16dp"
        style="@style/Widget.MaterialComponents.CardView">

        <LinearLayout
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:orientation="vertical"
            android:padding="24dp">

            <TextView
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="Sign In"
                android:textSize="24sp"
                android:textStyle="bold"
                android:layout_gravity="center"
                android:layout_marginBottom="24dp" />

            <EditText
                android:id="@+id/inputEmail"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:hint="Email"
                android:inputType="textEmailAddress"
                android:layout_marginBottom="16dp" />

            <EditText
                android:id="@+id/inputPassword"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:hint="Password"
                android:inputType="textPassword"
                android:layout_marginBottom="24dp" />

            <Button
                android:id="@+id/btnLogin"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:text="Login" />

        </LinearLayout>
    </com.google.android.material.card.MaterialCardView>

</LinearLayout>"""
        ),
        LayoutTemplate(
            "Bottom Navigation",
            "BottomNavigationView with 3 destinations",
            """<?xml version="1.0" encoding="utf-8"?>
<RelativeLayout xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:app="http://schemas.android.com/apk/res-auto"
    android:layout_width="match_parent"
    android:layout_height="match_parent">

    <FrameLayout
        android:id="@+id/fragmentContainer"
        android:layout_width="match_parent"
        android:layout_height="match_parent"
        android:layout_above="@id/bottomNavigation" />

    <com.google.android.material.bottomnavigation.BottomNavigationView
        android:id="@+id/bottomNavigation"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:layout_alignParentBottom="true"
        app:menu="@menu/bottom_nav_menu" />

</RelativeLayout>"""
        ),
        LayoutTemplate(
            "List Screen",
            "RecyclerView with header and swipe-to-refresh",
            """<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical">

    <TextView
        android:id="@+id/headerTitle"
        android:layout_width="match_parent"
        android:layout_height="wrap_content"
        android:text="My Items"
        android:textSize="22sp"
        android:textStyle="bold"
        android:padding="16dp" />

    <androidx.recyclerview.widget.RecyclerView
        android:id="@+id/itemList"
        android:layout_width="match_parent"
        android:layout_height="match_parent"
        android:padding="8dp" />

</LinearLayout>"""
        ),
        LayoutTemplate(
            "Profile Page",
            "Avatar, name, stats row, and action buttons",
            """<?xml version="1.0" encoding="utf-8"?>
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:gravity="center_horizontal"
    android:padding="24dp">

    <ImageView
        android:id="@+id/avatar"
        android:layout_width="100dp"
        android:layout_height="100dp"
        android:background="#E0E0E0"
        android:contentDescription="Profile avatar" />

    <TextView
        android:id="@+id/displayName"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:text="John Doe"
        android:textSize="20sp"
        android:textStyle="bold"
        android:layout_marginTop="16dp" />

    <LinearLayout
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:orientation="horizontal"
        android:layout_marginTop="24dp">

        <TextView
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="128 Posts"
            android:textSize="14sp"
            android:padding="8dp" />

        <TextView
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="1.2K Followers"
            android:textSize="14sp"
            android:padding="8dp" />

        <TextView
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="456 Following"
            android:textSize="14sp"
            android:padding="8dp" />
    </LinearLayout>

    <Button
        android:id="@+id/btnEdit"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:text="Edit Profile"
        android:layout_marginTop="24dp" />

</LinearLayout>"""
        )
    )

    private fun showTemplateGallery() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }

        root.addView(TextView(this).apply {
            text = "Choose Template"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        })

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        scroll.addView(root)

        for (tpl in layoutTemplates) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setBackgroundColor("#232936".toColorInt())
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                    bottomMargin = dp(10)
                }
                setOnClickListener {
                    pushUndo()
                    suppressFileObserver = true
                    targetFile?.writeText(tpl.xml)
                    suppressFileObserver = false
                    loadXmlToNodes()
                    renderDesign()
                    refreshWidgetPreview()
                    Toast.makeText(this@LayoutPreviewActivity,
                        "Applied: ${tpl.name}",
                        Toast.LENGTH_SHORT).show()
                }
            }
            card.addView(TextView(this).apply {
                text = tpl.name
                textSize = 15f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(TextView(this).apply {
                text = tpl.desc
                textSize = 12f
                setTextColor("#8B949E".toColorInt())
                setPadding(0, dp(4), 0, 0)
            })
            scroll.addView(card)
        }

        root.addView(scroll)

        AlertDialog.Builder(this)
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    /**
     * Layout Variants (Android Studio style).
     * Creates alternate versions of the current layout, such as land and night, under res/ subdirectories.
     * Each generated variant file is saved under the same file name with a different configuration qualifier.
     */
    private fun showLayoutVariantsDialog() {
        val resDir = findResDir(targetFile)
        if (resDir == null) {
            Toast.makeText(this, "res directory not found.",
                Toast.LENGTH_SHORT).show()
            return
        }

        val layoutDir = File(resDir, "layout")
        if (!layoutDir.isDirectory) {
            Toast.makeText(this, "layout directory not found.",
                Toast.LENGTH_SHORT).show()
            return
        }

        val currentFileName = targetFile?.name ?: "layout.xml"

        val variants = listOf(
            "land" to "Portrait → Landscape (land)",
            "night" to "Light → Dark (night)",
            "landNight" to "Landscape + Dark (land/night)",
            "sw600dp" to "Tablet (sw600dp)",
            "sw720dp" to "Large Tablet (sw720dp)"
        )

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }

        body.addView(TextView(this).apply {
            text = "Create Layout Variant"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        })
        body.addView(TextView(this).apply {
            text = "Current file: $currentFileName"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor("#4F8EF7".toColorInt())
            setPadding(0, 0, 0, dp(16))
        })

        for ((qualifier, label) in variants) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            val btn = Button(this).apply {
                text = label
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundColor("#2B3140".toColorInt())
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(-2, -2)
                setOnClickListener {
                    val variantDir = File(resDir, "layout-$qualifier")
                    variantDir.mkdirs()
                    val variantFile = File(variantDir, currentFileName)
                    try {
                        val xml = targetFile?.readText() ?: ""
                        variantFile.writeText(xml)
                        Toast.makeText(this@LayoutPreviewActivity,
                            "Variant created: $qualifier/$currentFileName",
                            Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Log.e(TAG, "Create variant error", e)
                        Toast.makeText(this@LayoutPreviewActivity,
                            "Create failed: ${e.message}",
                            Toast.LENGTH_SHORT).show()
                    }
                }
            }
            row.addView(btn)
            body.addView(row)
        }

        AlertDialog.Builder(this)
            .setView(body)
            .setTitle("Layout Variants")
            .setPositiveButton("Close", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    /**
     * Theme Editor (Android Studio style).
     * Edits the primary, background, and surface colors in the project's colors.xml or themes.xml
     * and reflects them in the preview in real time.
     */
    private fun showThemeEditor() {
        val resDir = findResDir(targetFile)
        if (resDir == null) {
            Toast.makeText(this, "res directory not found.",
                Toast.LENGTH_SHORT).show()
            return
        }

        val colorsFile = File(resDir, "values/colors.xml")
        val themesFile = File(resDir, "values/themes.xml")

        // Read existing color values
        var primaryColor = "#6200EE"
        var secondaryColor = "#03DAC6"
        var backgroundColor = "#FFFFFF"
        var surfaceColor = "#FFFFFF"

        if (colorsFile.isFile) {
            try {
                val content = colorsFile.readText()
                val colorRegex = Regex("""<color name="(colorPrimary|colorSecondary|android:colorBackground|colorSurface)">([^<]+)</color>""")
                for (m in colorRegex.findAll(content)) {
                    when (m.groupValues[1]) {
                        "colorPrimary" -> primaryColor = m.groupValues[2]
                        "colorSecondary" -> secondaryColor = m.groupValues[2]
                        "android:colorBackground" -> backgroundColor = m.groupValues[2]
                        "colorSurface" -> surfaceColor = m.groupValues[2]
                    }
                }
            } catch (_: Exception) { }
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }

        body.addView(TextView(this).apply {
            text = "Theme Editor"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(12))
        })

        data class ColorField(val label: String, val name: String, var value: String)

        val fields = listOf(
            ColorField("Primary Color", "colorPrimary", primaryColor),
            ColorField("Secondary Color", "colorSecondary", secondaryColor),
            ColorField("Background Color", "android:colorBackground", backgroundColor),
            ColorField("Surface Color", "colorSurface", surfaceColor)
        )

        val inputs = mutableMapOf<String, EditText>()

        for (field in fields) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(12))
            }
            row.addView(TextView(this).apply {
                text = field.label
                textSize = 13f
                setTextColor(Color.WHITE)
            })
            val input = EditText(this).apply {
                setText(field.value)
                hint = "#RRGGBB"
                textSize = 13f
                setTextColor(Color.WHITE)
                setHintTextColor("#8B949E".toColorInt())
                setBackgroundColor("#232936".toColorInt())
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setSingleLine(true)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            inputs[field.name] = input
            row.addView(input)
            body.addView(row)
        }

        // Preview color block
        body.addView(TextView(this).apply {
            text = "Preview"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, dp(8))
        })
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val colorNames = listOf("colorPrimary" to "#6200EE", "colorSecondary" to "#03DAC6",
            "android:colorBackground" to "#FFFFFF", "colorSurface" to "#FFFFFF")
        for ((name, default) in colorNames) {
            val block = View(this).apply {
                setBackgroundColor(inputs[name]?.text?.toString()?.let { it.takeIf { it.startsWith("#") }?.toColorInt() } ?: default.toColorInt())
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(8); rightMargin = dp(8) }
            }
            previewRow.addView(block)
        }
        body.addView(previewRow)

        AlertDialog.Builder(this)
            .setView(body)
            .setTitle("Edit Theme")
            .setPositiveButton("Save") { _, _ ->
                pushUndo()
                try {
                    // Update or create colors.xml
                    colorsFile.parentFile.mkdirs()
                    var colorsXml = if (colorsFile.isFile) colorsFile.readText() else """<?xml version="1.0" encoding="utf-8"?>
<resources>
</resources>"""

                    for ((name, input) in inputs) {
                        val value = input.text.toString().trim()
                        val colorTag = """    <color name="$name">$value</color>"""
                        if (colorsXml.contains("name=\"$name\"")) {
                            colorsXml = colorsXml.replace(Regex("""<color name="$name">[^<]*</color>"""), colorTag)
                        } else if (colorsXml.contains("<resources>")) {
                            colorsXml = colorsXml.replace("</resources>", "$colorTag\n</resources>")
                        }
                    }
                    colorsFile.writeText(colorsXml)

                    Toast.makeText(this@LayoutPreviewActivity,
                        "Theme saved: colors.xml",
                        Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Log.e(TAG, "Theme save error", e)
                    Toast.makeText(this@LayoutPreviewActivity,
                        "Save failed: ${e.message}",
                        Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    private fun duplicateNode(node: XmlNode) {
        val parent = node.parent ?: return
        val newNode = XmlNode(node.tagName).apply {
            attrs.putAll(node.attrs)
            node.id?.let { setAttr("android:id", "@+id/${it}_copy") }
        }
        newNode.parent = parent
        parent.children.add(newNode)
    }

    private fun deleteNode(node: XmlNode) {
        if (node.isRoot) return
        node.parent?.children?.remove(node)
    }

    // =========================================================================
    // Commit geometry / auto-save / refresh
    // =========================================================================

    private fun commitNodeGeometry(node: XmlNode) {
        pushUndo()
        val d = resources.displayMetrics.density
        
        val wDp = (node.rect.width() / d).toInt().coerceAtLeast(8)
        val hDp = (node.rect.height() / d).toInt().coerceAtLeast(8)
        
        val parent = node.parent
        if (parent != null) {
            val leftDp = ((node.rect.left - parent.rect.left) / d).toInt()
            val topDp = ((node.rect.top - parent.rect.top) / d).toInt()
            node.setAttr("android:layout_marginLeft", "${leftDp}dp")
            node.setAttr("android:layout_marginTop", "${topDp}dp")
        }
        
        node.setAttr("android:layout_width", "${wDp}dp")
        node.setAttr("android:layout_height", "${hDp}dp")

        // Checkboxes etc.: persist scaleX/Y to XML on resize (reproduce the same size in real-device previews too)
        if (node.view is CompoundButton && node.naturalW > 0 && node.naturalH > 0) {
            val scaleX = node.rect.width().toFloat() / node.naturalW
            val scaleY = node.rect.height().toFloat() / node.naturalH
            node.setAttr(
                "android:scaleX",
                if (Math.abs(scaleX - 1f) < 0.02f) null else String.format("%.2f", scaleX)
            )
            node.setAttr(
                "android:scaleY",
                if (Math.abs(scaleY - 1f) < 0.02f) null else String.format("%.2f", scaleY)
            )
        }
        
        autoSave()
        // No need for loadXmlToNodes here to avoid flicker and losing selection
        refreshWidgetPreview()
    }

    private fun commitChange() {
        autoSave()
        loadXmlToNodes()
        renderDesign()
        refreshWidgetPreview()
    }

    private fun refreshWidgetPreview() {
        val host = widgetHost ?: return
        val root = rootNode ?: return
        try {
            host.removeAllViews()
            val content = buildPreviewFromNodes(root)
            host.addView(content, FrameLayout.LayoutParams(-1, -1))
            renderLayoutLibInBackground()
        } catch (e: Exception) {
            Log.e(TAG, "refreshWidgetPreview error", e)
        }
    }

    private fun buildPreviewFromNodes(node: XmlNode): View {
        val host = FrameLayout(this)
        host.setBackgroundColor(if (isDarkTheme) "#0F1218".toColorInt() else Color.WHITE)

        // Step 1: traverse the whole tree, creating views and building the ID map
        val viewIdMap = LinkedHashMap<String, Int>()
        buildViewTreeWithIdMap(node, host, viewIdMap)

        // Step 2: re-determine ConstraintLayout constraint targets as real view IDs
        resolveConstraintViewIds(node, viewIdMap)

        return host
    }

    /**
     * Creates the view tree while mapping each node's android:id to a view ID.
     */
    private fun buildViewTreeWithIdMap(
        node: XmlNode,
        parent: ViewGroup,
        viewIdMap: MutableMap<String, Int>
    ) {
        val v = buildWidgetView(node.tagName, node.attrs) ?: return
        node.view = v

        // Assign view IDs: name-based if android:id exists, auto-generated otherwise
        val idName = node.attrs["android:id"]?.removePrefix("@+id/")?.removePrefix("@id/")
        if (idName.isNullOrBlank()) {
            v.id = View.generateViewId()
        } else {
            viewIdMap[idName]?.let { v.id = it } ?: run {
                val generatedId = View.generateViewId()
                v.id = generatedId
                viewIdMap[idName] = generatedId
            }
        }

        // Measure natural size for checkboxes etc.
        if (v is CompoundButton) {
            v.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            node.naturalW = v.measuredWidth
            node.naturalH = v.measuredHeight
        }

        val lp: ViewGroup.LayoutParams = when (parent) {
            is ConstraintLayout -> {
                ConstraintLayout.LayoutParams(
                    node.rect.width().coerceAtLeast(0),
                    node.rect.height().coerceAtLeast(0)
                ).also { p ->
                    p.leftMargin = node.rect.left
                    p.topMargin = node.rect.top
                    applyConstraintLayoutParams(p, node.attrs)
                }
            }
            else -> {
                FrameLayout.LayoutParams(node.rect.width(), node.rect.height()).also { p ->
                    p.leftMargin = node.rect.left
                    p.topMargin = node.rect.top
                }
            }
        }
        parent.addView(v, lp)

        node.children.forEach { child ->
            buildViewTreeWithIdMap(child, parent, viewIdMap)
        }
    }

    /**
     * Re-resolves constraint target IDs to real view IDs.
     * After buildViewTreeWithIdMap has run, all views exist, so
     * XML nodes' android:id values are mapped to view objects to connect constraint targets.
     */
    private fun resolveConstraintViewIds(node: XmlNode, viewIdMap: Map<String, Int>) {
        val v = node.view ?: return
        val lp = v.layoutParams
        if (lp is ConstraintLayout.LayoutParams) {
            val attrs = node.attrs
            fun resolve(ref: String?): Int {
                if (ref.isNullOrBlank()) return ConstraintLayout.LayoutParams.UNSET
                val s = ref.trim()
                return when {
                    s.equals("parent", ignoreCase = true) -> ConstraintLayout.LayoutParams.PARENT_ID
                    s.startsWith("@+id/") || s.startsWith("@id/") -> {
                        val idName = s.removePrefix("@+id/").removePrefix("@id/")
                        viewIdMap[idName] ?: ConstraintLayout.LayoutParams.UNSET
                    }
                    else -> ConstraintLayout.LayoutParams.UNSET
                }
            }
            attrs["layout_constraintTop_toTopOf"]?.let { lp.topToTop = resolve(it) }
            attrs["layout_constraintTop_toBottomOf"]?.let { lp.topToBottom = resolve(it) }
            attrs["layout_constraintBottom_toTopOf"]?.let { lp.bottomToTop = resolve(it) }
            attrs["layout_constraintBottom_toBottomOf"]?.let { lp.bottomToBottom = resolve(it) }
            attrs["layout_constraintLeft_toLeftOf"]?.let { lp.leftToLeft = resolve(it) }
            attrs["layout_constraintLeft_toRightOf"]?.let { lp.leftToRight = resolve(it) }
            attrs["layout_constraintStart_toStartOf"]?.let { lp.startToStart = resolve(it) }
            attrs["layout_constraintStart_toEndOf"]?.let { lp.startToEnd = resolve(it) }
            attrs["layout_constraintRight_toLeftOf"]?.let { lp.rightToLeft = resolve(it) }
            attrs["layout_constraintRight_toRightOf"]?.let { lp.rightToRight = resolve(it) }
            attrs["layout_constraintEnd_toStartOf"]?.let { lp.endToStart = resolve(it) }
            attrs["layout_constraintEnd_toEndOf"]?.let { lp.endToEnd = resolve(it) }
            attrs["layout_constraintBaseline_toBaselineOf"]?.let { lp.baselineToBaseline = resolve(it) }
        }
        node.children.forEach { resolveConstraintViewIds(it, viewIdMap) }
    }

    // =========================================================================
    // Undo / Redo
    // =========================================================================

    private fun pushUndo() {
        val xml = targetFile?.readText() ?: return
        if (undoStack.isNotEmpty() && undoStack.last() == xml) return
        undoStack.addLast(xml)
        if (undoStack.size > 100) undoStack.removeFirst()
        redoStack.clear()
        updateUndoRedoButtons()
    }

    private fun undoEdit() {
        if (undoStack.isEmpty()) return
        val current = targetFile?.readText() ?: ""
        redoStack.addLast(current)
        applyXmlSnapshot(undoStack.removeLast())
        updateUndoRedoButtons()
    }

    private fun redoEdit() {
        if (redoStack.isEmpty()) return
        val current = targetFile?.readText() ?: ""
        undoStack.addLast(current)
        applyXmlSnapshot(redoStack.removeLast())
        updateUndoRedoButtons()
    }

    private fun applyXmlSnapshot(xml: String) {
        suppressFileObserver = true
        targetFile?.writeText(xml)
        suppressFileObserver = false
        loadXmlToNodes()
        renderDesign()
        refreshWidgetPreview()
    }

    private fun updateUndoRedoButtons() {
        undoBtn?.alpha = if (undoStack.isEmpty()) 0.35f else 1f
        undoBtn?.isEnabled = undoStack.isNotEmpty()
        redoBtn?.alpha = if (redoStack.isEmpty()) 0.35f else 1f
        redoBtn?.isEnabled = redoStack.isNotEmpty()
    }

    private fun updateZoomLabel() {
        if (designCanvas == null) return
        zoomLabel?.text = "${Math.round(designCanvas.scale * 100)}%"
    }

    // =========================================================================
    // Watch XML files (auto-reflect external edits)
    // =========================================================================

    private val fileChangeDebounce = android.os.Handler(android.os.Looper.getMainLooper())
    private val fileChangeRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        loadXmlToNodes()
        renderDesign()
        refreshWidgetPreview()
        renderNativePreviewToBitmap()   // keep the real-View bitmap in sync too
    }

    private fun startFileObserver() {
        val f = targetFile ?: return
        fileObserver?.stopWatching()
        try {
            // Compose editor saves via tmp-file rename -> MOVED_TO / CREATE,
            // not just MODIFY. Watch all write-ish events and debounce.
            val mask = FileObserver.CLOSE_WRITE or FileObserver.MODIFY or
                FileObserver.MOVED_TO or FileObserver.CREATE or FileObserver.ATTRIB
            fileObserver = object : FileObserver(f.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (suppressFileObserver) return
                    fileChangeDebounce.removeCallbacks(fileChangeRunnable)
                    fileChangeDebounce.postDelayed(fileChangeRunnable, 250)
                }
            }.apply { startWatching() }
        } catch (e: Exception) {
            Log.w(TAG, "FileObserver start failed", e)
        }
    }

    private fun stopFileObserver() {
        fileObserver?.stopWatching()
        fileObserver = null
    }

    override fun onDestroy() {
        stopFileObserver()
        super.onDestroy()
    }

    // =========================================================================
    // Drawable preview
    // =========================================================================

    private fun showDrawablePreview(file: File) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#1E2227".toColorInt())
        }
        root.addView(makeTopBar(file.name, "Drawable preview"))
        root.addView(buildDrawablePreviewPanel(file).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        })
        root.addView(makeInfoBar(file))
        setContentView(root)
    }

    private fun buildDrawablePreviewPanel(file: File): View {
        val wrapper = FrameLayout(this).apply {
            setBackgroundColor("#0F1218".toColorInt())
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val checker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor("#F7F9FC".toColorInt())
                cornerRadius = dp(18f)
                setStroke(dp(1), "#D0D7DE".toColorInt())
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            minimumWidth = dp(96)
            minimumHeight = dp(96)
            maxWidth = dp(260)
            maxHeight = dp(260)
        }
        try {
            if (file.extension.lowercase() == "xml") preview.setImageDrawable(parseDrawableXml(file))
            else preview.setImageURI(Uri.fromFile(file))
        } catch (e: Exception) {
            Log.e(TAG, "Drawable preview error", e)
            return makeFallbackView("Drawable preview error: ${e.message}")
        }
        checker.addView(preview, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        checker.addView(TextView(this).apply {
            text = "${file.name}  (${file.length()} bytes)"
            textSize = 11f
            setTextColor("#57606A".toColorInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
        wrapper.addView(checker, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        return wrapper
    }

    private fun parseDrawableXml(file: File): Drawable {
        val xml = file.readText()
        val parser = Xml.newPullParser()
        parser.setInput(xml.reader())
        while (parser.eventType != XmlPullParser.START_TAG && parser.eventType != XmlPullParser.END_DOCUMENT) {
            parser.next()
        }
        if (parser.eventType == XmlPullParser.END_DOCUMENT) return ColorDrawable(Color.TRANSPARENT)
        val rootTag = parser.name?.lowercase().orEmpty()
        return when (rootTag) {
            "shape" -> parseShapeDrawable(xml)
            else -> runCatching {
                val drawableParser = Xml.newPullParser()
                drawableParser.setInput(xml.reader())
                while (drawableParser.eventType != XmlPullParser.START_TAG && drawableParser.eventType != XmlPullParser.END_DOCUMENT) {
                    drawableParser.next()
                }
                Drawable.createFromXml(resources, drawableParser)
            }.getOrElse {
                GradientDrawable().apply {
                    setColor("#90CAF9".toColorInt())
                    cornerRadius = dp(12f)
                    setStroke(dp(2), "#4F8EF7".toColorInt())
                }
            }
        }
    }

    private fun parseShapeDrawable(xml: String): Drawable {
        val parser = Xml.newPullParser()
        parser.setInput(xml.reader())
        val drawable = GradientDrawable()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val tag = parser.name?.lowercase().orEmpty()
                val attrs = collectAttrs(parser)
                when (tag) {
                    "shape" -> {
                        drawable.shape = when (attrs["shape"]?.lowercase()) {
                            "oval" -> GradientDrawable.OVAL
                            "line" -> GradientDrawable.LINE
                            "ring" -> GradientDrawable.RING
                            else -> GradientDrawable.RECTANGLE
                        }
                    }
                    "solid" -> drawable.setColor(parseColor(attrs["color"]) ?: "#90CAF9".toColorInt())
                    "stroke" -> drawable.setStroke(
                        parseDimen(attrs["width"])?.toInt() ?: dp(1),
                        parseColor(attrs["color"]) ?: "#4F8EF7".toColorInt()
                    )
                    "corners" -> drawable.cornerRadius = parseDimen(attrs["radius"]) ?: dp(8f)
                    "gradient" -> {
                        val start = parseColor(attrs["startColor"]) ?: "#90CAF9".toColorInt()
                        val end = parseColor(attrs["endColor"]) ?: "#4F8EF7".toColorInt()
                        drawable.setColors(intArrayOf(start, end))
                    }
                    "size" -> drawable.setSize(
                        parseDimen(attrs["width"])?.toInt() ?: dp(160),
                        parseDimen(attrs["height"])?.toInt() ?: dp(96)
                    )
                }
            }
            event = parser.next()
        }
        return drawable
    }

    private fun isDrawableResource(file: File): Boolean {
        val normalized = file.absolutePath.replace('\\', '/')
        if (normalized.contains("/res/drawable")) return true
        if (file.extension.lowercase() != "xml") return false
        return runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(file.readText().reader())
            while (parser.eventType != XmlPullParser.START_TAG && parser.eventType != XmlPullParser.END_DOCUMENT) {
                parser.next()
            }
            parser.name?.lowercase() in setOf("shape", "selector", "vector", "layer-list", "ripple", "animated-vector")
        }.getOrDefault(false)
    }

    // =========================================================================
    // Kotlin / general code viewer
    // =========================================================================

    private fun showCodeViewer(file: File) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#1E2227".toColorInt())
        }
        val isComposableFile = file.extension.lowercase() == "kt" &&
            file.readText().contains("@Composable", ignoreCase = true)

        val tabLabels = if (isComposableFile) listOf(
            "Source",
            "Compose Preview"
        ) else listOf("Source")
        val (_, tabViews) = makeTabBar(tabLabels)
        root.addView(makeTopBar(file.name, if (isComposableFile) {
            "Kotlin + Compose"
        } else {
            "Code viewer"
        }))
        root.addView(tabViews[0])

        if (isComposableFile) {
            val tabBar2 = makeTabBar(listOf(
                "Source",
                "Compose Preview"
            ))
            root.addView(tabBar2.first)
            val sourcePanel = buildSourcePanel(file)
            val composePanel = buildComposePreviewPanel(file)
            val container = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            }
            container.addView(sourcePanel)
            container.addView(composePanel.apply { visibility = View.GONE })
            root.addView(container)
            tabBar2.second[0].setOnClickListener {
                sourcePanel.visibility = View.VISIBLE
                composePanel.visibility = View.GONE
                highlightTab(tabBar2.second, 0)
            }
            tabBar2.second[1].setOnClickListener {
                sourcePanel.visibility = View.GONE
                composePanel.visibility = View.VISIBLE
                highlightTab(tabBar2.second, 1)
            }
        } else {
            root.addView(buildSourcePanel(file).apply {
                layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            })
        }
        root.addView(makeInfoBar(file))
        setContentView(root)
    }

    private fun buildComposePreviewPanel(file: File): View {
        val content = file.readText().orEmpty()
        val composablePattern = Regex("""@Composable\s*\n\s*(?:suspend\s+)?fun\s+(\w+)\s*\(""")
        val composableFuns = composablePattern.findAll(content).map { it.groupValues[1] }.toList()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor("#1E2227".toColorInt())
        }
        root.addView(TextView(this).apply {
            text = "Live Preview"
            setTextColor("#C9D1D9".toColorInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(12), dp(16), dp(4))
        })

        val composeView = ComposeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(300)).apply { setMargins(dp(12), 0, dp(12), 0) }
            setBackgroundColor("#0F1218".toColorInt())
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    if (composableFuns.isNotEmpty()) {
                        val firstFunc = extractFunctionContent(content, composableFuns.first())
                        val pattern = parseComposablePattern(firstFunc)
                        PreviewComposableHost(pattern)
                    } else {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "No composable to preview",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            }
        }
        root.addView(composeView)

        root.addView(TextView(this).apply {
            text = "Composable functions: ${composableFuns.size}"
            setTextColor("#C9D1D9".toColorInt())
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(16), dp(16), dp(4))
        })

        if (composableFuns.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "No @Composable functions detected.\n\nAdd @Composable annotation above a function to preview it."
                setTextColor("#8B949E".toColorInt())
                textSize = 13f
                setPadding(dp(16), dp(16), 0, 0)
            })
        } else {
            composableFuns.forEachIndexed { idx, funcName ->
                val funcContent = extractFunctionContent(content, funcName)
                val btn = Button(this).apply {
                    text = funcName
                    setTextColor("#4F8EF7".toColorInt())
                    textSize = 13f
                    setBackgroundColor("#191D25".toColorInt())
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                        leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(6)
                    }
                    setOnClickListener {
                        showComposablePreviewDialog(funcName, funcContent)
                        composeView.setContent {
                            MaterialTheme(colorScheme = darkColorScheme()) {
                                PreviewComposableHost(parseComposablePattern(funcContent))
                            }
                        }
                    }
                }
                root.addView(btn)
            }
        }
        root.addView(TextView(this).apply {
            text = "Rendered on-device with ComposeView"
            textSize = 10f
            setTextColor("#76839A".toColorInt())
            setPadding(dp(16), dp(8), 0, dp(16))
        })

        return ScrollView(this).apply { addView(root) }
    }

    private fun extractFunctionContent(text: String, funcName: String): String {
        val idx = text.indexOf("fun $funcName(")
        if (idx < 0) return ""
        val start = text.lastIndexOf('\n', idx) + 1
        var depth = 0
        var end = start
        var inString = false
        for (i in start until text.length) {
            val c = text[i]
            if (c == '"' && (i == 0 || text[i - 1] != '\\')) inString = !inString
            if (!inString) {
                if (c == '{') depth++
                else if (c == '}') { depth--; if (depth == 0) { end = i + 1; break } }
            }
        }
        if (end <= start) end = text.indexOf('\n', idx + 1).let { if (it < 0) text.length else it + 1 }
        return text.substring(start, end.coerceAtMost(text.length))
    }

    private fun showComposablePreviewDialog(funcName: String, funcContent: String) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor("#21252B".toColorInt())
        }
        body.addView(TextView(this).apply {
            text = "Composable Preview"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        body.addView(TextView(this).apply {
            text = "@Composable\nfun $funcName"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor("#46C07D".toColorInt())
            setPadding(0, dp(8), 0, 0)
        })

        val previewContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(360)).apply { topMargin = dp(8) }
            setBackgroundColor("#0F1218".toColorInt())
        }
        val composePreview = ComposeView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    PreviewComposableHost(parseComposablePattern(funcContent))
                }
            }
        }
        previewContainer.addView(composePreview)
        val codeScroll = ScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            visibility = View.GONE
        }
        val codeText = TextView(this).apply {
            text = funcContent.ifEmpty { "// ${"empty function"}" }
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(StudioUi.color(StudioUi.TextSoft))
            setLineSpacing(0f, 1.4f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        applyComposableSyntaxHighlighting(codeText)
        codeScroll.addView(codeText)
        previewContainer.addView(codeScroll)
        body.addView(previewContainer)
        body.addView(TextView(this).apply {
            text = "On-device ComposeView rendering (Material3 Dark theme)"
            textSize = 10f
            setTextColor("#76839A".toColorInt())
            setPadding(0, dp(6), 0, 0)
        })

        AlertDialog.Builder(this)
            .setView(body)
            .setPositiveButton("Close", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    private data class ComposablePattern(
        val hasText: Boolean = false,
        val hasButton: Boolean = false,
        val hasImage: Boolean = false,
        val hasTextField: Boolean = false,
        val hasColumn: Boolean = false,
        val hasRow: Boolean = false,
        val hasCard: Boolean = false,
        val hasLazyColumn: Boolean = false,
        val hasScaffold: Boolean = false,
        val hasTopBar: Boolean = false,
        val hasIcon: Boolean = false,
        val hasCheckbox: Boolean = false,
        val hasSwitch: Boolean = false,
        val hasSlider: Boolean = false,
        val hasProgress: Boolean = false,
        val textCount: Int = 0,
        val sampleTexts: List<String> = emptyList()
    )

    private fun parseComposablePattern(source: String): ComposablePattern {
        var p = ComposablePattern()
        p = p.copy(hasColumn = source.contains("Column(") || source.contains("Column {"))
        p = p.copy(hasRow = source.contains("Row(") || source.contains("Row {"))
        p = p.copy(hasCard = source.contains("Card(") || source.contains("Card {"))
        p = p.copy(hasButton = source.contains("Button(") || source.contains("Button {"))
        p = p.copy(hasTextField = source.contains("TextField(") || source.contains("TextField {"))
        p = p.copy(hasLazyColumn = source.contains("LazyColumn(") || source.contains("LazyColumn {"))
        p = p.copy(hasScaffold = source.contains("Scaffold(") || source.contains("Scaffold {"))
        p = p.copy(hasTopBar = source.contains("TopAppBar(") || source.contains("TopAppBar {"))
        p = p.copy(hasIcon = source.contains("Icon(") || source.contains("Icon {"))
        p = p.copy(hasCheckbox = source.contains("Checkbox(") || source.contains("Checkbox {"))
        p = p.copy(hasSwitch = source.contains("Switch(") || source.contains("Switch {"))
        p = p.copy(hasSlider = source.contains("Slider(") || source.contains("Slider {"))
        p = p.copy(hasProgress = source.contains("CircularProgressIndicator") || source.contains("LinearProgressIndicator"))
        val textMatches = Regex("""Text\(\s*"([^"]*?)"\s*[\),]""").findAll(source)
        val texts = textMatches.map { it.groupValues[1].take(30) }.filter { it.isNotBlank() }.toList()
        p = p.copy(hasText = texts.isNotEmpty() || source.contains("Text("), textCount = texts.size, sampleTexts = texts)
        return p
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun PreviewComposableHost(pattern: ComposablePattern) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopStart
        ) {
            if (pattern.hasScaffold) {
                Scaffold(
                    topBar = {
                        if (pattern.hasTopBar) {
                            TopAppBar(
                                title = { Text("Preview", fontWeight = FontWeight.Bold) },
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                                )
                            )
                        }
                    }
                ) { padding ->
                    composableContent(pattern, Modifier.padding(padding))
                }
            } else {
                composableContent(pattern, Modifier.fillMaxSize())
            }
        }
    }

    @Composable
    private fun composableContent(pattern: ComposablePattern, modifier: Modifier) {
        Column(
            modifier = modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (pattern.hasText && pattern.sampleTexts.isNotEmpty()) {
                pattern.sampleTexts.forEach { text ->
                    Text(text = text, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                }
            } else if (pattern.hasText) {
                Text(text = "Preview Text", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
            }
            if (pattern.hasButton) Button(onClick = {}) { Text("Button") }
            if (pattern.hasTextField) {
                OutlinedTextField(
                    value = "", onValueChange = {},
                    label = { Text("Input") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (pattern.hasCheckbox) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = false, onCheckedChange = {})
                    Spacer(Modifier.width(8.dp))
                    Text("Checkbox", fontSize = 14.sp)
                }
            }
            if (pattern.hasSwitch) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = false, onCheckedChange = {})
                    Spacer(Modifier.width(8.dp))
                    Text("Switch", fontSize = 14.sp)
                }
            }
            if (pattern.hasSlider) Slider(value = 0.5f, onValueChange = {})
            if (pattern.hasProgress) CircularProgressIndicator(modifier = Modifier.size(32.dp))
            if (pattern.hasCard) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(text = "Card Content", modifier = Modifier.padding(16.dp), fontSize = 14.sp)
                }
            }
            if (!pattern.hasText && !pattern.hasButton && !pattern.hasCard) {
                Text(
                    text = "@Composable preview rendering",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    private fun applyComposableSyntaxHighlighting(textView: TextView) {
        val text = textView.text?.toString() ?: return
        val highlighted = SpannableString(text)
        val src = text
        var ci = 0
        while (true) {
            val slIdx = src.indexOf("//", ci)
            val mlIdx = src.indexOf("/*", ci)
            when {
                slIdx >= 0 && (mlIdx < 0 || slIdx < mlIdx) -> {
                    val eol = src.indexOf('\n', slIdx + 2)
                    val end = if (eol < 0) src.length else eol
                    highlighted.setSpan(ForegroundColorSpan(StudioUi.color(StudioUi.TextSoft)),
                        slIdx, end, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ci = end
                }
                mlIdx >= 0 -> {
                    val close = src.indexOf("*/", mlIdx + 2)
                    val end = if (close < 0) src.length else close + 2
                    highlighted.setSpan(ForegroundColorSpan(StudioUi.color(StudioUi.TextSoft)),
                        mlIdx, end, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ci = end
                }
                else -> break
            }
        }
        val keywords = setOf("fun", "val", "var", "class", "object", "interface", "enum", "import",
            "package", "return", "if", "else", "when", "for", "while", "do", "try", "catch",
            "finally", "throw", "null", "true", "false", "private", "public", "protected",
            "internal", "override", "abstract", "open", "data", "sealed", "companion",
            "inline", "suspend", "operator", "infix", "tailrec", "annotation", "init",
            "constructor", "by", "as", "is", "in", "typealias", "reified", "crossinline",
            "noinline", "actual", "expect", "value", "where", "out", "this", "super",
            "get", "set", "field", "delegate", "composable")
        for (kw in keywords) {
            var idx = 0
            while (true) {
                idx = src.indexOf(kw, idx)
                if (idx < 0) break
                val before = if (idx > 0) src[idx - 1] else ' '
                val after = if (idx + kw.length < src.length) src[idx + kw.length] else ' '
                if (!before.isLetterOrDigit() && !after.isLetterOrDigit() && before != '_' && after != '_') {
                    highlighted.setSpan(ForegroundColorSpan(StudioUi.color(StudioUi.Purple)),
                        idx, idx + kw.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                idx += kw.length
            }
        }
        for (match in Regex("@\\w+").findAll(src)) {
            highlighted.setSpan(ForegroundColorSpan(StudioUi.color(StudioUi.Amber)),
                match.range.first, match.range.last + 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        var inStr = false; var strStart = 0
        for (i in src.indices) {
            val c = src[i]
            if (c == '"' && (i == 0 || src[i - 1] != '\\')) {
                if (!inStr) { inStr = true; strStart = i }
                else {
                    inStr = false
                    highlighted.setSpan(ForegroundColorSpan(StudioUi.color(StudioUi.Green)),
                        strStart, i + 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
                    val strContent = src.substring(strStart + 1, i)
                    var ti = 0
                    while (true) {
                        val tplStart = strContent.indexOf("\${", ti)
                        if (tplStart < 0) break
                        val tplEnd = strContent.indexOf('}', tplStart + 2)
                        if (tplEnd < 0) break
                        highlighted.setSpan(ForegroundColorSpan(StudioUi.color("#D19A66")),
                            strStart + 1 + tplStart, strStart + 1 + tplEnd + 1,
                            SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
                        ti = tplEnd + 1
                    }
                }
            }
        }
        for (match in Regex("\\b\\d+[\\.\\d]*[LfF]?\\b").findAll(src)) {
            highlighted.setSpan(ForegroundColorSpan(StudioUi.color("#D19A66")),
                match.range.first, match.range.last + 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        for (match in Regex("""fun\s+(\w+)\s*\(""").findAll(src)) {
            highlighted.setSpan(ForegroundColorSpan(StudioUi.color(StudioUi.ActiveBlue)),
                match.range.first + 4, match.range.last - 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val composeFunctions = setOf("Column", "Row", "Box", "Text", "Button", "Card", "Scaffold",
            "TopAppBar", "Icon", "Image", "TextField", "OutlinedTextField",
            "Checkbox", "Switch", "Slider", "CircularProgressIndicator",
            "LinearProgressIndicator", "LazyColumn", "LazyRow", "Surface",
            "Spacer", "Modifier", "remember", "mutableStateOf", "LaunchedEffect",
            "rememberCoroutineScope")
        for (fn in composeFunctions) {
            var idx = 0
            while (true) {
                idx = src.indexOf(fn, idx)
                if (idx < 0) break
                val before = if (idx > 0) src[idx - 1] else ' '
                if (!before.isLetterOrDigit() && before != '_') {
                    highlighted.setSpan(ForegroundColorSpan(StudioUi.color("#56B6C2")),
                        idx, idx + fn.length, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                idx += fn.length
            }
        }
        for (match in Regex("""import\s+([\w.]+)""").findAll(src)) {
            highlighted.setSpan(ForegroundColorSpan(StudioUi.color("#56B6C2")),
                match.range.first + 7, match.range.last + 1, SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        textView.text = highlighted
    }

    // =========================================================================
    // XML attribute editor
    // =========================================================================

    private fun showXmlPropertyEditor(file: File) {
        val source = file.readText().orEmpty()
        val views = parseXmlViews(source)
        if (views.isEmpty()) {
            showToast("No editable widgets found.")
            return
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }
        body.addView(TextView(this).apply {
            text = "Select Widget"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        val widgetList = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@LayoutPreviewActivity)
            layoutParams = LinearLayout.LayoutParams(-1, dp(200)).apply { topMargin = dp(8) }
            adapter = object : RecyclerView.Adapter<WidgetViewHolder>() {
                override fun getItemCount() = views.size
                override fun onCreateViewHolder(p: ViewGroup, t: Int) = WidgetViewHolder(
                    TextView(this@LayoutPreviewActivity).apply {
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        textSize = 13f
                        typeface = Typeface.MONOSPACE
                    }
                )
                override fun onBindViewHolder(h: WidgetViewHolder, i: Int) {
                    val (tag, id) = views[i]
                    (h.itemView as TextView).apply {
                        text = "<$tag${if (id.isNotBlank()) " android:id=\"$id\"" else ""}>"
                        setTextColor(StudioUi.color("#4F8EF7"))
                        setOnClickListener { showWidgetPropertyEditor(file, source, tag, id) }
                    }
                }
            }
        }
        body.addView(widgetList)
        AlertDialog.Builder(this)
            .setView(body)
            .setPositiveButton("Close", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    private data class ParsedView(val tag: String, val id: String)

    private fun parseXmlViews(xml: String): List<ParsedView> {
        val views = mutableListOf<ParsedView>()
        val viewRegex = Regex("<(\\w+)\\s[^>]*?>")
        for (match in viewRegex.findAll(xml)) {
            val tag = match.groupValues[1]
            if (tag.startsWith("/") || tag.equals("?xml", ignoreCase = true) ||
                tag.equals("resources", ignoreCase = true) || tag.equals("selector", ignoreCase = true)) continue
            val element = match.value
            val idMatch = Regex("""android:id\s*=\s*"@\+id/(\w+)""").find(element)
            val id = idMatch?.groupValues?.get(1).orEmpty()
            views.add(ParsedView(tag, if (id.isNotBlank()) "@+id/$id" else ""))
        }
        return views
    }

    private class WidgetViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView)

    private fun showWidgetPropertyEditor(file: File, source: String, tag: String, id: String) {
        val attrPattern = Regex("""${tag}[^>]*?(android:(\w+))\s*=\s*"([^"]*)"""")
        val attrs = attrPattern.findAll(source).map {
            it.groupValues[2] to it.groupValues[3]
        }.toMap().toMutableMap()

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }
        body.addView(TextView(this).apply {
            text = "<$tag> Property Editor"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })

        val textTags = setOf("TextView", "EditText", "Button", "ImageButton",
            "AutoCompleteTextView", "MultiAutoCompleteTextView", "CheckBox",
            "RadioButton", "ToggleButton", "TextInputEditText", "SearchView")
        val isTextWidget = tag in textTags

        data class PropDef(
            val key: String,
            val label: String,
            val type: String,
            val enums: List<String> = emptyList(),
            val visibility: String = "all"
        )

        val allPropDefs = mutableListOf(
            PropDef("text", "Text", "text", visibility = "textOnly"),
            PropDef("hint", "Hint", "text", visibility = "textOnly"),
            PropDef("textColor", "Text Color", "color"),
            PropDef("textSize", "Text Size (sp)", "text"),
            PropDef("textStyle", "Text Style", "enum",
                enums = listOf("normal", "bold", "italic")),
            PropDef("gravity", "Gravity", "enum",
                enums = listOf("left", "center", "right", "top", "bottom",
                    "center_vertical", "center_horizontal", "fill")),
            PropDef("lines", "Lines", "integer", visibility = "textOnly"),
            PropDef("singleLine", "SingleLine", "boolean", visibility = "textOnly"),
            PropDef("layout_width", "Width", "enum",
                enums = listOf("match_parent", "wrap_content", "100dp", "150dp", "200dp", "250dp", "300dp")),
            PropDef("layout_height", "Height", "enum",
                enums = listOf("match_parent", "wrap_content", "40dp", "48dp", "56dp", "100dp", "150dp", "200dp", "250dp")),
            PropDef("layout_weight", "Weight (layout)", "float"),
            PropDef("layout_margin", "Margin (dp)", "text"),
            PropDef("layout_marginLeft", "MarginLeft", "text"),
            PropDef("layout_marginTop", "MarginTop", "text"),
            PropDef("layout_marginRight", "MarginRight", "text"),
            PropDef("layout_marginBottom", "MarginBottom", "text"),
            PropDef("padding", "Padding (dp)", "text"),
            PropDef("paddingLeft", "PaddingLeft", "text"),
            PropDef("paddingTop", "PaddingTop", "text"),
            PropDef("paddingRight", "PaddingRight", "text"),
            PropDef("paddingBottom", "PaddingBottom", "text"),
            PropDef("background", "Background", "color"),
            PropDef("backgroundTint", "BackgroundTint", "color"),
            PropDef("elevation", "Elevation (dp)", "text"),
            PropDef("alpha", "Alpha", "enum",
                enums = listOf("1.0", "0.9", "0.8", "0.7", "0.5", "0.3", "0.1")),
            PropDef("rotation", "Rotation (deg)", "text"),
            PropDef("scaleX", "ScaleX", "float"),
            PropDef("scaleY", "ScaleY", "float"),
            PropDef("visibility", "Visibility", "enum",
                enums = listOf("visible", "invisible", "gone")),
            PropDef("enabled", "Enabled", "boolean"),
            PropDef("clickable", "Clickable", "boolean"),
            PropDef("focusable", "Focusable", "boolean"),
            PropDef("selected", "Selected", "boolean"),
            PropDef("src", "Src/Drawable", "text", visibility = "textOnly"),
            PropDef("scaleType", "ScaleType", "enum",
                enums = listOf("fitCenter", "centerCrop", "center", "fitXY", "fitStart", "fitEnd"),
                visibility = "textOnly"),
            PropDef("max", "Max", "integer"),
            PropDef("progress", "Progress", "integer"),
            PropDef("drawableLeft", "Icon Left", "text"),
            PropDef("drawableRight", "Icon Right", "text"),
            PropDef("drawableTop", "Icon Top", "text"),
            PropDef("drawableBottom", "Icon Bottom", "text"),
            PropDef("minWidth", "MinWidth(dp)", "text"),
            PropDef("minHeight", "MinHeight(dp)", "text"),
            PropDef("letterSpacing", "LetterSpacing", "float"),
            PropDef("lineSpacingExtra", "LineSpacing", "float")
        )
        val filteredDefs = allPropDefs.filter { p ->
            p.visibility == "all" || (p.visibility == "textOnly" && isTextWidget)
        }

        val scrollBody = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }
        val propsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scrollBody.addView(propsContainer)

        val editFields = mutableListOf<Pair<String, EditText>>()
        val colorChips = mutableListOf<View>()
        val previewWidget = FrameLayout(this)
        var currentPreview: View? = null

        fun updatePreview() {
            previewWidget.removeAllViews()
            val paramsMap = mutableMapOf<String, String>()
            for ((key, et) in editFields) paramsMap[key] = et.text.toString()
            val w = createPreviewWidget(tag, paramsMap)
            currentPreview = w
            val lp = FrameLayout.LayoutParams(
                paramsMap["layout_width"]?.let { parseDimension(it) } ?: dp(200),
                paramsMap["layout_height"]?.let { parseDimension(it) } ?: dp(48)
            ).apply {
                gravity = parseGravity(paramsMap["gravity"])
                val m = paramsMap["layout_margin"]
                if (m != null && m.isNotBlank()) {
                    val mMargin = parseDimension(m)
                    setMargins(mMargin, mMargin, mMargin, mMargin)
                }
            }
            previewWidget.addView(w, lp)
            val bg = paramsMap["background"] ?: ""
            if (bg.isNotBlank()) {
                try { w.setBackgroundColor(Color.parseColor(bg)) } catch (_: Exception) {}
            } else {
                w.setBackgroundColor(StudioUi.color(StudioUi.Surface))
            }
            val el = paramsMap["elevation"]
            if (!el.isNullOrBlank()) {
                try { w.elevation = parseDimension(el).toFloat() } catch (_: Exception) {}
            }
        }

        for (prop in filteredDefs) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val label = TextView(this).apply {
                text = prop.label
                textSize = 11f
                setTextColor(StudioUi.color(StudioUi.TextSoft))
                layoutParams = LinearLayout.LayoutParams(0, -2, 0.6f)
            }
            row.addView(label)

            when (prop.type) {
                "boolean" -> {
                    val sw = Switch(this).apply {
                        isChecked = attrs[prop.key]?.let { it.equals("true", ignoreCase = true) } ?: false
                        textSize = 10f
                        setTextColor(Color.WHITE)
                        setOnCheckedChangeListener { _, isChecked ->
                            attrs[prop.key] = if (isChecked) "true" else "false"
                            updatePreview()
                        }
                    }
                    row.addView(sw)
                }
                "color" -> {
                    val edit = EditText(this).apply {
                        setText(attrs[prop.key].orEmpty())
                        textSize = 11f
                        setTextColor(Color.WHITE)
                        setBackgroundColor(StudioUi.color(StudioUi.Surface))
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                        layoutParams = LinearLayout.LayoutParams(0, -2, 0.4f)
                        isSingleLine = true
                        addTextChangedListener(object : android.text.TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                            override fun afterTextChanged(s: android.text.Editable?) { updatePreview() }
                        })
                    }
                    val colorChip = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { leftMargin = dp(4) }
                        setBackgroundColor(attrs[prop.key]?.let {
                            try { Color.parseColor(it) } catch (_: Exception) { 0 }
                        } ?: 0)
                    }
                    val colorPickerBtn = TextView(this).apply {
                        text = "#"
                        textSize = 14f
                        setPadding(dp(4), 0, dp(4), 0)
                        setOnClickListener { showColorPickerDialog { hex -> edit.setText(hex) } }
                    }
                    row.addView(edit)
                    row.addView(colorChip)
                    row.addView(colorPickerBtn)
                    editFields.add(prop.key to edit)
                    colorChips.add(colorChip)
                }
                "enum" -> {
                    val currentVal = attrs[prop.key].orEmpty()
                    val dropdown = TextView(this).apply {
                        text = currentVal.ifBlank { "Select..." }
                        textSize = 11f
                        setTextColor(Color.WHITE)
                        setBackgroundColor(StudioUi.color(StudioUi.Surface))
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        gravity = Gravity.CENTER_VERTICAL
                        ellipsize = TextUtils.TruncateAt.END
                        maxLines = 1
                        setOnClickListener {
                            showEnumPickerDialog(prop.label, prop.enums, currentVal) { selected ->
                                text = selected
                                attrs[prop.key] = selected
                                for ((k, et) in editFields) if (k == prop.key) et.setText(selected)
                                updatePreview()
                            }
                        }
                    }
                    val hiddenEdit = EditText(this).apply {
                        setText(currentVal)
                        visibility = View.GONE
                    }
                    row.addView(dropdown)
                    row.addView(hiddenEdit)
                    editFields.add(prop.key to hiddenEdit)
                }
                else -> {
                    val edit = EditText(this).apply {
                        setText(attrs[prop.key].orEmpty())
                        textSize = 11f
                        setTextColor(Color.WHITE)
                        setBackgroundColor(StudioUi.color(StudioUi.Surface))
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                        layoutParams = LinearLayout.LayoutParams(0, -2, 0.4f)
                        isSingleLine = true
                        inputType = when (prop.type) {
                            "integer" -> InputType.TYPE_CLASS_NUMBER
                            "float" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                            else -> InputType.TYPE_CLASS_TEXT
                        }
                        addTextChangedListener(object : android.text.TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                            override fun afterTextChanged(s: android.text.Editable?) { updatePreview() }
                        })
                    }
                    row.addView(edit)
                    editFields.add(prop.key to edit)
                }
            }
            propsContainer.addView(row)
        }

        propsContainer.addView(TextView(this).apply {
            text = "Custom Attributes"
            textSize = 11f
            setTextColor(StudioUi.color("#4F8EF7"))
            setPadding(0, dp(12), 0, dp(4))
        })
        val customRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        val customKeyEdit = EditText(this).apply {
            hint = "attr name"
            textSize = 11f
            setTextColor(Color.WHITE)
            setHintTextColor(StudioUi.color(StudioUi.TextSoft))
            setBackgroundColor(StudioUi.color(StudioUi.Surface))
            setPadding(dp(6), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, -2, 0.5f)
            isSingleLine = true
        }
        val customValEdit = EditText(this).apply {
            hint = "value"
            textSize = 11f
            setTextColor(Color.WHITE)
            setHintTextColor(StudioUi.color(StudioUi.TextSoft))
            setBackgroundColor(StudioUi.color(StudioUi.Surface))
            setPadding(dp(6), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, -2, 0.5f)
            isSingleLine = true
        }
        val addBtn = Button(this).apply {
            text = "+"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(StudioUi.color(StudioUi.ActiveBlue))
            setPadding(dp(6), dp(2), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(4) }
        }
        customRow.addView(customKeyEdit)
        customRow.addView(customValEdit)
        customRow.addView(addBtn)
        propsContainer.addView(customRow)

        propsContainer.addView(TextView(this).apply {
            text = "\nLive Preview"
            textSize = 12f
            setTextColor(StudioUi.color("#4F8EF7"))
            setPadding(0, dp(12), 0, dp(4))
        })
        previewWidget.apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(120)).apply { topMargin = dp(4) }
            setBackgroundColor(StudioUi.color(StudioUi.Ink))
        }
        propsContainer.addView(previewWidget)
        updatePreview()

        addBtn.setOnClickListener {
            val k = customKeyEdit.text.toString().trim()
            val v = customValEdit.text.toString().trim()
            if (k.isNotBlank() && v.isNotBlank()) {
                attrs[k] = v
                customKeyEdit.setText(""); customValEdit.setText("")
                showToast("$k=\"$v\" " + "added")
                updatePreview()
            }
        }

        body.addView(scrollBody)

        AlertDialog.Builder(this)
            .setView(body)
            .setPositiveButton("Apply") { _, _ ->
                var newXml = source
                for ((key, edit) in editFields) {
                    val newVal = edit.text.toString()
                    val oldVal = attrs[key] ?: ""
                    if (newVal != oldVal) {
                        if (newVal.isBlank() && oldVal.isNotBlank()) {
                            newXml = newXml.replace(Regex("""\s+android:$key\s*=\s*"${Regex.escape(oldVal)}""""), "")
                        } else if (oldVal.isNotBlank()) {
                            newXml = newXml.replace("""android:$key="$oldVal"""", """android:$key="$newVal"""")
                        } else {
                            when {
                                key == "layout_width" || key == "layout_height" -> {}
                                else -> newXml = newXml.replaceFirst("<$tag", "<$tag\n        android:$key=\"$newVal\"")
                            }
                        }
                    }
                }
                file.writeText(newXml)
                showToast("XML updated. Refresh preview.")
            }
            .setNegativeButton("Cancel", null)
            .show()
            .window?.let { w ->
                w.setBackgroundDrawable(
                    GradientDrawable().apply {
                        setColor(StudioUi.color(StudioUi.Surface2))
                        cornerRadius = 16f
                    }
                )
                w.setLayout(
                    (resources.displayMetrics.widthPixels * 0.92).toInt(),
                    (resources.displayMetrics.heightPixels * 0.85).toInt()
                )
            }
    }

    private val presetColors = listOf(
        "#FF0000" to "Red", "#00FF00" to "Green", "#0000FF" to "Blue",
        "#FFFF00" to "Yellow", "#FF00FF" to "Magenta", "#00FFFF" to "Cyan",
        "#FFFFFF" to "White", "#000000" to "Black", "#808080" to "Gray",
        "#FF5722" to "DeepOrange", "#4CAF50" to "Green500", "#2196F3" to "Blue500",
        "#9C27B0" to "Purple", "#FF9800" to "Orange", "#795548" to "Brown",
        "#607D8B" to "BlueGray", "#E91E63" to "Pink", "#3F51B5" to "Indigo",
        "#009688" to "Teal", "#21252B" to "EditorBG", "#0F1218" to "DarkBG"
    )

    private fun showColorPickerDialog(onColorSelected: (String) -> Unit) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }
        body.addView(TextView(this).apply {
            text = "Pick a Color"
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        val hexInput = EditText(this).apply {
            hint = "#RRGGBB"
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(StudioUi.color(StudioUi.TextSoft))
            setBackgroundColor(StudioUi.color(StudioUi.Surface))
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            isSingleLine = true
        }
        body.addView(hexInput)
        val chipGrid = GridLayout(this).apply {
            columnCount = 6
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        }
        for ((hex, name) in presetColors) {
            val chip = FrameLayout(this).apply {
                layoutParams = GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED, 1f),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f)
                ).apply {
                    width = dp(40); height = dp(40)
                    setMargins(dp(3), dp(3), dp(3), dp(3))
                }
                setBackgroundColor(Color.parseColor(hex))
                setOnClickListener { hexInput.setText(hex) }
            }
            chipGrid.addView(chip)
        }
        body.addView(chipGrid)
        AlertDialog.Builder(this)
            .setView(body)
            .setPositiveButton("Select") { _, _ ->
                val h = hexInput.text.toString().trim()
                if (h.isNotBlank()) onColorSelected(h)
            }
            .setNegativeButton("Cancel", null)
            .show()
            .window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(StudioUi.color(StudioUi.Surface2))
                    cornerRadius = 16f
                }
            )
    }

    private fun showEnumPickerDialog(
        title: String, options: List<String>, current: String,
        onSelected: (String) -> Unit
    ) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(StudioUi.color(StudioUi.Surface2))
        }
        body.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        val list = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(250)).apply { topMargin = dp(8) }
            divider = ColorDrawable(StudioUi.color(StudioUi.Border))
            dividerHeight = 1
            adapter = ArrayAdapter(this@LayoutPreviewActivity,
                android.R.layout.simple_list_item_1, options).apply {
                setDropDownViewResource(android.R.layout.simple_list_item_1)
            }
        }
        body.addView(list)
        val dialog = AlertDialog.Builder(this)
            .setView(body)
            .setPositiveButton("Cancel", null)
            .show()
        list.setOnItemClickListener { _, _, position, _ ->
            onSelected(options[position])
            dialog.dismiss()
        }
        dialog.window?.setBackgroundDrawable(
            GradientDrawable().apply {
                setColor(StudioUi.color(StudioUi.Surface2))
                cornerRadius = 16f
            }
        )
    }

    private fun createPreviewWidget(tag: String, params: MutableMap<String, String>): View {
        return when (tag) {
            "Button" -> Button(this).apply {
                text = params["text"].orEmpty().ifBlank { "Button" }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, params["textSize"]?.toFloatOrNull() ?: 14f)
                try { setTextColor(Color.parseColor(params["textColor"])) } catch (_: Exception) {}
            }
            "EditText" -> EditText(this).apply {
                setText(params["text"].orEmpty().ifBlank { "input" })
                hint = params["hint"].orEmpty()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, params["textSize"]?.toFloatOrNull() ?: 14f)
            }
            "CheckBox" -> CheckBox(this).apply { text = params["text"].orEmpty().ifBlank { "Check" } }
            "RadioButton" -> RadioButton(this).apply { text = params["text"].orEmpty().ifBlank { "Radio" } }
            "Switch" -> Switch(this).apply { text = params["text"].orEmpty().ifBlank { "Switch" } }
            "ToggleButton" -> ToggleButton(this).apply {
                textOn = params["textOn"].orEmpty().ifBlank { "ON" }
                textOff = params["textOff"].orEmpty().ifBlank { "OFF" }
            }
            "ProgressBar" -> ProgressBar(this)
            "SeekBar" -> SeekBar(this)
            "RatingBar" -> RatingBar(this).apply { numStars = 5; stepSize = 1f }
            "ImageView" -> ImageView(this).apply { setBackgroundColor(StudioUi.color(StudioUi.Surface2)) }
            "ImageButton" -> ImageButton(this).apply { setBackgroundColor(StudioUi.color(StudioUi.Surface2)) }
            "Spinner" -> Spinner(this)
            "SearchView" -> SearchView(this)
            else -> TextView(this).apply {
                text = params["text"].orEmpty().ifBlank { "<$tag>" }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, params["textSize"]?.toFloatOrNull() ?: 14f)
                try { setTextColor(Color.parseColor(params["textColor"])) }
                catch (_: Exception) { setTextColor(Color.WHITE) }
                params["gravity"]?.takeIf { it.isNotBlank() }?.let { gravity = parseGravity(it) }
                setPadding(
                    params["paddingLeft"]?.let { parseDimension(it) } ?: dp(8),
                    params["paddingTop"]?.let { parseDimension(it) } ?: dp(6),
                    params["paddingRight"]?.let { parseDimension(it) } ?: dp(8),
                    params["paddingBottom"]?.let { parseDimension(it) } ?: dp(6)
                )
                params["background"]?.takeIf { it.isNotBlank() }?.let {
                    try { setBackgroundColor(Color.parseColor(it)) } catch (_: Exception) {}
                }
            }
        }
    }

    // =========================================================================
    // Utility helpers
    // =========================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun parseDimension(raw: String?): Int = parseDimen(raw)?.toInt() ?: 0

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showError(message: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor("#1E2227".toColorInt())
            addView(TextView(this@LayoutPreviewActivity).apply {
                text = message
                textSize = 15f
                setTextColor(Color.WHITE)
            })
        }
        setContentView(root)
    }

    private fun makeFallbackView(message: String): View {
        return TextView(this).apply {
            text = message
            textSize = 12f
            setTextColor("#8B949E".toColorInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
    }

    private fun makeTopBar(title: String, subtitle: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(8))
            setBackgroundColor("#21252B".toColorInt())
            addView(TextView(this@LayoutPreviewActivity).apply {
                text = title
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
            })
            addView(TextView(this@LayoutPreviewActivity).apply {
                text = subtitle
                textSize = 11f
                setTextColor("#8B949E".toColorInt())
            })
        }
    }

    private fun makeInfoBar(file: File): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setBackgroundColor("#1B1F24".toColorInt())
            addView(TextView(this@LayoutPreviewActivity).apply {
                text = file.name
                textSize = 11f
                setTextColor("#8B949E".toColorInt())
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            addView(TextView(this@LayoutPreviewActivity).apply {
                text = "${file.length()} B"
                textSize = 11f
                setTextColor("#8B949E".toColorInt())
            })
        }
    }

    private fun makeTabBar(labels: List<String>): Pair<View, List<TextView>> {
        val bar = LinearLayout(this).apply { setBackgroundColor("#1B1F24".toColorInt()) }
        val tabs = labels.mapIndexed { i, label ->
            TextView(this).apply {
                text = label
                setPadding(dp(20), dp(10), dp(20), dp(10))
                textSize = 12f
                setTextColor(if (i == 0) Color.WHITE else Color.LTGRAY)
                setBackgroundColor(if (i == 0) "#4F8EF7".toColorInt() else Color.TRANSPARENT)
            }.also { bar.addView(it) }
        }
        return bar to tabs
    }

    private fun highlightTab(tabs: List<TextView>, index: Int) {
        for (i in tabs.indices) {
            val tv = tabs[i]
            tv.setTextColor(if (i == index) Color.WHITE else Color.LTGRAY)
            tv.setBackgroundColor(if (i == index) "#4F8EF7".toColorInt() else Color.TRANSPARENT)
        }
    }

    private fun buildSourcePanel(file: File): View {
        return ScrollView(this).apply {
            setBackgroundColor("#0F1218".toColorInt())
            addView(TextView(this@LayoutPreviewActivity).apply {
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setTextColor("#C9D1D9".toColorInt())
                setTextIsSelectable(true)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                text = file.readText()
            })
        }
    }
}