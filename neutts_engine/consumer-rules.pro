# The public API is invoked directly from the debug preview. JNI entry points use
# their fully qualified names, so keep the manager and callback interface.
-keep class com.neuphonic.neutts.NeuTtsManager { *; }
-keep interface com.neuphonic.neutts.NeuTtsPcmSink { *; }
