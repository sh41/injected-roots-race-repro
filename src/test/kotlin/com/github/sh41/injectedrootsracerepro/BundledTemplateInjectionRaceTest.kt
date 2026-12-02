package com.github.sh41.injectedrootsracerepro

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.lang.Language
import com.intellij.lang.LanguageAnnotators
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.LightPlatformCodeInsightFixture4TestCase
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/**
 * The same race with bundled code only: IntelliLang's `// language=` comment injection puts a bundled two-root template
 * language into a Java string literal. The loop order of the two roots is this JVM's `HashSet` order, so whether the
 * base root comes first cannot be chosen; each report records it.
 */
abstract class BundledTemplateInjectionRaceTest(
    private val languageId: String,
    /** The string literal's content, without quotes; its first five characters find the host. */
    private val template: String,
) : LightPlatformCodeInsightFixture4TestCase() {

    private val reportPrefix = languageId.lowercase()

    /** Records which roots' leaves an annotator ran on. The daemon runs its own instances of it, hence the static set. */
    class RootAnnotator : Annotator {
        override fun annotate(element: PsiElement, holder: AnnotationHolder) {
            if (element.firstChild != null) return
            if (!InjectedLanguageManager.getInstance(element.project).isInjectedFragment(element.containingFile)) return
            seen += element.language
        }

        companion object {
            val seen: MutableSet<Language> = ConcurrentHashMap.newKeySet()
        }
    }

    private class Observed(val file: PsiFile, val missing: List<Language>)

    private var pad = 0
    private lateinit var base: Language

    /** The platform's order of the injected view provider's roots in this JVM, which is also `parseFile`'s loop order. */
    private lateinit var order: List<Language>
    private lateinit var viewProviderClass: String

    override fun setUp() {
        super.setUp()
        base = Language.findLanguageByID(languageId) ?: error("no bundled plugin provides the language $languageId")
        myFixture.configureByText(
            "Host.java",
            """
            class Host {
                int pad = 0;
                void render() {
                    // language=$languageId
                    String template = "$template";
                }
            }
            """.trimIndent()
        )
        val injected = injectedFiles(host()).single()
        order = injected.viewProvider.languages.toList()
        viewProviderClass = injected.viewProvider.javaClass.name
        for (language in order) {
            LanguageAnnotators.INSTANCE.addExplicitExtension(language, RootAnnotator(), testRootDisposable)
        }
    }

    @Test
    fun testCommentInjectionGivesAMultiRootTemplateFile() {
        val injected = injectedFiles(host()).single()
        report("$reportPrefix-fixture", listOf(
            "injected ${injected.language.id} into ${host().text}",
            "view provider ${injected.viewProvider.javaClass.name}, base ${injected.viewProvider.baseLanguage.id}",
            "roots ${injected.viewProvider.allFiles.joinToString { "${it.language.id}: ${it.javaClass.simpleName}" }}",
        ))
        assertEquals("com.intellij.psi.impl.source.tree.injected.MultipleRootsInjectedFileViewProvider\$Template", viewProviderClass)
        assertEquals(base, injected.viewProvider.baseLanguage)
        assertEquals("roots", 2, injected.viewProvider.allFiles.size)
    }

    @Test
    fun testStressBaseFirst() {
        assumeBaseRoot(first = true)
        stress("$reportPrefix-stress-base-first", serialise = false)
    }

    @Test
    fun testStressBaseFirstSerialised() {
        assumeBaseRoot(first = true)
        stress("$reportPrefix-stress-base-first-serialised", serialise = true)
    }

    @Test
    fun testStressBaseLast() {
        assumeBaseRoot(first = false)
        stress("$reportPrefix-stress-base-last", serialise = false)
    }

    @Test
    fun testDaemonStressBaseFirst() {
        assumeBaseRoot(first = true)
        daemonStress("$reportPrefix-daemon-stress-base-first")
    }

    @Test
    fun testDaemonStressBaseLast() {
        assumeBaseRoot(first = false)
        daemonStress("$reportPrefix-daemon-stress-base-last")
    }

    /**
     * The base root's place in the loop is this JVM's `HashSet` order, not the test's choice, so a test that needs one
     * place is skipped in a JVM that has the other, rather than passing for the wrong reason.
     */
    private fun assumeBaseRoot(first: Boolean) {
        val isFirst = order.first() == base
        val why = if (isFirst) {
            "the base root ${base.id} is first, so this JVM has the gap; this control needs it last"
        } else {
            "the base root ${base.id} is last, so this JVM has no gap; the race needs it first"
        }
        val skip = "root order ${ids(order)}: $why. Run again, or run `./gradlew bundledRace`, which runs this class in several fresh JVMs"
        // Gradle's console shows a skip but not its reason.
        if (isFirst != first) System.err.println("SKIPPED ${getName()}: $skip")
        Assume.assumeTrue(skip, isFirst == first)
    }

    private fun daemonStress(name: String) {
        myFixture.doHighlighting()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DAEMON_SECONDS)
        var passes = 0
        var failing = 0
        var first: Int? = null
        val missingSets = sortedMapOf<String, Int>()
        while (System.nanoTime() < deadline) {
            nextRound()
            passes++
            RootAnnotator.seen.clear()
            DaemonCodeAnalyzer.getInstance(project).restart(myFixture.file, "repro")
            myFixture.doHighlighting()
            val notAnnotated = order - RootAnnotator.seen
            if (notAnnotated.isNotEmpty()) {
                failing++
                if (first == null) first = passes
                missingSets.merge(ids(notAnnotated), 1, Int::plus)
            }
        }
        report(name, listOf(
            "$DAEMON_SECONDS s",
            "passes $passes, passes with a root not annotated $failing, first at pass ${first ?: "-"}",
            "roots not annotated: $missingSets",
        ))
        assertEquals("highlighting passes in which the annotator missed a root, of $passes; ${orderLine()}", 0, failing)
    }

    private fun stress(name: String, serialise: Boolean) {
        val threads = STRESS_THREADS
        val lock = Any()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STRESS_SECONDS)
        var rounds = 0
        var failingRounds = 0
        var firstFailingRound: Int? = null
        var observations = 0
        var missingObservations = 0
        var staleRounds = 0
        var incompleteAfterRound = 0
        val missingSets = sortedMapOf<String, Int>()
        var previous: Set<PsiFile> = emptySet()
        var example: String? = null
        while (System.nanoTime() < deadline) {
            nextRound()
            rounds++
            val host = host()
            val barrier = CyclicBarrier(threads)
            val futures = (0 until threads).map {
                ApplicationManager.getApplication().executeOnPooledThread(Callable {
                    barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    ReadAction.computeBlocking<List<Observed>, RuntimeException> {
                        if (serialise) synchronized(lock) { observe(host) } else observe(host)
                    }
                })
            }
            val observed = futures.flatMap { it.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            observations += observed.size
            val missing = observed.filter { it.missing.isNotEmpty() }
            missingObservations += missing.size
            if (missing.isNotEmpty()) {
                failingRounds++
                if (firstFailingRound == null) {
                    firstFailingRound = rounds
                    example = "round $rounds: " + observed.joinToString { "${it.file} ${describe(it)}" }
                }
                for (m in missing) missingSets.merge(ids(m.missing), 1, Int::plus)
            }
            if (observed.any { it.file in previous }) staleRounds++
            previous = observed.map { it.file }.toSet()
            if (injectedFiles(host).any { missingRoots(it).isNotEmpty() }) incompleteAfterRound++
        }
        report(name, listOf(
            "$threads threads, serialised: $serialise, $STRESS_SECONDS s",
            "rounds $rounds, rounds with a file missing a root $failingRounds, first at round ${firstFailingRound ?: "-"}",
            "files returned $observations, of which missing a root $missingObservations",
            "roots missing: $missingSets",
            "rounds that returned a file from the round before: $staleRounds",
            "rounds whose cached file still missed a root after every thread returned: $incompleteAfterRound",
        ) + listOfNotNull(example?.let { "first failing $it" }))
        assertEquals("rounds that returned the previous round's file, so did not re-inject", 0, staleRounds)
        assertEquals("rounds of $rounds in which a thread got an injected file missing a root; ${orderLine()}", 0, failingRounds)
    }

    private fun observe(host: PsiElement): List<Observed> = injectedFiles(host).map { Observed(it, missingRoots(it)) }

    private fun injectedFiles(host: PsiElement): List<PsiFile> {
        val files = mutableListOf<PsiFile>()
        InjectedLanguageManager.getInstance(project).enumerate(host) { file, _ -> files += file }
        return files
    }

    private fun missingRoots(file: PsiFile): List<Language> {
        val viewProvider = file.viewProvider
        return order.filter { viewProvider.getPsi(it) == null }
    }

    private fun describe(observed: Observed): String =
        if (observed.missing.isEmpty()) "with every root" else "with no root for ${ids(observed.missing)}"

    private fun host(): PsiLanguageInjectionHost =
        PsiTreeUtil.collectElementsOfType(myFixture.file, PsiLanguageInjectionHost::class.java).single { it.text.startsWith("\"" + template.take(5)) }

    /**
     * Edits the host file outside the host, so the cached injection is out of date, and drops the host's injected
     * documents, so the next injection finds no earlier document to merge into, as on a host's first injection.
     */
    private fun nextRound() {
        val document = myFixture.editor.document
        WriteCommandAction.runWriteCommandAction(project) {
            val text = document.charsSequence
            val start = text.indexOf("pad = ") + "pad = ".length
            document.replaceString(start, text.indexOf(';', start), (++pad).toString())
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        InjectedLanguageManager.getInstance(project).dropFileCaches(myFixture.file)
    }

    private fun orderLine(): String =
        "root order ${ids(order)}, so the base root ${base.id} is ${if (order.first() == base) "first" else "last"}"

    private fun report(name: String, lines: List<String>) {
        val header = listOf(
            "${javaClass.simpleName}.${getName()} at ${LocalDateTime.now()}",
            "${ApplicationInfo.getInstance().build}, ${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")}, " +
                "${Runtime.getRuntime().availableProcessors()} CPUs",
            orderLine(),
        )
        val text = (header + lines).joinToString("\n")
        println(text.prependIndent("REPRO "))
        val dir = File(System.getProperty("repro.outputDir") ?: error("repro.outputDir is set by the Gradle test task")).apply { mkdirs() }
        File(dir, "$name.txt").writeText(text + "\n")
    }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
        val STRESS_SECONDS = System.getProperty("repro.stressSeconds")?.toLong() ?: 10L
        val STRESS_THREADS = System.getProperty("repro.stressThreads")?.toInt() ?: 8
        val DAEMON_SECONDS = System.getProperty("repro.daemonSeconds")?.toLong() ?: 10L

        fun ids(languages: Collection<Language>): String = languages.joinToString(prefix = "[", postfix = "]") { it.id }
    }
}

/** Velocity: `VtlFileViewProvider`, with VTL as the base root and HTML as the template data root. Bundled in 2026.1.5, not in 2026.3.0.1. */
class VelocityInjectionRaceTest : BundledTemplateInjectionRaceTest("VTL", "#if(${'$'}name)<b>Hello, ${'$'}name</b>#end")

/** Markdown: `DefaultMarkdownFileViewProvider`, with Markdown as the base root and HTML as the template data root. */
class MarkdownInjectionRaceTest : BundledTemplateInjectionRaceTest("Markdown", "# Hello <b>name</b>")
