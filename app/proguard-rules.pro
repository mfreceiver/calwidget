# CalWidget R8 规则（M0 基线；M6/M7 随桌面挂件与 assembleRelease 实测补充）
# ───────────────────────── 通用 ─────────────────────────
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, AnnotationDefault

# ───────────────────────── kotlinx-serialization ─────────────────────────
# @Serializable 类的生成序列化器与 Companion 必须以反射可见的方式保留
-keep,includedescriptorclasses class cn.vectory.calwidget.**$$serializer { *; }
-keepclassmembers class cn.vectory.calwidget.** {
    *** Companion;
}
-keepclasseswithmembers class cn.vectory.calwidget.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ───────────────────────── OkHttp / OkIO 可选依赖 ─────────────────────────
# Conscrypt / BouncyCastle / OpenJSSE 等未打包，OkHttp 会按反射探测
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ───────────────────────── security-crypto → Tink 引用的 errorprone 注解（仅编译期） ─────────────────────────
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.RestrictedApi

# ───────────────────────── WorkManager（Room 子类，R8 full mode 会剥掉无参构造器） ─────────────────────────
-keepclassmembers class * extends androidx.room.RoomDatabase { <init>(); }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }

# ───────────────────────── 桌面挂件（Receiver 由 manifest 引用；列表服务 AgendaListService 同样由 manifest 引用） ─────────────────────────
-keep class * extends android.appwidget.AppWidgetProvider { *; }
