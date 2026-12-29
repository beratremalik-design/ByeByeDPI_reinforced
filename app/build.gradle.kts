import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val abis = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

// P7/CI: -PskipNativeBuild=true отключает нативную часть (CMake/ndk-build).
// Генераторные проверки (verifyGeneratorAssets, unit-тесты, lint, debug-сборка
// без нативной части) NDK не требуют, но AGP на фазе конфигурации :app всё
// равно ищет NDK 27.0.12077973 и пытается скачать его (~660 МБ) даже при
// -x runNdkBuild; в CI эта автозагрузка падала с «Archive is not a ZIP
// archive». Обычные локальные сборки (без флага) собирают нативную часть
// как раньше.
val skipNativeBuild: Boolean = providers.gradleProperty("skipNativeBuild")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
    .get()

android {
    namespace = "io.github.romanvht.byedpi"
    //noinspection GradleDependency
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.romanvht.byedpi"
        minSdk = 21
        //noinspection OldTargetApi
        targetSdk = 34
        versionCode = 2010
        versionName = "2.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.addAll(abis)
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    buildTypes {
        release {
            buildConfigField("String", "VERSION_NAME",  "\"${defaultConfig.versionName}\"")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isMinifyEnabled = true
            isShrinkResources = true
        }
        debug {
            // U9: приставка -debug в имени версии больше не используется
            // (название программы без суффиксов, решение 2026-11-28)
            buildConfigField("String", "VERSION_NAME",  "\"${defaultConfig.versionName}\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }

    if (!skipNativeBuild) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    // https://android.izzysoft.de/articles/named/iod-scan-apkchecks?lang=en#blobs
    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = true
        }
    }

    // CI (P7, этап 15): lintDebug валиет сборку на НОВЫХ нарушениях; исторические
    // (~47, legacy-код вне генератора — MissingTranslation и пр.) подавлены
    // baseline-файлом. Обновление:
    // ./gradlew :app:updateLintBaseline -x runNdkBuild  (ревьюить diff!)
    lint {
        baseline = file("lint-baseline.xml")
    }

    // P7 (этап 15): Robolectric-интеграционные тесты Android-слоя генератора
    // (NetworkFingerprint на API 21/22/23/33, ScanBudget gate/уведомления,
    // загрузка РЕАЛЬНЫХ ассетов APK). isIncludeAndroidResources — доступ
    // тестов к ассетам/манифесту через context.assets.
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    //noinspection GradleDependency
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    // Шаг 7: ViewModel экрана генератора (§8). Явная фиксация версии, уже
    // резолвящейся транзитивно (fragment-ktx/material) — новой библиотеки в
    // графе зависимостей нет (ограничение «зависимости — только SnakeYAML»
    // соблюдено: артефакт и версия не добавляют нового).
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.google.code.gson:gson:2.14.0")
    // Единственная новая зависимость генератора стратегий (master-promt_v2 §1):
    // разбор assets/generator/param_space.yaml.
    implementation("org.yaml:snakeyaml:2.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    // P7 (этап 15): Robolectric — Android-рантайм на JVM для интеграционных
    // тестов слоя генератора (правило 10 промта: testImplementation допустим,
    // если без него нельзя; обоснование — NetworkFingerprint/ScanBudget/
    // assets-путь нетестируемы чистой JVM). Прод-зависимости не расширяются.
    testImplementation("org.robolectric:robolectric:4.14.1")
}

// Robolectric качает android-all-artifacts СОБСТВЕННЫМ Maven-resolver'ом —
// мимо репозиториев Gradle и init-скриптов. По умолчанию используется
// Maven Central (https://repo1.maven.org/maven2); при необходимости зеркало
// переопределяется Gradle-свойством -ProbolectricRepoUrl=<url> или
// переменной окружения ROBOLECTRIC_REPO_URL. Локальный кэш resolver'а —
// ~/.m2/repository (в CI кэшируется шагом actions/cache по ~/.m2 —
// повторные прогоны не качают ~0.5 ГБ android-all).
// NB: robolectric.dependency.dir НЕ использовать — он включает offline-режим
// (LocalDependencyResolver) без загрузки.
val robolectricRepoUrl: String = providers.gradleProperty("robolectricRepoUrl")
    .orElse(providers.environmentVariable("ROBOLECTRIC_REPO_URL"))
    .orElse("https://repo1.maven.org/maven2")
    .get()
tasks.withType<Test>().configureEach {
    systemProperty(
        "robolectric.dependency.repo.url",
        robolectricRepoUrl,
    )
}

tasks.register<Exec>("runNdkBuild") {
    group = "build"
    if (skipNativeBuild) {
        enabled = false
    } else {
        val ndkDir = android.ndkDirectory
        executable = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "$ndkDir\\ndk-build.cmd"
        } else {
            "$ndkDir/ndk-build"
        }
        setArgs(listOf(
            "NDK_PROJECT_PATH=build/intermediates/ndkBuild",
            "NDK_LIBS_OUT=src/main/jniLibs",
            "APP_BUILD_SCRIPT=src/main/jni/Android.mk",
            "NDK_APPLICATION_MK=src/main/jni/Application.mk"
        ))

        println("Command: $commandLine")
    }
}

tasks.preBuild {
    dependsOn("runNdkBuild")
}
