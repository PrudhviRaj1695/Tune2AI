# llama_jni.cpp calls into Kotlin by name (GetMethodID "onPiece") and registers natives by their Java names.
-keep class com.tune2ai.sdk.llama.LlamaNative { *; }
-keep interface com.tune2ai.sdk.llama.TokenSink { *; }
-keepclasseswithmembernames class * { native <methods>; }
