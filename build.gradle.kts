import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        intellijIdea("2026.1.5")
        // The bundled-code tests: IntelliLang's Java comment injection, and two template languages.
        bundledPlugin("com.intellij.java")
        bundledPlugin("com.intellij.velocity")
        bundledPlugin("org.intellij.plugins.markdown")
        testFramework(TestFrameworkType.Platform)
    }
}

tasks.test {
    // The tests write their reports here.
    systemProperty("repro.outputDir", layout.buildDirectory.dir("repro").get().asFile.absolutePath)
    // Stress sizes, for example -Prepro.stressSeconds=300
    for (name in listOf("repro.stressSeconds", "repro.stressThreads", "repro.daemonSeconds")) {
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
        showStackTraces = false
    }
}
