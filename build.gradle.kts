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
        // IntelliJ IDEA 2026.3.1
        intellijIdea("263.8311.100")
        // From 2026.3, XML PSI is in the bundled XML plugin.
        bundledPlugin("com.intellij.xml")
        // The bundled-code test: IntelliLang's Java comment injection, and Markdown. 2026.3 no longer bundles Velocity.
        bundledPlugin("com.intellij.java")
        bundledPlugin("org.intellij.plugins.markdown")
        testFramework(TestFrameworkType.Platform)
    }
}

fun Test.passReproProperties(outputDir: File) {
    // The tests write their reports here.
    systemProperty("repro.outputDir", outputDir.absolutePath)
    // Stress sizes, for example -Prepro.stressSeconds=300
    for (name in listOf("repro.stressSeconds", "repro.stressThreads", "repro.daemonSeconds", "repro.impactSeconds", "repro.probeSizes", "repro.probeSeconds")) {
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
}

tasks.test {
    passReproProperties(layout.buildDirectory.dir("repro").get().asFile)
    // The highlightImpact and gapProbe tasks run these.
    filter.excludeTestsMatching("*.testHighlightImpact*")
    filter.excludeTestsMatching("*.MarkdownGapProbeTest")
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = TestExceptionFormat.FULL
        showStackTraces = false
    }
}

// bundledRace: MarkdownInjectionRaceTest in N fresh test JVMs, one after another, then one summary. Whether the base
// root comes first is each JVM's own HashSet order, so a single JVM may not show the race.
val raceJvms = providers.gradleProperty("repro.jvms").map(String::toInt).getOrElse(8)
val raceDir = layout.buildDirectory.dir("bundled-race").get().asFile
(1..raceJvms).forEach { i ->
    intellijPlatformTesting.testIde.register("bundledRace$i") {
        task {
            val dir = raceDir.resolve("jvm-$i")
            passReproProperties(dir)
            useJUnit()
            testClassesDirs = tasks.test.get().testClassesDirs
            classpath = tasks.test.get().classpath
            // That classpath holds the plugin jar from the test sandbox.
            dependsOn("prepareTestSandbox")
            filter.includeTestsMatching("*.MarkdownInjectionRaceTest")
            ignoreFailures = true
            outputs.upToDateWhen { false }
            doFirst { dir.deleteRecursively() }
            testLogging { events("failed", "skipped") }
            if (i > 1) mustRunAfter("bundledRace${i - 1}")
        }
    }
}

tasks.register("bundledRace") {
    group = "verification"
    description = "Runs MarkdownInjectionRaceTest in -Prepro.jvms= fresh JVMs (default 8) and fails if any shows the race."
    dependsOn((1..raceJvms).map { "bundledRace$it" })
    val jvms = raceJvms
    val dir = raceDir
    doLast {
        fun counts(file: File): String? {
            if (!file.isFile) return null
            val line = file.readLines().firstOrNull { it.startsWith("rounds ") || it.startsWith("passes ") } ?: return null
            val match = Regex("""^(rounds|passes) (\d+), \1 with an? [^\d]*?(\d+),""").find(line) ?: return line
            val (unit, total, failing) = match.destructured
            return "$failing of $total $unit missed a root"
        }
        var baseFirst = 0
        var raceShown = 0
        val problems = mutableListOf<String>()
        println("bundledRace: MarkdownInjectionRaceTest in $jvms fresh JVMs")
        for (i in 1..jvms) {
            val jvm = dir.resolve("jvm-$i")
            val orderLine = jvm.resolve("markdown-fixture.txt").takeIf { it.isFile }?.readLines()?.getOrNull(2)
            if (orderLine == null) {
                println("JVM $i: no report")
                problems += "JVM $i wrote no report"
                continue
            }
            val first = orderLine.endsWith("is first")
            val position = if (first) "base-first" else "base-last"
            val stress = counts(jvm.resolve("markdown-stress-$position.txt"))
            val daemon = counts(jvm.resolve("markdown-daemon-stress-$position.txt"))
            println("JVM $i: $orderLine; stress: ${stress ?: "no report"}; highlighting: ${daemon ?: "no report"}")
            val failed = listOfNotNull(stress, daemon).any { !it.startsWith("0 of") }
            if (first) {
                baseFirst++
                if (failed) raceShown++
            } else if (failed) {
                problems += "JVM $i has the base root last but missed a root"
            }
        }
        println("base root first in $baseFirst of $jvms JVMs; the race showed in $raceShown of those $baseFirst")
        when {
            raceShown > 0 -> throw GradleException(
                "the race showed in $raceShown of the $baseFirst JVMs whose base root came first; reports in $dir"
            )
            problems.isNotEmpty() -> throw GradleException(problems.joinToString("; "))
            baseFirst == 0 -> throw GradleException(
                "no JVM came out with the base root first, so this run cannot show the race either way; run ./gradlew bundledRace again"
            )
        }
    }
}

// highlightImpact: what the editor shows after a pass that missed a root, on the five-root fixture, base first and last.
intellijPlatformTesting.testIde.register("highlightImpact") {
    task {
        passReproProperties(layout.buildDirectory.dir("impact").get().asFile)
        useJUnit()
        testClassesDirs = tasks.test.get().testClassesDirs
        classpath = tasks.test.get().classpath
        dependsOn("prepareTestSandbox")
        filter.includeTestsMatching("*.InjectedRootsRaceTest.testHighlightImpact*")
        outputs.upToDateWhen { false }
        testLogging {
            events("passed", "failed", "skipped")
            showStandardStreams = true
            exceptionFormat = TestExceptionFormat.FULL
            showStackTraces = false
        }
    }
}

// gapProbe: how long the bundled Markdown injection's gap is, and how often the daemon's injections meet it.
intellijPlatformTesting.testIde.register("gapProbe") {
    task {
        passReproProperties(layout.buildDirectory.dir("gap-probe").get().asFile)
        useJUnit()
        testClassesDirs = tasks.test.get().testClassesDirs
        classpath = tasks.test.get().classpath
        dependsOn("prepareTestSandbox")
        filter.includeTestsMatching("*.MarkdownGapProbeTest")
        outputs.upToDateWhen { false }
        testLogging {
            events("passed", "failed", "skipped")
            showStandardStreams = true
        }
    }
}
