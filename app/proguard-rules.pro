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

# Strip verbose/debug logging from release. These calls used to survive into the shipped app,
# where they still executed and still built their strings -- folder paths, book and author
# names, LAN peers and HTTP request lines all reached logcat, and the SAF scanner alone logs 52
# times per pass. Warnings and errors stay: they are what makes a user bug report useful.
# (proguard-android-optimize.txt is in use, so -assumenosideeffects is honoured.)
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
}

# Audiobookshelf wire DTOs are (de)serialized with Gson. Every field carries an
# explicit @SerializedName, so renaming is safe; these rules keep Gson reflective
# access working even if a future field loses its annotation. AbsOpenIdRequest
# is persisted as JSON in SharedPreferences while a browser sign-in is pending.
-keepclassmembers class com.krossreg.frostbooksplayer.audiobookshelf.api.** { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.audiobookshelf.auth.AbsOpenIdRequest { <fields>; }
-keep class com.krossreg.frostbooksplayer.audiobookshelf.api.AudiobookshelfHttpException { *; }

# The same Gson/R8 hazard applies outside the Audiobookshelf package. These types are
# (de)serialized reflectively: the OpenLibrary/Wikipedia author lookups, the author-portrait
# cache metadata, and the home-screen section cache. Every field carries an explicit
# @SerializedName, so renaming would still bind correctly -- but R8 is also free to *remove*
# a field it cannot see being read, and enum unboxing would take AuthorPortraitProvider with
# it. Keeping the members outright is the cheap, unambiguous guarantee.
-keepclassmembers class com.krossreg.frostbooksplayer.core.objects.HomeSectionsCache { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.core.objects.SectionItemCache { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.core.objects.CollectionCache { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.core.objects.AuthorCache { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.core.OpenLibrary** { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.core.Wikipedia** { <fields>; }
-keepclassmembers class com.krossreg.frostbooksplayer.core.AuthorPortraitCacheMetadata { <fields>; }
-keepclassmembers enum com.krossreg.frostbooksplayer.core.AuthorPortraitProvider { *; }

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
