# Keep QuickDrop model classes & NFC HCE service
-keep class com.quickdrop.app.model.** { *; }
-keep class com.quickdrop.app.nfc.QuickDropHceService { *; }

# OkHttp optional platform classes
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
