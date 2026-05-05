package com.alpacabos.printbridge.ui

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Toast
import com.alpacabos.printbridge.PrintBridgeService
import com.alpacabos.printbridge.R
import com.alpacabos.printbridge.label.BarcodeFormat
import com.alpacabos.printbridge.label.LabelItem
import com.alpacabos.printbridge.label.LabelRequest
import com.alpacabos.printbridge.label.PrintOptions
import com.alpacabos.printbridge.label.TagSize

/**
 * Lets the user print arbitrary content from the tablet itself,
 * without going through AlpacaBOS. Two modes:
 *
 *   - **Simple Text**: type any text, prints as a single auto-fitted
 *     block filling the whole label. Useful for "RESERVED", customer
 *     names, shelf notes — anything that's not really an item.
 *   - **Custom Item**: type item name, price, SKU, and barcode value
 *     into separate fields, prints using the active template for the
 *     selected size. Useful for one-off price tags for items that
 *     aren't in AlpacaBOS yet.
 *
 * Both modes share the size dropdown, quantity field, and Print
 * button. The form switches between sections via a RadioGroup at the
 * top.
 *
 * Submission goes through [PrintBridgeService.reprintLabel] for the
 * Custom Item path (same path AlpacaBOS prints take). The Simple Text
 * path uses [PrintBridgeService.printSimpleText] which we add to the
 * service for this purpose — it builds a synthetic single-element
 * template at runtime so we don't pollute the user's "Active template"
 * dropdown with a "Simple Text" option.
 */
class CustomPrintActivity : Activity() {

    private lateinit var modeGroup: RadioGroup
    private lateinit var modeSimpleRadio: RadioButton
    private lateinit var modeFieldsRadio: RadioButton
    private lateinit var sizeSpinner: Spinner
    private lateinit var simpleSection: LinearLayout
    private lateinit var fieldsSection: LinearLayout
    private lateinit var simpleTextInput: EditText
    private lateinit var itemNameInput: EditText
    private lateinit var priceInput: EditText
    private lateinit var skuInput: EditText
    private lateinit var barcodeInput: EditText
    private lateinit var quantityInput: EditText
    private lateinit var printButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_custom_print)

        modeGroup = findViewById(R.id.modeGroup)
        modeSimpleRadio = findViewById(R.id.modeSimpleRadio)
        modeFieldsRadio = findViewById(R.id.modeFieldsRadio)
        sizeSpinner = findViewById(R.id.sizeSpinner)
        simpleSection = findViewById(R.id.simpleSection)
        fieldsSection = findViewById(R.id.fieldsSection)
        simpleTextInput = findViewById(R.id.simpleTextInput)
        itemNameInput = findViewById(R.id.itemNameInput)
        priceInput = findViewById(R.id.priceInput)
        skuInput = findViewById(R.id.skuInput)
        barcodeInput = findViewById(R.id.barcodeInput)
        quantityInput = findViewById(R.id.quantityInput)
        printButton = findViewById(R.id.printButton)

        // Size spinner — populated with all defined tag sizes. Default
        // to 3x1 since that's the most common.
        val sizes = TagSize.entries
        val sizeAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            sizes.map { it.label },
        )
        sizeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        sizeSpinner.adapter = sizeAdapter
        sizeSpinner.setSelection(sizes.indexOf(TagSize.SIZE_3X1).coerceAtLeast(0))

        // Mode toggle: show the right section based on radio selection.
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.modeSimpleRadio -> {
                    simpleSection.visibility = View.VISIBLE
                    fieldsSection.visibility = View.GONE
                }
                R.id.modeFieldsRadio -> {
                    simpleSection.visibility = View.GONE
                    fieldsSection.visibility = View.VISIBLE
                }
            }
        }

        printButton.setOnClickListener { onPrintTapped() }
    }

    private fun onPrintTapped() {
        val service = PrintBridgeService.instance
        if (service == null) {
            Toast.makeText(this, R.string.custom_print_failed, Toast.LENGTH_LONG).show()
            return
        }

        val tagSize = TagSize.entries.getOrNull(
            sizeSpinner.selectedItemPosition.coerceAtLeast(0)
        ) ?: TagSize.SIZE_3X1
        // Quantity bounds: 1 = single label; 100 cap is arbitrary but
        // protects against a stray finger typing 1000 and burning a roll.
        val quantity = quantityInput.text.toString().toIntOrNull()?.coerceIn(1, 100) ?: 1

        if (modeSimpleRadio.isChecked) {
            val text = simpleTextInput.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, R.string.custom_print_empty_text, Toast.LENGTH_SHORT).show()
                return
            }
            val ok = service.printSimpleText(text, tagSize, quantity)
            if (ok != null) {
                Toast.makeText(
                    this,
                    getString(R.string.custom_print_queued, quantity),
                    Toast.LENGTH_SHORT,
                ).show()
                finish()
            } else {
                Toast.makeText(this, R.string.custom_print_failed, Toast.LENGTH_LONG).show()
            }
            return
        }

        // Custom Item mode
        val name = itemNameInput.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, R.string.custom_print_empty_name, Toast.LENGTH_SHORT).show()
            return
        }
        val price = priceInput.text.toString().trim().ifBlank { null }
        val sku = skuInput.text.toString().trim().ifBlank { null }
        // Barcode defaults to SKU when blank — most common case for
        // shop-floor labels where SKU IS the scanned identifier.
        val barcode = barcodeInput.text.toString().trim().ifBlank { sku }

        val item = LabelItem(
            itemName = name,
            price = price,
            sku = sku,
            barcode = barcode,
            barcodeFormat = BarcodeFormat.CODE128,
            quantity = quantity,
            extra = emptyMap(),
        )

        val jobId = service.reprintLabel(item, tagSize, quantity)
        if (jobId != null) {
            Toast.makeText(
                this,
                getString(R.string.custom_print_queued, quantity),
                Toast.LENGTH_SHORT,
            ).show()
            finish()
        } else {
            Toast.makeText(this, R.string.custom_print_failed, Toast.LENGTH_LONG).show()
        }
    }
}
