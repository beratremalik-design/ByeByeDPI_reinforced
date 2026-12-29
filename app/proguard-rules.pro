# Keep JNI methods
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class io.github.romanvht.byedpi.core.ByeDpiProxy { *; }

-keep,allowoptimization class io.github.romanvht.byedpi.core.TProxyService { *; }
-keep,allowoptimization class io.github.romanvht.byedpi.activities.** { *; }
-keep,allowoptimization class io.github.romanvht.byedpi.services.** { *; }
-keep,allowoptimization class io.github.romanvht.byedpi.receiver.** { *; }

-keep class io.github.romanvht.byedpi.fragments.** {
    <init>();
}

-keep,allowoptimization class io.github.romanvht.byedpi.data.** {
    <fields>;
}

-keepattributes Signature
-keepattributes *Annotation*

# P6 (этап 13): Gson-модели генератора рефлексивно сериализуются —
# keep по полям (имена JSON = @SerializedName, но R8 не должен трогать
# классы/поля/сигнатуры): кэш оценок (CacheEntry/X2Snapshot) и чекпоинт
# сессии (SessionCheckpoint/CheckpointIndividual). SnakeYAML грузит
# Map/List — keep не требуется.
-keep class io.github.romanvht.byedpi.generator.cache.CacheEntry { *; }
-keep class io.github.romanvht.byedpi.generator.cache.X2Snapshot { *; }
-keep class io.github.romanvht.byedpi.generator.session.SessionCheckpoint { *; }
-keep class io.github.romanvht.byedpi.generator.session.CheckpointIndividual { *; }

-repackageclasses 'ru.romanvht'
-renamesourcefileattribute ''
-keepattributes SourceFile,InnerClasses,EnclosingMethod,Signature,RuntimeVisibleAnnotations,*Annotation*,*Parcelable*
-allowaccessmodification
-overloadaggressively
-optimizationpasses 5
-verbose
-dontusemixedcaseclassnames
-adaptclassstrings
-adaptresourcefilecontents **.xml,**.json
-adaptresourcefilenames **.xml,**.json
# U2: вырезать вызовы android.util.Log из релизной сборки (в debug-APK,
# которые распространяются, чувствительные вызовы удалены в коде).
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
    public static *** w(...);
    public static *** e(...);
    public static *** wtf(...);
}
