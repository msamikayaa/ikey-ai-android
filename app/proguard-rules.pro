# OkHttp, coroutines and ML Kit ship their own consumer rules.
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod
# The IME service, activity and FileProvider are referenced from the manifest and kept by AAPT rules.
# org.json is part of the platform; nothing in the app uses reflection.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
