import io.izzel.taboolib.gradle.Basic
import io.izzel.taboolib.gradle.Bukkit
import io.izzel.taboolib.gradle.CommandHelper

plugins {
    kotlin("jvm") version "2.3.20"
    id("io.izzel.taboolib") version "2.0.38"
    id("com.gradleup.shadow") version "9.3.0"
}

group = "com.linmumua.mucreate"
version = "0.1.0"

taboolib {
    env {
        install(Basic, Bukkit, CommandHelper)
    }
    version {
        taboolib = "6.3.0-75b18a2"
        coroutines = "1.7.3"
    }
    description {
        name("MuCreate")
        load("STARTUP")
        bukkitApi("26.1.2")
        contributors {
            name("linmumua")
        }
        dependencies {
            // TabooLib 是硬前置；CraftEngine 必须先就绪才能拿到物品
            name("CraftEngine")
            // ArcMenu：数值框调值 GUI（托管应用 + 滚轮捕获），硬依赖
            name("ArcMenu")
            // ProtocolLib：虚拟展示实体（发包实体）的唯一通道。
            // 用 optional → 生成 softdepend：它缺失时插件照常加载，virtual/ 整体降级回真实实体；
            // 写成硬前置会让整个插件在没装 ProtocolLib 的服务器上直接加载失败。
            name("ProtocolLib").optional(true)
        }
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")
    compileOnly("net.momirealms:craft-engine-core:26.8.2") {
        isTransitive = false
    }
    compileOnly("net.momirealms:craft-engine-bukkit:26.8.2") {
        isTransitive = false
    }
    // ArcMenu 无公开 maven 仓库 → 直接引用测试服里的同版本 jar（只用 com.fentai.arcmenu.api 公开接口）
    //
    // ⚠ 顺序有讲究：ArcMenu-3.4.3.jar 是**胖 jar**，里面内嵌了旧版 adventure（4.21 之前，没有
    // `Audience#showDialog` 与 `net.kyori.adventure.dialog.DialogLike`）。Gradle 把**直接依赖**排在
    // 传递依赖之前，所以 ArcMenu 的胖 jar 会遮蔽 paper-api 传递来的 adventure-api 4.26.1，
    // 导致 Paper Dialog 相关符号全部 Unresolved reference。
    // 修复：把 adventure-api 4.26.1 显式提升为直接依赖，并声明在 ArcMenu 之前 → 它在 classpath 上更靠前。
    // 必须与 paper-api 26.1.2 传递解析出的版本一致（4.26.1），否则运行期方法签名可能对不上。
    compileOnly("net.kyori:adventure-api:4.26.1")
    compileOnly(fileTree("../../../create/plugins") { include("ArcMenu-*.jar") })
    // ProtocolLib：虚拟展示实体（发包）依赖。直接用测试服里的同版本 jar，
    // 与服务器实际加载的 5.4.0（folia-supported，mojang 映射）保持同一口径。
    // 源码里对 ProtocolLib 的全部引用都集中在 virtual/ 包内，且都用 runCatching 包着 ——
    // 它没装/没启用时 virtual/ 直接降级，不会拖垮插件其余部分。
    compileOnly(fileTree("../../../create/plugins") { include("ProtocolLib*.jar") })

    testImplementation(kotlin("test"))
    // 单测需要 Bukkit 类型（BlockFace 等）；主代码用 compileOnly，测试必须单独给一份
    testImplementation("io.papermc.paper:paper-api:26.1.2.build.74-stable")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_25)
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    useJUnitPlatform()
}

/*
 * 把工作区的 craftengine/create 打进 jar，并生成 .index。
 *
 * 为什么需要 .index：jar 内目录不可枚举，运行期只能按名取单文件，
 * 所以构建期把全部相对路径写成索引，插件启动时按索引逐条释放。
 */
val cePackDir = layout.projectDirectory.dir("../craftengine/create")
val ceBundleOut = layout.buildDirectory.dir("generated/ce-bundle")

val bundleCePack by tasks.registering {
    val src = cePackDir
    val out = ceBundleOut
    inputs.dir(src)
    outputs.dir(out)
    doLast {
        val srcRoot = src.asFile
        val destRoot = out.get().asFile.resolve("craftengine/create")
        if (destRoot.exists()) destRoot.deleteRecursively()
        destRoot.mkdirs()
        val index = mutableListOf<String>()
        srcRoot.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(srcRoot).invariantSeparatorsPath
            val dst = File(destRoot, rel)
            dst.parentFile.mkdirs()
            f.copyTo(dst, overwrite = true)
            index += rel
        }
        File(destRoot, ".index").writeText(index.sorted().joinToString("\n") + "\n")
        println("CE 包已打包：${index.size} 个文件 + .index")
    }
}

sourceSets.main {
    resources.srcDir(ceBundleOut)
}

tasks.named("processResources") {
    dependsOn(bundleCePack)
}


/*
 * 构建口径（实测踩过，勿改）：
 *
 * TabooLib 2.0.38 的产物是 **普通 jar**（`build/libs/MuCreate-0.1.0.jar`）：
 *   - 内含 plugin.yml 与 META-INF/taboolib/*；
 *   - 并把 taboolib 类**重定位**到 com/linmumua/mucreate/taboolib/ 下（避免与其它 TabooLib 插件冲突）。
 *
 * 而 com.gradleup.shadow 的 `shadowJar` 会重新打一份未重定位的 taboolib/**，
 * 且不会自动带上 taboolibMainTask 生成的 plugin.yml —— 用它反而破坏产物。
 *
 * 因此本项目**交付普通 jar**：
 *   ./gradlew clean jar taboolibMainTask
 *   → build/libs/MuCreate-0.1.0.jar
 *
 * 只有将来引入额外的、需要 shade 的运行期依赖时，才需要重新设计 shadow 接线。
 */

tasks.named("jar") {
    finalizedBy("taboolibMainTask")
}

// 临时诊断：打印 compileClasspath 上的 adventure/paper jar
tasks.register("printCc") {
    doLast {
        configurations.getByName("compileClasspath").files
            .filter { it.name.contains("adventure") || it.name.contains("paper-api") }
            .forEach { println("CC: ${it.name}") }
    }
}
