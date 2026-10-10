import java.net.URI

/**
 * 本机网络适配（实测结论）：
 *  1. Gradle 的 JVM 不读取 HTTP_PROXY/HTTPS_PROXY，直连 GitHub/Google 会 TLS 握手失败。
 *  2. dl.google.com 对部分 AGP 传递依赖（如 tensorflow-lite-metadata）返回 404。
 * 因此统一改用国内镜像：
 *  - Google/Android 构件 → 阿里云 google 镜像
 *  - Maven Central构件 → 腾讯云 public 镜像
 *  - Gradle Plugin Portal 构件 → 阿里云 gradle-plugin 镜像
 * 官方地址仅作为最后兜底。
 *
 * 代理地址从环境变量动态读取，不硬编码端口。
 */
fun applyProxyFromEnv() {
    val raw = System.getenv("HTTPS_PROXY")
        ?: System.getenv("https_proxy")
        ?: System.getenv("HTTP_PROXY")
        ?: System.getenv("http_proxy")
        ?: return

    val uri = runCatching { URI(raw) }.getOrNull() ?: return
    val host = uri.host ?: return
    val port = uri.port.takeIf { it > 0 } ?: return

    System.setProperty("http.proxyHost", host)
    System.setProperty("http.proxyPort", port.toString())
    System.setProperty("https.proxyHost", host)
    System.setProperty("https.proxyPort", port.toString())
}

applyProxyFromEnv()

pluginManagement {
    repositories {
        maven(url = "https://maven.aliyun.com/repository/google")
        maven(url = "https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        maven(url = "https://maven.aliyun.com/repository/gradle-plugin")
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven(url = "https://maven.aliyun.com/repository/google")
        maven(url = "https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
        google()
    }
}

rootProject.name = "FlexClash"
include(":app")