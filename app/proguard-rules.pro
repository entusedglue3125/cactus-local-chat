# Keep JNI bridge methods and native callbacks intact
-keep class com.cactus.localchat.jni.CactusJNI {
    native <methods>;
}
-keep class com.cactus.localchat.jni.CactusTokenCallback {
    public boolean onToken(java.lang.String);
}
-keepclassmembers class * implements com.cactus.localchat.jni.CactusTokenCallback {
    public boolean onToken(java.lang.String);
}
