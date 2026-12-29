// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    id("com.android.application") version "8.11.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.0" apply false
}

// Этап 15 (P7): эталонная сверка ассетов генератора с Python-валидаторами,
// перенесёнными из эталонной базы в tools/generator/ как отслеживаемый код.
// Проверяет: 87 юнит-тестов эталонного алгоритма v2.1 (shell_split/getopt/
// cform/check_value/validate_line), полноту пространства по флагам ядра и
// «золотой стенд» 52/52 (пак S 22 — decode из блоба DefaultStrategyPack,
// legacy 30 — фикстура test resources) + 54 предупреждения контекста групп.
// Ассет app/src/main/assets/generator/param_space.yaml — тот же файл, что
// упакуется в APK: расхождение ассета с эталонным алгоритмом валит задачу.
// «Новый параметр ядра = YAML + constraints без правки Kotlin» проверяется
// тем же стендом (TestSpecCompleteness: все флаги options[] ядра в спеке).
// Требует python3 + PyYAML (CI ubuntu-latest — предустановлены).
tasks.register<Exec>("verifyGeneratorAssets") {
    group = "verification"
    description =
        "Эталонные Python-валидаторы ассетов генератора: спека 87 тестов + стенд 52/52"
    workingDir = rootDir
    commandLine("python3", "tools/generator/test_param_space_v2.py")
}
