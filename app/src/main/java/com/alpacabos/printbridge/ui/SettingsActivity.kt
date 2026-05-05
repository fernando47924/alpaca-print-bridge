package com.alpacabos.printbridge.ui

import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.alpacabos.printbridge.PrintBridgeService
import com.alpacabos.printbridge.R
import com.alpacabos.printbridge.label.LabelFont
import com.alpacabos.printbridge.label.TagSize
import com.alpacabos.printbridge.settings.PrinterSettings

/**
 * Configuration screen.
 *
 * Most options map 1:1 to fields on [PrinterSettings]. Saving any field
 * that affects the running service (HTTP port) restarts it; everything
 * else takes effect on the next print job because the service reads
 * settings on demand via the [renderDefaults] lambda passed to PrintQueue.
 *
 * Calibration UX: the "Calibrating size" spinner selects which label size
 * the two offset sliders apply to. Changing the spinner stages the current
 * slider values for the previously-selected size (so unsaved tweaks aren't
 * lost when the user switches sizes), then loads the values for the newly-
 * selected size from in-memory state. All values are committed to
 * SharedPreferences only when the user taps Save.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: PrinterSettings

    private lateinit var portInput: EditText
    private lateinit var fontSpinner: Spinner
    private lateinit var paperTypeSpinner: Spinner
    private lateinit var densitySeekBar: SeekBar
    private lateinit var densityLabel: TextView
    private lateinit var speedSeekBar: SeekBar
    private lateinit var speedLabel: TextView
    private lateinit var gapInput: EditText
    private lateinit var calibrationSizeSpinner: Spinner
    private lateinit var templateSpinner: Spinner
    private lateinit var textOffsetSeekBar: SeekBar
    private lateinit var textOffsetLabel: TextView
    private lateinit var barcodeOffsetSeekBar: SeekBar
    private lateinit var barcodeOffsetLabel: TextView
    private lateinit var resetCalibrationButton: Button
    private lateinit var allowAnyOriginSwitch: Switch
    private lateinit var startOnBootSwitch: Switch

    /** Track whether port changed so we know whether to restart the service. */
    private var originalPort: Int = 0

    /**
     * In-memory staged offsets, keyed by TagSize. Loaded from preferences
     * on entry to the screen, mutated as the user moves sliders, written
     * back to preferences on Save. This buffer is what makes
     * "switch calibration size" work without losing pending edits — we
     * push current slider values to the buffer before reading the
     * newly-selected size's values out.
     */
    private val stagedTextOffsets = mutableMapOf<TagSize, Int>()
    private val stagedBarcodeOffsets = mutableMapOf<TagSize, Int>()
    /** Active template id per size, staged like the offsets. Null = use registry default. */
    private val stagedTemplateIds = mutableMapOf<TagSize, String?>()

    /** Currently-selected size in the calibration spinner. */
    private var calibrationSize: TagSize = TagSize.SIZE_3X1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = PrinterSettings(this)

        portInput = findViewById(R.id.portInput)
        fontSpinner = findViewById(R.id.fontSpinner)
        paperTypeSpinner = findViewById(R.id.paperTypeSpinner)
        densitySeekBar = findViewById(R.id.densitySeekBar)
        densityLabel = findViewById(R.id.densityLabel)
        speedSeekBar = findViewById(R.id.speedSeekBar)
        speedLabel = findViewById(R.id.speedLabel)
        gapInput = findViewById(R.id.gapInput)
        calibrationSizeSpinner = findViewById(R.id.calibrationSizeSpinner)
        templateSpinner = findViewById(R.id.templateSpinner)
        textOffsetSeekBar = findViewById(R.id.textOffsetSeekBar)
        textOffsetLabel = findViewById(R.id.textOffsetLabel)
        barcodeOffsetSeekBar = findViewById(R.id.barcodeOffsetSeekBar)
        barcodeOffsetLabel = findViewById(R.id.barcodeOffsetLabel)
        resetCalibrationButton = findViewById(R.id.resetCalibrationButton)
        allowAnyOriginSwitch = findViewById(R.id.allowAnyOriginSwitch)
        startOnBootSwitch = findViewById(R.id.startOnBootSwitch)

        loadValues()
        wireUp()

        findViewById<Button>(R.id.saveButton).setOnClickListener { save() }
        findViewById<Button>(R.id.previewTemplateButton).setOnClickListener {
            // Generate a sample preview using whatever template is
            // currently selected and the current calibration size,
            // then open PreviewActivity to display it. Doesn't save —
            // user can preview without committing settings changes.
            generateSamplePreviewForCurrentSelection()
            startActivity(android.content.Intent(this, PreviewActivity::class.java))
        }
    }

    /**
     * Render a "what would this template look like" preview using
     * sample data, and stash it in [PreviewRegistry] so PreviewActivity
     * picks it up. The sample preview gets a synthetic job_id so it
     * doesn't collide with real prints.
     */
    private fun generateSamplePreviewForCurrentSelection() {
        captureCurrentTemplate()
        val pos = templateSpinner.selectedItemPosition
        val template = templateSpinnerEntries.getOrNull(pos) ?: return
        val item = com.alpacabos.printbridge.label.LabelItem(
            itemName = "Sample Item",
            price = "9.99",
            sku = "SAMPLE123",
            barcode = "SAMPLE123",
            barcodeFormat = com.alpacabos.printbridge.label.BarcodeFormat.CODE128,
            quantity = 1,
            extra = mapOf("vendor" to "Sample Vendor"),
        )
        val tagSize = calibrationSize

        // Use whatever's currently in the UI — NOT what's persisted —
        // so the preview reflects pending edits the user hasn't saved
        // yet. This includes template, font, and paper type. Calibration
        // offsets aren't relevant for previews (they only affect printer
        // output, not on-screen rendering), so we leave those at their
        // saved defaults.
        val stagedFont = LabelFont.entries.getOrNull(
            fontSpinner.selectedItemPosition.coerceAtLeast(0)
        ) ?: settings.labelFont
        val stagedPaperType = com.alpacabos.printbridge.label.PaperType.entries.getOrNull(
            paperTypeSpinner.selectedItemPosition.coerceAtLeast(0)
        ) ?: settings.paperType

        val effectiveDefaults = settings.renderDefaults().copy(
            font = stagedFont,
            paperType = stagedPaperType,
            templateLookup = { _ -> template },
        )
        val bitmap = com.alpacabos.printbridge.label.BitmapLabelRenderer.renderPreview(
            item = item,
            template = template,
            tagSize = tagSize,
            context = this,
            defaults = effectiveDefaults,
        )
        com.alpacabos.printbridge.preview.PreviewRegistry.record(
            jobId = "sample-${System.currentTimeMillis()}",
            tagSize = tagSize,
            item = item,
            bitmap = bitmap,
            templateId = template.id,
        )
    }

    private fun loadValues() {
        originalPort = settings.httpPort
        portInput.setText(settings.httpPort.toString())

        val tagSizes = TagSize.entries.map { it.label }

        val fontNames = LabelFont.entries.map { it.displayName }
        val fontAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, fontNames)
        fontAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        fontSpinner.adapter = fontAdapter
        fontSpinner.setSelection(LabelFont.entries.indexOf(settings.labelFont).coerceAtLeast(0))

        val paperTypeNames = com.alpacabos.printbridge.label.PaperType.entries.map { it.displayName }
        val paperTypeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, paperTypeNames)
        paperTypeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        paperTypeSpinner.adapter = paperTypeAdapter
        paperTypeSpinner.setSelection(
            com.alpacabos.printbridge.label.PaperType.entries.indexOf(settings.paperType).coerceAtLeast(0),
        )

        densitySeekBar.max = 15
        densitySeekBar.progress = settings.density
        densityLabel.text = getString(R.string.density_value, settings.density)

        speedSeekBar.max = 3
        speedSeekBar.progress = settings.speed - 2
        speedLabel.text = getString(R.string.speed_value, settings.speed)

        gapInput.setText(settings.gapMm.toString())

        // Calibration size dropdown (separate from default-tag-size).
        val calibAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, tagSizes)
        calibAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        calibrationSizeSpinner.adapter = calibAdapter
        // Default to the same size the user has chosen as their default,
        // so the calibration UI shows the size they're most likely working with.
        calibrationSize = settings.defaultTagSize
        calibrationSizeSpinner.setSelection(tagSizes.indexOf(calibrationSize.label).coerceAtLeast(0))

        // Pre-load staged offsets and template selections from prefs
        // for ALL sizes. This way the user can jump between sizes in the
        // spinner without us hitting SharedPreferences on every change.
        for (size in TagSize.entries) {
            stagedTextOffsets[size] = settings.textOffsetFor(size)
            stagedBarcodeOffsets[size] = settings.barcodeOffsetFor(size)
            stagedTemplateIds[size] = settings.activeTemplateIdFor(size)
        }

        // SeekBars: range 0..200 maps to -100..+100. SeekBar can't natively
        // represent negative progress so we bias the range and subtract on
        // read/write.
        textOffsetSeekBar.max = 200
        barcodeOffsetSeekBar.max = 200
        showOffsetsForSelectedSize()
        showTemplatesForSelectedSize()

        allowAnyOriginSwitch.isChecked = settings.allowAnyOrigin
        startOnBootSwitch.isChecked = settings.startOnBoot
    }

    /** Push current slider values into the staged map for the active size. */
    private fun captureCurrentOffsets() {
        stagedTextOffsets[calibrationSize] = textOffsetSeekBar.progress - 100
        stagedBarcodeOffsets[calibrationSize] = barcodeOffsetSeekBar.progress - 100
    }

    /** Push the spinner's current selection into the staged template map. */
    private fun captureCurrentTemplate() {
        val pos = templateSpinner.selectedItemPosition
        templateSpinnerEntries.getOrNull(pos)?.let {
            stagedTemplateIds[calibrationSize] = it.id
        }
    }

    /** Update sliders to display offsets for the currently-selected size. */
    private fun showOffsetsForSelectedSize() {
        val text = stagedTextOffsets[calibrationSize] ?: 0
        val barcode = stagedBarcodeOffsets[calibrationSize] ?: 0
        textOffsetSeekBar.progress = text + 100
        textOffsetLabel.text = getString(R.string.text_offset_value, text)
        barcodeOffsetSeekBar.progress = barcode + 100
        barcodeOffsetLabel.text = getString(R.string.barcode_offset_value, barcode)
    }

    /**
     * Populate the template spinner with all templates available for
     * the currently-selected calibration size, and select the staged
     * one (or first available if none staged yet).
     *
     * The spinner is empty for sizes with no templates registered —
     * shouldn't happen normally because we ship at least one per size,
     * but defensive against a corrupted assets folder.
     */
    private fun showTemplatesForSelectedSize() {
        val registry = com.alpacabos.printbridge.label.template.TemplateRegistry.get(this)
        val available: List<com.alpacabos.printbridge.label.template.LabelTemplate> =
            registry.forSize(calibrationSize)
        templateSpinnerEntries = available
        val names: List<String> = available.map { it.name }
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, names)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        templateSpinner.adapter = adapter
        if (available.isEmpty()) {
            templateSpinner.isEnabled = false
            return
        }
        templateSpinner.isEnabled = true
        val stagedId = stagedTemplateIds[calibrationSize]
        val idx = available.indexOfFirst { it.id == stagedId }
        templateSpinner.setSelection(if (idx >= 0) idx else 0)
    }

    /** Mirror of the spinner adapter's items for callback lookup.
     *  ArrayAdapter only stores display strings, but we need the
     *  template id when the user makes a selection. */
    private var templateSpinnerEntries: List<com.alpacabos.printbridge.label.template.LabelTemplate> = emptyList()

    /**
     * Reset every setting on the screen to its built-in default. Affects
     * all visible UI — port, font, density, speed, gap, calibration
     * offsets for every size, switches. Does NOT commit to disk; the
     * user must tap Save to make it stick. This lets them cancel by
     * backing out if they change their mind.
     */
    private fun resetAllToDefaults() {
        portInput.setText(PrinterSettings.DEFAULT_HTTP_PORT.toString())

        // Font: pick the first entry (LabelFont.SANS).
        fontSpinner.setSelection(0)
        // Paper type: default is LABEL_GAP (sticker rolls), which is at
        // index 0 of the enum.
        paperTypeSpinner.setSelection(0)

        densitySeekBar.progress = PrinterSettings.DEFAULT_DENSITY
        densityLabel.text = getString(R.string.density_value, PrinterSettings.DEFAULT_DENSITY)

        speedSeekBar.progress = PrinterSettings.DEFAULT_SPEED - 2
        speedLabel.text = getString(R.string.speed_value, PrinterSettings.DEFAULT_SPEED)

        gapInput.setText(PrinterSettings.DEFAULT_GAP_MM.toString())

        // Calibration offsets and template selections: reset for ALL
        // sizes, not just the visible one, because the staged maps are
        // what get written on Save.
        for (size in TagSize.entries) {
            stagedTextOffsets[size] = settings.defaultTextOffsetFor(size)
            stagedBarcodeOffsets[size] = settings.defaultBarcodeOffsetFor(size)
            stagedTemplateIds[size] = null  // null = registry default
        }
        showOffsetsForSelectedSize()
        showTemplatesForSelectedSize()

        // Default the calibration size dropdown to 3x1 — that's the
        // user's likely starting point, and it's the size with non-zero
        // factory offsets.
        calibrationSizeSpinner.setSelection(TagSize.entries.indexOf(TagSize.SIZE_3X1).coerceAtLeast(0))

        // Switches default off — most conservative settings.
        allowAnyOriginSwitch.isChecked = false
        startOnBootSwitch.isChecked = true
    }

    private fun wireUp() {
        densitySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                densityLabel.text = getString(R.string.density_value, progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        speedSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                speedLabel.text = getString(R.string.speed_value, progress + 2)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        textOffsetSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                textOffsetLabel.text = getString(R.string.text_offset_value, progress - 100)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        barcodeOffsetSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                barcodeOffsetLabel.text = getString(R.string.barcode_offset_value, progress - 100)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Calibration size selection: capture current slider state into the
        // OLD selected size, then load the NEW selected size's values onto
        // the sliders. This lets the user dial in multiple sizes within
        // a single Settings session without losing pending edits.
        calibrationSizeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                captureCurrentOffsets()
                captureCurrentTemplate()
                calibrationSize = TagSize.entries[position]
                showOffsetsForSelectedSize()
                showTemplatesForSelectedSize()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Template selection: stage the selected id for the active size.
        // Doesn't write to prefs until Save.
        templateSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                templateSpinnerEntries.getOrNull(position)?.let { selected ->
                    stagedTemplateIds[calibrationSize] = selected.id
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Reset button: restore ALL settings on the screen to their
        // built-in defaults. Confirmation dialog because this is
        // destructive across many fields. Reset values are staged on
        // the UI but not committed to SharedPreferences until the user
        // taps Save — same pattern as the rest of this screen, so the
        // user can still cancel by backing out.
        resetCalibrationButton.setOnClickListener {
            android.app.AlertDialog.Builder(this)
                .setTitle(R.string.settings_reset_confirm_title)
                .setMessage(R.string.settings_reset_confirm_message)
                .setPositiveButton(R.string.settings_reset_confirm_yes) { _, _ -> resetAllToDefaults() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        val noOp = CompoundButton.OnCheckedChangeListener { _, _ -> }
        allowAnyOriginSwitch.setOnCheckedChangeListener(noOp)
        startOnBootSwitch.setOnCheckedChangeListener(noOp)
    }

    private fun save() {
        val newPort = portInput.text.toString().toIntOrNull() ?: settings.httpPort
        settings.httpPort = newPort
        // The calibration size doubles as the default size — whichever
        // size the user has been working with is the one most relevant
        // to make the default. We removed the separate "default size"
        // dropdown to avoid two redundant pickers.
        settings.defaultTagSize = TagSize.entries[calibrationSizeSpinner.selectedItemPosition.coerceAtLeast(0)]
        settings.labelFont = LabelFont.entries[fontSpinner.selectedItemPosition.coerceAtLeast(0)]
        settings.paperType = com.alpacabos.printbridge.label.PaperType.entries[
            paperTypeSpinner.selectedItemPosition.coerceAtLeast(0)
        ]
        settings.density = densitySeekBar.progress
        settings.speed = speedSeekBar.progress + 2
        settings.gapMm = gapInput.text.toString().toDoubleOrNull() ?: settings.gapMm
        settings.allowAnyOrigin = allowAnyOriginSwitch.isChecked
        settings.startOnBoot = startOnBootSwitch.isChecked

        // Capture whichever size is currently shown on the sliders, then
        // write the entire staged map for ALL sizes.
        captureCurrentOffsets()
        captureCurrentTemplate()
        for (size in TagSize.entries) {
            stagedTextOffsets[size]?.let { settings.setTextOffsetFor(size, it) }
            stagedBarcodeOffsets[size]?.let { settings.setBarcodeOffsetFor(size, it) }
            settings.setActiveTemplateIdFor(size, stagedTemplateIds[size])
        }

        if (newPort != originalPort) {
            PrintBridgeService.stop(this)
            PrintBridgeService.start(this)
        }
        finish()
    }
}
