package com.alpacabos.printbridge.label.template

import android.content.Context
import android.util.Log
import com.alpacabos.printbridge.label.TagSize

/**
 * Loads template definitions from `assets/templates/` (one .json file
 * per template) and indexes them by tag size for the renderer and
 * Settings UI to query.
 *
 * Assets are read once at app startup (lazy on first call), then
 * cached in-memory for the lifetime of the process. Updating templates
 * requires an APK reinstall — they're not user-editable at runtime.
 *
 * Template files MUST:
 *   - have a unique [LabelTemplate.id]
 *   - declare a [LabelTemplate.tagSizeLabel] matching one of the
 *     [TagSize.label] strings ("1x1", "2x1", "2x2", "3x1")
 *   - be valid JSON parseable by [LabelTemplate.fromJson]
 *
 * Files that fail to parse are logged and skipped, NOT thrown — one
 * bad file shouldn't break the whole app. The user can verify which
 * templates loaded by checking the Settings picker.
 */
class TemplateRegistry private constructor(
    private val byId: Map<String, LabelTemplate>,
    private val bySize: Map<TagSize, List<LabelTemplate>>,
) {
    fun byId(id: String): LabelTemplate? = byId[id]

    /** Templates available for a given tag size. May be empty if no
     *  template files declared this size. */
    fun forSize(size: TagSize): List<LabelTemplate> = bySize[size].orEmpty()

    /** First template for the size, or null if none defined. Used as
     *  the fallback default when the user hasn't picked one. */
    fun defaultFor(size: TagSize): LabelTemplate? = bySize[size]?.firstOrNull()

    companion object {
        private const val TAG = "TemplateRegistry"
        private const val ASSETS_DIR = "templates"

        @Volatile private var INSTANCE: TemplateRegistry? = null

        /**
         * Get or build the singleton. Thread-safe via double-checked
         * locking — multiple threads can call this concurrently during
         * service+activity startup.
         */
        fun get(context: Context): TemplateRegistry {
            INSTANCE?.let { return it }
            return synchronized(this) {
                INSTANCE ?: build(context).also { INSTANCE = it }
            }
        }

        private fun build(context: Context): TemplateRegistry {
            val byId = mutableMapOf<String, LabelTemplate>()
            val bySize = mutableMapOf<TagSize, MutableList<LabelTemplate>>()

            val files = try {
                context.assets.list(ASSETS_DIR).orEmpty()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to list $ASSETS_DIR/", e)
                emptyArray()
            }

            for (filename in files) {
                if (!filename.endsWith(".json")) continue
                try {
                    val json = context.assets.open("$ASSETS_DIR/$filename").bufferedReader().use {
                        it.readText()
                    }
                    val tmpl = LabelTemplate.fromJson(json)
                    if (byId.containsKey(tmpl.id)) {
                        Log.w(TAG, "Duplicate template id '${tmpl.id}' in $filename — keeping first")
                        continue
                    }
                    val size = TagSize.fromString(tmpl.tagSizeLabel)
                    if (size.label != tmpl.tagSizeLabel) {
                        Log.w(TAG, "Template $filename has unknown tag_size '${tmpl.tagSizeLabel}' — skipping")
                        continue
                    }
                    byId[tmpl.id] = tmpl
                    bySize.getOrPut(size) { mutableListOf() }.add(tmpl)
                    Log.i(TAG, "Loaded template ${tmpl.id} (${tmpl.tagSizeLabel}): ${tmpl.name}")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse template $filename", e)
                }
            }

            return TemplateRegistry(
                byId = byId.toMap(),
                bySize = bySize.mapValues { it.value.toList() },
            )
        }
    }
}
