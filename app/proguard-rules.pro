# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Preserve useful production stack traces and the JNI entry points whose names
# are compiled into pocket_tts_engine's C++ bridge.
-keepattributes SourceFile,LineNumberTable

# Audiobookshelf wire DTOs are (de)serialized with Gson. Every field carries an
# explicit @SerializedName, so renaming is safe; these rules keep Gson reflective
# access working even if a future field loses its annotation. AbsOpenIdRequest
# is persisted as JSON in SharedPreferences while a browser sign-in is pending.
-keepclassmembers class com.krossreg.frostbooksplayer.audiobookshelf.api.** { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest { <fields>; }
-keep class com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfHttpException { *; }

-keep class com.example.pocket_tts_engine.PocketTtsManager {
    native <methods>;
}

# Native code looks these callback methods up by their Java names.
-keep,allowoptimization interface com.example.pocket_tts_engine.CloneListener {
    public void onProgress(java.lang.String);
}
-keepclassmembers class * implements com.example.pocket_tts_engine.CloneListener {
    public void onProgress(java.lang.String);
}
-keep,allowoptimization interface com.example.pocket_tts_engine.PocketTtsStreamSink {
    public boolean onChunk(byte[]);
}
-keepclassmembers class * implements com.example.pocket_tts_engine.PocketTtsStreamSink {
    public boolean onChunk(byte[]);
}

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
