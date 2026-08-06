# Native symbol names are bound to this exact class and method name.
-keep class com.krossreg.tts.qwen.NativeOps {
    native <methods>;
}

# Gson reads the installed artifact manifest by field name.
-keepclassmembers class com.krossreg.tts.qwen.QwenArtifact {
    <fields>;
}
-keepclassmembers class com.krossreg.tts.qwen.QwenArtifactManifest {
    <fields>;
}
-keepclassmembers class com.krossreg.tts.qwen.QwenRuntime {
    <fields>;
}
