import org.apache.tools.ant.taskdefs.condition.Os

plugins {
    id("rikkahub.android.library")
}

val webUiDir = rootProject.layout.projectDirectory.dir("web-ui")
val webStaticResourcesDir = layout.projectDirectory.dir("src/main/resources/static")

// 打包和拷贝拆成两步，两步都直接调 node，Windows 上不再经过 cmd。
//
// 原因：某些环境下 cmd 启动外部程序的请求会被拒绝（退出码 5「拒绝访问」），
// 而 gradle 直接启动 node 是通的。所以只要能不经过 cmd 就不经过它。
// 顺带也不再依赖任何写死盘符的本地脚本。
val bundleWebUi = tasks.register<Exec>("bundleWebUi") {
    group = "build"
    description = "Bundle web-ui into web-ui/build/client."

    workingDir = webUiDir.asFile
    when {
        Os.isFamily(Os.FAMILY_MAC) -> commandLine("zsh", "-ic", "pnpm exec react-router build")
        else -> commandLine("node", "node_modules/@react-router/dev/bin.js", "build")
    }

    inputs.files(
        webUiDir.file("package.json"),
        webUiDir.file("pnpm-lock.yaml"),
        webUiDir.file("components.json"),
        webUiDir.file("react-router.config.ts"),
        webUiDir.file("tsconfig.json"),
        webUiDir.file("vite.config.ts"),
        webUiDir.file("vite-env.d.ts")
    )
    inputs.dir(webUiDir.dir("app"))
    inputs.dir(webUiDir.dir("public"))
    outputs.dir(webUiDir.dir("build/client"))
}

val buildWebUi = tasks.register<Exec>("buildWebUi") {
    group = "build"
    description = "Copy bundled web-ui output into the web module resources."

    dependsOn(bundleWebUi)
    workingDir = webUiDir.asFile
    when {
        Os.isFamily(Os.FAMILY_MAC) -> commandLine("zsh", "-ic", "pnpm exec tsx copy.ts")
        else -> commandLine("node", "node_modules/tsx/dist/cli.mjs", "copy.ts")
    }

    inputs.dir(webUiDir.dir("build/client"))
    inputs.file(webUiDir.file("copy.ts"))
    outputs.dir(webStaticResourcesDir)
}

android {
    namespace = "me.rerere.rikkahub.web"

    defaultConfig {
        minSdk = 24
    }
}

tasks.named("preBuild") {
    dependsOn(buildWebUi)
}

dependencies {
    implementation(libs.androidx.core.ktx)

    // ktor server
    implementation(libs.ktor.server.default.headers)
    implementation(libs.ktor.server.conditional.headers)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.cors)
    api(libs.ktor.server.auth)
    api(libs.ktor.server.core)
    implementation(libs.ktor.server.host.common)
    api(libs.ktor.server.content.negotiation)
    api(libs.ktor.server.status.pages)
    api(libs.ktor.server.sse)
    api(libs.ktor.server.cio)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
