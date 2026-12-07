# Tune2AI Studio release rules (R8). Everything below is looked up by name from outside Kotlin/Java code, so
# shrinking or renaming it would break the app only at run time, not at build time.

# The page calls these by name through window.Tune2AIBridge.
-keepclassmembers class com.tune2ai.studio.StudioBridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes JavascriptInterface

# WorkManager creates the sync worker from its class name.
-keep class com.tune2ai.studio.SyncWorker { <init>(...); }

# The notification listener and activities are named in the manifest and are kept by AGP; the listener's static
# state is read by name from the bridge.
-keep class com.tune2ai.studio.StudioNotificationListener { *; }

# Readable crash reports in Play Console (upload mapping.txt with the release).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
