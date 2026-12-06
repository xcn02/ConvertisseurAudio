# Keep R8 shrinking and optimization enabled, but preserve original names.
-dontobfuscate

# Preserve JNI method names
-keep class fr.local.convertisseuraudio.RnnoiseNative { *; }
-keep class fr.local.convertisseuraudio.WhisperNative { *; }
-keep class fr.local.convertisseuraudio.WhisperCallbacks { *; }

# Sherpa JNI config fields and methods are addressed by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
