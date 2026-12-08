# Keep R8 shrinking and optimization enabled, but preserve original names.
-dontobfuscate

# Preserve JNI method names
-keep class fr.local.convertisseuraudio.RnnoiseNative { *; }
-keep class fr.local.convertisseuraudio.WhisperNative { *; }
-keep interface fr.local.convertisseuraudio.WhisperProgressCallback { *; }
-keep class * implements fr.local.convertisseuraudio.WhisperProgressCallback { *; }
