# NanoHTTPD uses reflection on its method handlers in some configurations.
-keep class fi.iki.elonen.** { *; }

# Kotlin metadata — keep so reflection-based JSON parsing (org.json) plays well.
-keepattributes *Annotation*
-keepclassmembers class ** {
    @kotlin.Metadata *;
}

# Don't strip our model classes — they're hand-built JSON shapes the web
# app depends on field-for-field.
-keep class com.alpacabos.printbridge.label.** { *; }
-keep class com.alpacabos.printbridge.queue.JobStatus { *; }

# USB and notification API surface that ProGuard sometimes incorrectly removes
-keep class android.hardware.usb.** { *; }
