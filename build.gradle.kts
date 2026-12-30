// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    id("com.android.application") version "8.11.0" apply false
    id("org.jetbrains.kotlin.android") version "2.2.0" apply false
}

// Этап 15 (P7) / волна 2, этап 2: эталонная сверка ассетов генератора с
// Python-валидаторами, перенесёнными из эталонной базы в tools/generator/.
// Задача verifyGeneratorAssets запускает ОБА валидатора:
//   - test_param_space_v2.py: 87 юнит-тестов эталонного алгоритма v2.1
//     (shell_split/getopt/cform/check_value/validate_line), полнота
//     пространства по флагам ядра;
//   - validate_v2_packs.py: «золотой стенд» 52/52 (пак S 22 — decode из
//     блоба DefaultStrategyPack, legacy 30 — фикстура test resources) +
//     54 предупреждения контекста групп; требует PyYAML.
// Ассет app/src/main/assets/generator/param_space.yaml — тот же файл, что
// упакуется в APK: расхождение ассета с эталонным алгоритмом валит задачу.
// «Новый параметр ядра = YAML + constraints без правки Kotlin» проверяется
// тем же стендом (TestSpecCompleteness: все флаги options[] ядра в спеке).
// Интерпретатор: -PpythonExecutable=... (приоритет), иначе python на Windows
// и python3 на остальных ОС (Linux/CI: python3 + PyYAML предустановлены;
// Windows-job CI ставит PyYAML перед запуском).
// Вывод принудительно UTF-8: на windows-раннере GitHub stdout Python по
// умолчанию cp1252 и печать кириллицы в validate_v2_packs.py падала с
// UnicodeEncodeError (финальная строка «ИТОГО: 52/52 …»).
val pythonExecutable: String = providers.gradleProperty("pythonExecutable")
    .orElse(
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "python"
        } else {
            "python3"
        },
    )
    .get()

fun registerGeneratorPythonCheck(name: String, script: String, descriptionText: String) =
    tasks.register<Exec>(name) {
        group = "verification"
        description = descriptionText
        workingDir = rootDir
        // UTF-8 для stdout/stderr Python на Windows (cp1252 на CI-раннере).
        environment("PYTHONIOENCODING", "utf-8")
        commandLine(pythonExecutable, script)
    }

val verifyParamSpaceV2 = registerGeneratorPythonCheck(
    "verifyParamSpaceV2",
    "tools/generator/test_param_space_v2.py",
    "Эталонный алгоритм v2.1: 87 юнит-тестов param_space/constraints",
)
val verifyV2Packs = registerGeneratorPythonCheck(
    "verifyV2Packs",
    "tools/generator/validate_v2_packs.py",
    "Золотой стенд 52/52 + предупреждения контекста групп (нужен PyYAML)",
)
tasks.register("verifyGeneratorAssets") {
    group = "verification"
    description =
        "Оба Python-валидатора ассетов генератора (test_param_space_v2 + validate_v2_packs)"
    dependsOn(verifyParamSpaceV2, verifyV2Packs)
}
