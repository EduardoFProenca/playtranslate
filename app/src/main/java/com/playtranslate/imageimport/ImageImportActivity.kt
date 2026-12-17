package com.playtranslate.imageimport

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.playtranslate.DetectionLog
import com.playtranslate.OcrTokenScope
import com.playtranslate.OverlayMode
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.applyEdgeToEdge
import com.playtranslate.applyTheme
import com.playtranslate.camera.CameraGearMenu
import com.playtranslate.camera.CameraRegionUi
import com.playtranslate.language.SourceLanguageProfiles
import com.playtranslate.ocr.registry.OcrModelManager
import com.playtranslate.ocr.registry.selectionToken
import com.playtranslate.themeColor
import com.playtranslate.ui.DismissReason
import com.playtranslate.ui.OverlayAlert
import com.playtranslate.ui.OverlayRenderConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The import-image translation tool (Settings → Tools → Import image, plus
 * the system share sheet's ACTION_SEND image target): pick an image from the
 * photo library, the file browser, or the clipboard, and review it through
 * the camera tool's frozen-snapshot experience — OCR + translation, overlay
 * boxes over the letterboxed image, the capture result panel, word lookup,
 * region crop, and a gear menu whose Language/OCR/Overlays selections are
 * the import tool's OWN scope (inheriting the global until set).
 *
 * Standalone full-bleed activity like CameraActivity — NOT a
 * SettingsSubPageActivity: insets pad only the floating controls; the image
 * extends behind the system bars.
 */
class ImageImportActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var session: ImageImportSession
    private lateinit var controller: ImageReviewController
    private var gearMenu: CameraGearMenu? = null

    private lateinit var landingGroup: LinearLayout
    private lateinit var pasteChip: Button
    private lateinit var pageChip: LinearLayout
    private lateinit var pageLabel: android.widget.TextView
    private lateinit var prevPage: android.widget.ImageButton
    private lateinit var nextPage: android.widget.ImageButton
    private var pageGrid: PageGridOverlay? = null

    /** Entered via the share sheet: dismissing the review finishes back to
     *  the sharing app instead of showing the picker landing. */
    private var fromShare = false

    /** Launched from a History capture card's thumbnail ([EXTRA_REOPEN_PATH]):
     *  review-only like a share — closing the review returns to History
     *  instead of stranding the user on the landing. */
    private var fromReopen = false

    /** Read-settings fingerprint (language configuration + the IMPORT-scoped
     *  OCR engine resolution); a diff on resume re-reads the retained image.
     *  The token matters for the pickers' not-yet-downloaded picks: the
     *  download screen persists the import token while this activity is
     *  paused. */
    private var sessionLangKey: String? = null

    /** The overlay render settings the review last drew with: Capture and
     *  overlay settings (minimum text size, Widen vertical text) can change
     *  them while we're paused, and boxes on screen must redraw. */
    private var sessionRenderConfig: OverlayRenderConfig? = null

    // Multi-select on both pickers: N picks review as an N-page document
    // (selection order = page order); a single pick keeps the full
    // image/PDF/CBZ routing. Both contracts return an EMPTY list on cancel.
    // PickMultipleVisualMedia's no-arg ctor uses the platform's own
    // selection limit.
    private val pickPhoto =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            if (uris.isNotEmpty()) loadFromUris(uris)
        }

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) loadFromUris(uris)
        }

    // Save the translated document: the picker returns a writable URI for
    // the chosen name, then the exporter streams every page into it.
    private val savePdf =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            onSaveTarget(uri, TranslatedDocumentExporter.Format.PDF)
        }

    private val saveCbz =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/vnd.comicbook+zip"),
        ) { uri ->
            onSaveTarget(uri, TranslatedDocumentExporter.Format.CBZ)
        }

    // A CBZ named *.zip is saved through a zip-typed picker: the provider
    // may otherwise "fix" the extension to match the declared type.
    private val saveZip =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            onSaveTarget(uri, TranslatedDocumentExporter.Format.CBZ)
        }

    /** Files picked on the landing for "Translate and save" (no review).
     *  Null whenever the save flow was started from an open review. */
    private var pendingSaveUris: List<Uri>? = null

    /** Display name of the single file picked for [pendingSaveUris]; null
     *  for several files (there is no one name to keep). */
    private var pendingSaveName: String? = null

    /** Display name of the document under review, resolved when it was
     *  opened (IO thread, hence volatile). Null when there is no single
     *  named file: pasted image, several images, a restored review. */
    @Volatile private var openedName: String? = null

    private val pickForSave =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) {
                pendingSaveUris = uris
                lifecycleScope.launch {
                    pendingSaveName = if (uris.size == 1) {
                        withContext(Dispatchers.IO) { displayNameOf(this@ImageImportActivity, uris[0]) }
                    } else null
                    showSaveChooser()
                }
            }
        }

    private var exportJob: Job? = null
    private var exportDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        applyTheme(this)
        applyEdgeToEdge(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_import)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)

        landingGroup = findViewById(R.id.importLandingGroup)
        pasteChip = findViewById(R.id.importPasteChip)
        // Chip views bind BEFORE the controller: its construction syncs
        // controls, which fans into updatePageChip.
        pageChip = findViewById(R.id.importPageChip)
        pageLabel = findViewById(R.id.importPageLabel)
        prevPage = findViewById(R.id.importPrevPage)
        nextPage = findViewById(R.id.importNextPage)

        // Only the floating controls avoid the system bars / cutout; the
        // image underneath stays full-bleed.
        val controls = findViewById<FrameLayout>(R.id.importControls)
        ViewCompat.setOnApplyWindowInsetsListener(controls) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // The panel's in-place edit needs the IME to overlay the image, not
        // resize the layout: the sheet lifts itself via its ime-inset bottom
        // margin, same as its over-game window mode.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        session = ImageImportSession(
            context = this,
            scope = lifecycleScope,
            overlayHost = findViewById(R.id.importOverlayHost),
            onSlowOcr = { maybeShowSlowOcrPrompt() },
            onSceneCompleted = { gen -> controller.onSceneCompleted(gen) },
        )
        controller = ImageReviewController(
            activity = this,
            session = session,
            backButton = findViewById(R.id.importBack),
            regionButton = findViewById(R.id.importRegionSelect),
            controlPill = findViewById(R.id.importControlPill),
            imageFrame = findViewById(R.id.importImageFrame),
            panelHost = findViewById(R.id.importPanelHost),
            regionUi = CameraRegionUi(
                activity = this,
                fullBleedHost = findViewById(R.id.importOverlayHost),
                controlsHost = controls,
            ),
            scope = lifecycleScope,
            onExit = { finish() },
            onReviewClosed = {
                if (fromShare || fromReopen) finish() else landingGroup.isVisible = true
            },
            onPageStateChanged = { updatePageChip() },
        )
        gearMenu = CameraGearMenu(
            activity = this,
            pill = findViewById(R.id.importControlPill),
            iconRow = findViewById(R.id.importPillIconRow),
            menuHost = findViewById(R.id.importPillMenu),
            gearButton = findViewById(R.id.importSettings),
            controlsHost = controls,
            onLanguageRow = {
                // Same target as the camera's Language row: the source picker
                // screen. Return lands in onResume, whose langKey diff
                // re-reads the retained image.
                com.playtranslate.ui.LanguageSetupActivity.selectionDelegate = null
                startActivity(
                    Intent(this, com.playtranslate.ui.LanguageSetupActivity::class.java)
                        .putExtra(
                            com.playtranslate.ui.LanguageSetupActivity.EXTRA_MODE,
                            com.playtranslate.ui.LanguageSetupActivity.MODE_SOURCE,
                        )
                )
            },
            onOcrRow = { showPillOcrPicker() },
            onCycleOverlayMode = { cycleOverlayFlavor() },
            // The import tool's own scoped selections label the rows.
            ocrScope = OcrTokenScope.IMPORT,
            overlayMode = { prefs.importOverlayMode },
        )
        sessionLangKey = langKey()
        sessionRenderConfig = OverlayRenderConfig.from(prefs)

        onBackPressedDispatcher.addCallback(this) {
            when {
                // Modals close first: the page grid, then the gear menu —
                // back never reaches the review under either.
                pageGrid?.isOpen == true -> pageGrid?.close()
                gearMenu?.isOpen == true -> gearMenu?.close()
                controller.isCropActive -> controller.cancelCrop()
                controller.isReviewing -> controller.dismissReview()
                else -> finish()
            }
        }

        pageGrid = PageGridOverlay(this, controls, lifecycleScope)
        prevPage.setOnClickListener { controller.goToPage(controller.currentPage - 1) }
        nextPage.setOnClickListener { controller.goToPage(controller.currentPage + 1) }
        pageLabel.setOnClickListener {
            val src = controller.pageSource ?: return@setOnClickListener
            pageGrid?.open(src, controller.currentPage) { page -> controller.goToPage(page) }
        }

        findViewById<Button>(R.id.importPickPhotos).setOnClickListener {
            pickPhoto.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        findViewById<Button>(R.id.importPickFiles).setOnClickListener {
            pickFile.launch(
                arrayOf(
                    "image/*",
                    "application/pdf",
                    "application/zip",
                    "application/x-cbz",
                    "application/vnd.comicbook+zip",
                ),
            )
        }
        pasteChip.setOnClickListener { pasteFromClipboard() }
        // From an open review: save THAT document.
        findViewById<ImageButton>(R.id.importSave).setOnClickListener {
            pendingSaveUris = null
            showSaveChooser()
        }
        // From the landing: pick, translate everything, save — no review.
        findViewById<Button>(R.id.importTranslateSave).setOnClickListener {
            pickForSave.launch(
                arrayOf(
                    "image/*",
                    "application/pdf",
                    "application/zip",
                    "application/x-cbz",
                    "application/vnd.comicbook+zip",
                ),
            )
        }

        // Entry routing: a share lands straight in review; a process-death
        // recreate restores from the review's own saved frame file (the
        // original URI's read grant rarely survives the process — SAF
        // grants die with it unless persisted, photo-picker/share/clipboard
        // grants are not persistable at all); the explicit-intent launch
        // shows the landing. The restore wins over re-reading a redelivered
        // share intent: same image, and the file read cannot hit a dead
        // grant. Frame files are per-cycle unique, so the restore target is
        // the SAVED path; the sweep collects orphans from crashed/killed
        // reviews while explicitly keeping that target.
        val restorePath = savedInstanceState?.getString(STATE_FRAME_PATH)
        lifecycleScope.launch(Dispatchers.IO) {
            ImageImportSession.sweepOrphanedFrames(this@ImageImportActivity, keepPath = restorePath)
            // Comic-archive working copies orphaned by a crash (their
            // review's close never ran) — same age gate as the frames.
            val cutoff = System.currentTimeMillis() - CBZ_SWEEP_AGE_MS
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith(CbzPageSource.TEMP_PREFIX) &&
                    f.lastModified() < cutoff
                ) {
                    runCatching { f.delete() }
                }
            }
        }
        val shareMime = intent?.type
        val sharedUri =
            if (intent?.action == Intent.ACTION_SEND &&
                (shareMime?.startsWith("image/") == true || shareMime == "application/pdf")
            ) {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            } else null
        // A History re-open is an app-private file in our own storage —
        // same decode path as the process-death restore (no URI grant to
        // die). The restore still wins: it is the same review, already in
        // progress. This activity is exported (share target), so the extra
        // is honored only inside the history image dir — an outside intent
        // can't point the review at an arbitrary path.
        val reopenPath = intent?.getStringExtra(EXTRA_REOPEN_PATH)?.takeIf { p ->
            runCatching {
                java.io.File(p).canonicalPath.startsWith(
                    com.playtranslate.translationlog.HistoryImageStore.imageDir(this)
                        .canonicalPath + java.io.File.separator
                )
            }.getOrDefault(false)
        }
        fromShare = sharedUri != null
        // Independent of which branch loads below: a process-death restore
        // of a re-opened review must still finish back to History on close,
        // exactly as fromShare persists across its own restore.
        fromReopen = reopenPath != null && sharedUri == null
        when {
            restorePath != null -> restoreFromFile(java.io.File(restorePath))
            sharedUri != null -> loadFromUri(sharedUri, shareMime)
            reopenPath != null -> restoreFromFile(java.io.File(reopenPath))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Null before the first cache publication or on a no-text review —
        // those restores degrade to the landing, which loses nothing.
        // SINGLE-IMAGE reviews only: documents are not retained across
        // process death by design (a one-page frame restore of page N would
        // masquerade as the whole document).
        session.currentFramePath()
            ?.takeIf { controller.isReviewing && controller.pageCount == 1 }
            ?.let { outState.putString(STATE_FRAME_PATH, it) }
    }

    override fun onPause() {
        super.onPause()
        // Modal menus don't survive leaving the screen — and a collapse
        // animation caught by the outgoing window transition reads as the
        // pill deforming mid-morph.
        gearMenu?.closeInstant()
    }

    override fun onResume() {
        super.onResume()
        controller.syncControls()
        val renderConfig = OverlayRenderConfig.from(prefs)
        val renderChanged = sessionRenderConfig != null && sessionRenderConfig != renderConfig
        sessionRenderConfig = renderConfig
        if (sessionLangKey != null && sessionLangKey != langKey()) {
            // Re-reads, and draws under the current render settings too.
            refreshAfterReadSettingsChange()
        } else if (renderChanged && controller.isReviewing && session.hasVisibleOverlays()) {
            // Gated like the flavor cycle: never resurrect boxes the user hid.
            session.showOverlays()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Clipboard reads require window focus (Android 10+); the DESCRIPTION
        // check is silent — the system's paste notice only fires on clip DATA
        // access, which waits for the chip tap.
        if (hasFocus) syncPasteChip()
    }

    override fun onDestroy() {
        exportDialog?.dismiss()
        exportDialog = null
        pageGrid?.destroy()
        pageGrid = null
        gearMenu?.destroy()
        gearMenu = null
        if (::controller.isInitialized) controller.release()
        super.onDestroy()
    }

    /** Re-derive the page chip from the controller's page + chrome state.
     *  Fired on page/count changes AND every syncControls (crop hides the
     *  chip with the rest of the chrome). */
    private fun updatePageChip() {
        if (!::controller.isInitialized) return
        val count = controller.pageCount
        val show = controller.isReviewing && count > 1 && !controller.isCropActive
        pageChip.isVisible = show
        if (!show) {
            if (pageGrid?.isOpen == true) pageGrid?.close()
            return
        }
        val current = controller.currentPage
        pageLabel.text = getString(R.string.image_import_page_chip, current + 1, count)
        prevPage.isEnabled = current > 0
        prevPage.alpha = if (current > 0) 1f else 0.35f
        nextPage.isEnabled = current < count - 1
        nextPage.alpha = if (current < count - 1) 1f else 0.35f
    }

    // ── Save translated document (PDF / CBZ) ────────────────────────────

    private fun showSaveChooser() {
        val fromLanding = pendingSaveUris != null
        if ((!fromLanding && !controller.isReviewing) || exportJob?.isActive == true) {
            pendingSaveUris = null
            return
        }
        val items = arrayOf(
            getString(R.string.image_import_save_pdf),
            getString(R.string.image_import_save_cbz),
        )
        // Original name + "_<target language>"; the dated PlayTranslate name
        // remains the fallback when there is no single original file name.
        val originalName = if (fromLanding) pendingSaveName else openedName
        val targetLang = prefs.targetLang
        AlertDialog.Builder(this)
            .setTitle(R.string.image_import_save_title)
            .setItems(items) { _, which ->
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                val fallback = "PlayTranslate-$stamp"
                if (which == 0) {
                    savePdf.launch(
                        ExportFileName.build(
                            originalName, targetLang, ExportFileName.Container.PDF, fallback,
                        ),
                    )
                } else {
                    val name = ExportFileName.build(
                        originalName, targetLang, ExportFileName.Container.ARCHIVE, fallback,
                    )
                    if (name.endsWith(".zip", ignoreCase = true)) saveZip.launch(name)
                    else saveCbz.launch(name)
                }
            }
            .setOnCancelListener {
                pendingSaveUris = null
                pendingSaveName = null
            }
            .show()
    }

    /** The save picker came back: [uri] is the file to write (null = the
     *  user backed out). Routes to the landing flow (picked files, no
     *  review) or to the open review's document. */
    private fun onSaveTarget(uri: Uri?, format: TranslatedDocumentExporter.Format) {
        val uris = pendingSaveUris
        pendingSaveUris = null
        pendingSaveName = null
        if (uri == null) return
        if (uris != null) {
            runExport(uri, format, cached = emptyMap(), ownsSource = true) { openUris(uris) }
        } else {
            val src = controller.pageSource ?: return
            // The page cache is main-thread-only: snapshot it before leaving.
            val cached = HashMap<Int, ImageImportSession.CachedScene>()
            for (i in 0 until src.pageCount) controller.cachedScene(i)?.let { cached[i] = it }
            runExport(uri, format, cached, ownsSource = false) { OpenResult.Ready(src) }
        }
    }

    /** Same routing as [loadFromUris], minus the review. Blocking — IO. */
    private fun openUris(uris: List<Uri>): OpenResult {
        if (uris.size == 1) return openPageSource(this, uris[0])
        val kinds = uris.map { uri ->
            val mime = runCatching { contentResolver.getType(uri) }.getOrNull()
            classifySource(mime, displayNameOf(this, uri))
        }
        return if (multiSelectionRejects(kinds)) {
            OpenResult.Failure(OpenResult.FailureReason.MIXED_SELECTION)
        } else {
            OpenResult.Ready(MultiImagePageSource(this, uris))
        }
    }

    private fun runExport(
        uri: Uri,
        format: TranslatedDocumentExporter.Format,
        cached: Map<Int, ImageImportSession.CachedScene>,
        ownsSource: Boolean,
        open: () -> OpenResult,
    ) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val label = TextView(this).apply { text = getString(R.string.image_import_export_opening) }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(label)
            addView(bar)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.image_import_export_title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> exportJob?.cancel() }
            .create()
        exportDialog = dialog
        dialog.show()

        exportJob = lifecycleScope.launch {
            var src: PageSource? = null
            var result: TranslatedDocumentExporter.Result? = null
            var error: Throwable? = null
            var openFailure: OpenResult.FailureReason? = null
            try {
                val opened = withContext(Dispatchers.IO) { open() }
                if (opened is OpenResult.Ready) {
                    src = opened.source
                    val total = opened.source.pageCount
                    bar.isIndeterminate = false
                    bar.max = total
                    label.text = getString(R.string.image_import_export_progress, 0, total)
                    result = withContext(Dispatchers.IO) {
                        val out = contentResolver.openOutputStream(uri, "w")
                            ?: throw IOException("Cannot open output")
                        out.use {
                            TranslatedDocumentExporter(applicationContext)
                                .export(opened.source, cached, format, it) { done, all ->
                                    runOnUiThread {
                                        bar.progress = done
                                        label.text = getString(R.string.image_import_export_progress, done, all)
                                    }
                                }
                        }
                    }
                } else if (opened is OpenResult.Failure) {
                    openFailure = opened.reason
                }
            } catch (e: CancellationException) {
                // Cancelled by the user (or the activity dying): drop the partial file.
                runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                throw e
            } catch (e: Exception) {
                error = e
            } finally {
                dialog.dismiss()
                if (exportDialog === dialog) exportDialog = null
                if (ownsSource) src?.closeAsync()
            }
            val r = result
            val msg = when {
                openFailure != null -> getString(failureText(openFailure))
                error != null || r == null || r.written == 0 -> getString(R.string.image_import_export_failed)
                r.untranslated > 0 -> getString(R.string.image_import_export_done_partial, r.written, r.untranslated)
                else -> getString(R.string.image_import_export_done, r.written)
            }
            // Nothing usable was written: don't leave an empty file behind.
            if (openFailure != null || error != null || r == null || r.written == 0) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
            }
            Toast.makeText(this@ImageImportActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    // ── File sources ────────────────────────────────────────────────────

    /** [keepName] = false for sources whose name means nothing to the user
     *  (a clipboard image): the export then falls back to the dated name. */
    private fun loadFromUri(uri: Uri, declaredMime: String? = null, keepName: Boolean = true) =
        loadFrom {
            openedName = if (keepName) displayNameOf(this, uri) else null
            openPageSource(this, uri, declaredMime)
        }

    /** Multi-selection: one pick routes normally (image/PDF/CBZ); several
     *  review as an images-as-pages document, after rejecting selections
     *  that contain a positively identified document (the file picker
     *  advertises PDF/CBZ for the SINGLE-pick path, so a user can
     *  multi-select them; images-as-pages would feed them to the image
     *  decoder and fail obscurely). Unknown-metadata picks pass through to
     *  the per-page decode attempt (decode-first floor). */
    private fun loadFromUris(uris: List<Uri>) {
        if (uris.size == 1) {
            loadFromUri(uris[0])
        } else {
            loadFrom {
                openedName = null // several images: no single name to keep
                val kinds = uris.map { uri ->
                    val mime = runCatching { contentResolver.getType(uri) }.getOrNull()
                    classifySource(mime, displayNameOf(this, uri))
                }
                if (multiSelectionRejects(kinds)) {
                    OpenResult.Failure(OpenResult.FailureReason.MIXED_SELECTION)
                } else {
                    OpenResult.Ready(MultiImagePageSource(this, uris))
                }
            }
        }
    }

    /** Process-death restore: re-decode the review's own saved frame file
     *  (single-image reviews only — documents are not retained across
     *  process death by design; the user re-picks). A purged or swept file
     *  degrades to the landing like any bad source. */
    private fun restoreFromFile(file: java.io.File) = loadFrom {
        openedName = null // an app-private frame file: its name is not the user's
        when (val r = UprightImageDecoder.decode(file)) {
            is UprightImageDecoder.Result.Success ->
                OpenResult.Ready(ImagePageSource(r.bitmap))
            is UprightImageDecoder.Result.Failure ->
                OpenResult.Failure(OpenResult.FailureReason.CORRUPT)
        }
    }

    /** True while an open/render is in flight. Loads are single-flight: a
     *  tap during one is ignored rather than queued — kills double-tap jank
     *  (paste chip) and makes a stale open finishing after a newer one
     *  structurally impossible. Main thread only. */
    private var loadInFlight = false

    private fun loadFrom(open: () -> OpenResult) {
        if (loadInFlight) return
        loadInFlight = true
        lifecycleScope.launch {
            // A source opened on IO is a CLOSEABLE (PDF descriptor/renderer,
            // CBZ working copy). Cancellation bites at the withContext
            // RESUME — the IO block completes but nothing after it runs —
            // so the source must be captured where the coroutine's finally
            // can reach it, and cleared only when ownership transfers to
            // the controller. Without this, destroying the activity mid-open
            // stranded the resource until process death / the orphan sweep.
            var pending: PageSource? = null
            try {
                // Open + first-page render together off-main: the review
                // starts with a ready bitmap, and an unreadable first page
                // fails the whole open (nothing to land on).
                val outcome = withContext(Dispatchers.IO) {
                    when (val r = open()) {
                        is OpenResult.Failure -> null to r.reason
                        is OpenResult.Ready -> {
                            pending = r.source
                            val first = r.source.renderPage(0)
                            if (first == null) {
                                pending = null
                                r.source.close()
                                null to OpenResult.FailureReason.CORRUPT
                            } else {
                                Pair(r.source, first) to null
                            }
                        }
                    }
                }
                loadInFlight = false
                if (isFinishing || isDestroyed) return@launch
                val ready = outcome.first
                if (ready != null) {
                    landingGroup.isVisible = false
                    controller.startDocument(ready.first, ready.second)
                    // Ownership transferred — the finally must not close it.
                    pending = null
                } else {
                    Toast.makeText(
                        this@ImageImportActivity, failureText(outcome.second), Toast.LENGTH_LONG,
                    ).show()
                    // A share entry with an unreadable file has nothing to
                    // land on; the landing still offers the other sources.
                    landingGroup.isVisible = true
                    fromShare = false
                    fromReopen = false
                }
            } finally {
                pending?.closeAsync()
            }
        }
    }

    private fun failureText(reason: OpenResult.FailureReason?): Int = when (reason) {
        OpenResult.FailureReason.UNSUPPORTED -> R.string.image_import_unsupported
        OpenResult.FailureReason.PASSWORD_PROTECTED -> R.string.image_import_password_protected
        OpenResult.FailureReason.EMPTY -> R.string.image_import_empty
        OpenResult.FailureReason.MIXED_SELECTION -> R.string.image_import_mixed_selection
        else -> R.string.image_import_decode_failed
    }

    private fun syncPasteChip() {
        // Only meaningful on the landing; the review has no paste surface.
        val clipboard = getSystemService(ClipboardManager::class.java)
        pasteChip.isVisible =
            clipboard?.primaryClipDescription?.hasMimeType("image/*") == true
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        val uri = clipboard?.primaryClip?.getItemAt(0)?.uri
        if (uri == null) {
            // The description promised an image but the item carries no URI
            // (some apps put inline data in exotic shapes) — nothing to read.
            Toast.makeText(this, R.string.image_import_decode_failed, Toast.LENGTH_LONG).show()
            return
        }
        // The clip DESCRIPTION already told us this is an image (the chip
        // only shows on that) — pass that knowledge through so routing
        // never depends on the clipboard provider's getType(), which may
        // be null.
        val desc = clipboard.primaryClipDescription
        val imageMime = desc?.let { d ->
            (0 until d.mimeTypeCount).map { d.getMimeType(it) }
                .firstOrNull { it.startsWith("image/") }
        } ?: "image/*"
        loadFromUri(uri, imageMime, keepName = false)
    }

    // ── Read settings (language / OCR / flavor) ─────────────────────────

    /** Mirror of the camera activity's fingerprint, on the IMPORT scope. */
    private fun langKey(): String =
        "${prefs.sourceLangId}|${prefs.targetLang}|${prefs.targetChineseVariant}|" +
            (
                OcrModelManager.selectedBackend(
                    this, prefs.sourceLangId, OcrTokenScope.IMPORT,
                )?.selectionToken ?: ""
            )

    /** The read settings changed (LanguageSetupActivity return, an OCR pick,
     *  a completed download): re-read the retained image under them. langKey
     *  is stamped here so onResume's diff doesn't double-fire. */
    private fun refreshAfterReadSettingsChange() {
        sessionLangKey = langKey()
        controller.refreshReview()
    }

    /** The pill gear menu's OCR row: the shared picker in its activity form.
     *  A changed, downloaded pick re-reads in place; a not-downloaded pick
     *  deep-links the OCR download screen (the review stays behind it and
     *  refreshes on return via the langKey diff). */
    private fun showPillOcrPicker() {
        val srcId = prefs.sourceLangId
        val token = OcrModelManager
            .selectedBackend(this, srcId, OcrTokenScope.IMPORT)
            ?.selectionToken ?: ""
        com.playtranslate.ui.OcrPicker.populate(
            OverlayAlert.Builder(this),
            this,
            srcId,
            token,
            onReOcr = { refreshAfterReadSettingsChange() },
            onDownload = { backend ->
                // IMPORT scope: the download screen persists the import
                // token, only on verified success — the global/live engine
                // never moves on an import-only action.
                startActivity(
                    com.playtranslate.ui.CaptureOverlaySettingsActivity.downloadIntent(
                        this, srcId, backend.selectionToken, scope = OcrTokenScope.IMPORT,
                    )
                )
            },
            // The import tool's OCR choice is its own per-flow setting.
            applyToken = { backend ->
                prefs.setImportOcrBackendToken(srcId, backend.selectionToken)
            },
        ).show()
    }

    /** Cycle the import tool's own Translation vs Furigana/Pinyin flavor
     *  (the gear menu's Overlays row; cycles in place, menu stays open).
     *  Repaints only when boxes are actually the current presentation —
     *  painting from an expanded panel would resurrect boxes it didn't ask
     *  for; the pref applies whenever boxes next show. The repaint path
     *  never translates, so a cycle mid-load can't duplicate the pipeline's
     *  in-flight backend batch. */
    private fun cycleOverlayFlavor() {
        prefs.importOverlayMode = if (prefs.importOverlayMode == OverlayMode.TRANSLATION) {
            OverlayMode.FURIGANA
        } else {
            OverlayMode.TRANSLATION
        }
        if (controller.isReviewing && session.hasVisibleOverlays()) session.showOverlays()
    }

    // ── Slow-OCR rescue prompt ──────────────────────────────────────────

    /** The rescue alert currently up, if any. The in-activity [OverlayAlert]
     *  detaches itself on activity pause, which records no answer — the
     *  next slow read may offer again, same contract as the camera. */
    private var slowOcrAlert: OverlayAlert? = null

    /** A review cycle's OCR ran past the shared slow threshold: offer the
     *  one-tap switch to the rescue engine — the camera's offer
     *  (CameraActivity.maybeShowSlowOcrPrompt) on fully IMPORT-scoped state:
     *  the switch writes the import token, the answered latch is the
     *  import's own, and accepting re-reads the retained image. */
    private fun maybeShowSlowOcrPrompt() {
        if (isFinishing || isDestroyed) return
        if (slowOcrAlert?.isShowing == true) return
        // The timer only wraps review cycles, but a dismissal can race the
        // callback — never prompt over the landing.
        if (!controller.isReviewing) return
        val id = prefs.sourceLangId
        if (prefs.importSlowOcrPromptAnswered(id)) return
        val selected =
            OcrModelManager.selectedBackend(this, id, OcrTokenScope.IMPORT) ?: return
        val rescue = OcrModelManager.slowOcrRescue(
            available = OcrModelManager.availableBackends(this, id),
            selected = selected,
            mlKitFloor = SourceLanguageProfiles[id].mlKitFloor,
        ) ?: return

        slowOcrAlert = OverlayAlert.Builder(this)
            .setTitle(getString(R.string.slow_ocr_prompt_title))
            .setMessage(getString(R.string.slow_ocr_prompt_message_import))
            .addButton(
                getString(R.string.slow_ocr_prompt_switch),
                themeColor(R.attr.ptAccent),
            ) {
                slowOcrAlert = null
                // Import-scoped, BOTH pieces: only this tool's engine
                // switches, and the answered latch scopes with it.
                prefs.setImportSlowOcrPromptAnswered(id)
                prefs.setImportOcrBackendToken(id, rescue.selectionToken)
                DetectionLog.log("import slow-OCR prompt: ${id.code} switched to ${rescue.selectionToken}")
                // The refresh below re-reads the retained image on the
                // rescue engine and stamps the fingerprint so onResume
                // doesn't refresh a second time.
                refreshAfterReadSettingsChange()
            }
            .addCancelButton(getString(R.string.slow_ocr_prompt_keep)) { reason ->
                slowOcrAlert = null
                // Only an explicit user dismissal (button, scrim, back) is
                // a decision; a lifecycle detach may offer again.
                if (reason == DismissReason.USER) prefs.setImportSlowOcrPromptAnswered(id)
            }
            .show()
        DetectionLog.log(
            "import slow-OCR prompt shown for ${id.code} (selected=${selected.selectionToken})"
        )
    }

    companion object {
        /** Absolute path of an app-private image to open straight into
         *  review (History capture re-open). Internal explicit launches
         *  only — never trusted from an external intent, but the paths are
         *  our own noBackupFilesDir files regardless. */
        const val EXTRA_REOPEN_PATH = "import_reopen_path"

        /** The active review's saved frame path at save time — restored on
         *  recreate. The review pins orientation, so this only fires on
         *  true process death. */
        private const val STATE_FRAME_PATH = "import_frame_path"

        /** Crash-orphan cutoff for CBZ working copies (mirrors the frame
         *  sweep's 24h). */
        private const val CBZ_SWEEP_AGE_MS = 24 * 60 * 60 * 1000L
    }
}
