package com.github.sh41.injectedrootsracerepro

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.lang.Language
import com.intellij.lang.LanguageAnnotators
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.impl.source.tree.injected.InjectedLanguageManagerImpl
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.LightPlatformCodeInsightFixture4TestCase
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How long the bundled Markdown injection leaves its published file without the HTML root, and how often the daemon's
 * injections of the host meet that. Run by the gapProbe task, over literals of `-Prepro.probeSizes=` inline HTML tags.
 * The gap exists only in a JVM whose loop order puts Markdown first; in the others it reports the gap and stops.
 */
class MarkdownGapProbeTest : LightPlatformCodeInsightFixture4TestCase() {

    class ProbeAnnotator : Annotator {
        override fun annotate(element: PsiElement, holder: AnnotationHolder) {
            if (element.firstChild != null) return
            if (!InjectedLanguageManager.getInstance(element.project).isInjectedFragment(element.containingFile)) return
            seen += element.language
        }

        companion object {
            val seen: MutableSet<Language> = ConcurrentHashMap.newKeySet()
        }
    }

    /** Registered alongside IntelliLang's injector, it injects nothing; it records each call for the host and its thread. */
    private class CallRecorder : MultiHostInjector {
        class Call(val thread: Long, val nanos: Long, val pass: String)

        val calls = ConcurrentLinkedQueue<Call>()

        override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
            val literal = context as? PsiLiteralExpression ?: return
            if (!literal.text.startsWith("\"# Hel")) return
            val pass = StackWalker.getInstance().walk { frames ->
                frames.map { it.className.substringAfterLast('.') }.filter { it.endsWith("Pass") || it.endsWith("PassKt") }.findFirst().orElse("no pass")
            }
            calls += Call(Thread.currentThread().threadId(), System.nanoTime(), pass)
        }

        override fun elementsToInjectIn(): List<Class<out PsiElement>> = listOf(PsiLiteralExpression::class.java)
    }

    private val markdown get() = Language.findLanguageByID("Markdown")!!
    private lateinit var order: List<Language>
    private var pad = 0
    private val lines = mutableListOf<String>()

    @Test
    fun testProbe() {
        val sizes = (System.getProperty("repro.probeSizes") ?: "1,10,100,1000").split(',').map { it.trim().toInt() }
        val seconds = System.getProperty("repro.probeSeconds")?.toLong() ?: 10L
        val recorder = CallRecorder()
        InjectedLanguageManager.getInstance(project).registerMultiHostInjector(recorder, testRootDisposable)
        for (n in sizes) {
            val template = "# Hello " + (1..n).joinToString(" ") { "<b>name$it</b>" }
            configure(template)
            if (n == sizes.first()) {
                for (language in order) LanguageAnnotators.INSTANCE.addExplicitExtension(language, ProbeAnnotator(), testRootDisposable)
                lines += "root order ${order.map { it.id }}, base Markdown ${if (order.first() == markdown) "first" else "last"}"
            }
            lines += "== n=$n tags, literal ${template.length} chars, html root ${htmlLength()} chars"
            gap(lockedReader = false, seconds = 3)
            gap(lockedReader = true, seconds = 3)
            if (order.first() != markdown) break
            daemon(recorder, seconds)
        }
        report()
    }

    private fun configure(template: String) {
        myFixture.configureByText(
            "Host.java",
            "class Host {\n    int pad = 0;\n    void render() {\n        // language=Markdown\n        String template = \"$template\";\n    }\n}\n"
        )
        pad = 0
        val injected = injectedFiles(host()).single()
        order = injected.viewProvider.languages.toList()
    }

    private fun htmlLength(): Int {
        val injected = injectedFiles(host()).single()
        val html = order.first { it != markdown }
        return injected.viewProvider.getPsi(html)?.textLength ?: -1
    }

    /**
     * One thread injects the freshly invalidated host while another polls the host's published injected documents:
     * without the lock, as `InjectedGeneralHighlightingPass` reads them, or holding `ourInjectionPsiLock`, as a second
     * registrar's merge does.
     */
    private fun gap(lockedReader: Boolean, seconds: Long) {
        val lock = InjectedLanguageManagerImpl::class.java.getDeclaredField("ourInjectionPsiLock").apply { isAccessible = true }.get(null)
        val html = order.first { it != markdown }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        var rounds = 0
        var roundsPartial = 0
        val injectNanos = mutableListOf<Long>()
        val partialSpans = mutableListOf<Long>()
        val publishOffsets = mutableListOf<Long>()
        var polls = 0L
        var pollNanos = 0L
        while (System.nanoTime() < deadline) {
            nextRound()
            rounds++
            val host = host()
            val hostFile = myFixture.file
            val range = hostFile.textRange
            val documentManager = PsiDocumentManager.getInstance(project)
            val manager = InjectedLanguageManager.getInstance(project)
            val done = AtomicBoolean()
            val started = AtomicBoolean()
            var t0 = 0L
            val reader = ApplicationManager.getApplication().executeOnPooledThread(Callable {
                ReadAction.computeBlocking<LongArray, RuntimeException> {
                    var firstPartial = 0L
                    var lastPartial = 0L
                    var n = 0L
                    val s = System.nanoTime()
                    while (!started.get()) Thread.onSpinWait()
                    while (!done.get()) {
                        n++
                        val check = {
                            for (window in manager.getCachedInjectedDocumentsInRange(hostFile, range)) {
                                val file = documentManager.getCachedPsiFile(window) ?: continue
                                if (file.viewProvider.getPsi(html) == null) {
                                    val now = System.nanoTime()
                                    if (firstPartial == 0L) firstPartial = now
                                    lastPartial = now
                                }
                            }
                        }
                        if (lockedReader) synchronized(lock) { check() } else check()
                    }
                    longArrayOf(firstPartial, lastPartial, n, System.nanoTime() - s)
                }
            })
            val injector = ApplicationManager.getApplication().executeOnPooledThread(Callable {
                ReadAction.computeBlocking<Long, RuntimeException> {
                    started.set(true)
                    t0 = System.nanoTime()
                    injectedFiles(host)
                    val t = System.nanoTime() - t0
                    done.set(true)
                    t
                }
            })
            injectNanos += injector.get(60, TimeUnit.SECONDS)
            val r = reader.get(60, TimeUnit.SECONDS)
            polls += r[2]
            pollNanos += r[3]
            if (r[0] != 0L) {
                roundsPartial++
                partialSpans += r[1] - r[0]
                publishOffsets += r[0] - t0
            }
        }
        lines += "  gap, ${if (lockedReader) "reader holding ourInjectionPsiLock" else "lock-free reader"}: rounds $rounds, " +
            "rounds where the reader saw the published file without its HTML root $roundsPartial; " +
            "injection ${stats(injectNanos)}; partial seen for ${stats(partialSpans)}, first seen ${stats(publishOffsets)} after the injection began; " +
            "poll every ${if (polls == 0L) "-" else "${pollNanos / polls} ns"}"
    }

    private fun daemon(recorder: CallRecorder, seconds: Long) {
        myFixture.doHighlighting()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        var passes = 0
        var failing = 0
        var twoThreads = 0
        val spreads = mutableListOf<Long>()
        val passNames = sortedMapOf<String, Int>()
        val callsPerPass = sortedMapOf<Int, Int>()
        while (System.nanoTime() < deadline) {
            nextRound()
            passes++
            ProbeAnnotator.seen.clear()
            recorder.calls.clear()
            DaemonCodeAnalyzer.getInstance(project).restart(myFixture.file, "probe")
            myFixture.doHighlighting()
            if ((order - ProbeAnnotator.seen).isNotEmpty()) failing++
            val calls = recorder.calls.toList()
            callsPerPass.merge(calls.size, 1, Int::plus)
            for (c in calls) passNames.merge(c.pass, 1, Int::plus)
            val firstByThread = calls.groupBy { it.thread }.values.map { cs -> cs.minOf { it.nanos } }.sorted()
            if (firstByThread.size > 1) {
                twoThreads++
                spreads += firstByThread[1] - firstByThread[0]
            }
        }
        lines += "  daemon, $seconds s: passes $passes, passes with a root not annotated $failing; " +
            "passes whose host was injected on two threads or more $twoThreads, first two threads apart by ${stats(spreads)}; " +
            "injector calls per pass $callsPerPass; calls by pass $passNames"
    }

    private fun stats(values: List<Long>): String {
        if (values.isEmpty()) return "-"
        val s = values.sorted()
        fun us(v: Long) = "%.1f".format(v / 1000.0)
        return "median ${us(s[s.size / 2])} us, p10 ${us(s[s.size / 10])}, p90 ${us(s[s.size * 9 / 10])}, max ${us(s.last())} (${s.size})"
    }

    private fun injectedFiles(host: PsiElement): List<PsiFile> {
        val files = mutableListOf<PsiFile>()
        InjectedLanguageManager.getInstance(project).enumerate(host) { file, _ -> files += file }
        return files
    }

    private fun host(): PsiLanguageInjectionHost =
        PsiTreeUtil.collectElementsOfType(myFixture.file, PsiLanguageInjectionHost::class.java).single { it.text.startsWith("\"# Hel") }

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

    private fun report() {
        val text = (listOf(
            "${javaClass.simpleName} at ${LocalDateTime.now()}",
            "${ApplicationInfo.getInstance().build}, ${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")}",
        ) + lines).joinToString("\n")
        println(text.prependIndent("REPRO "))
        val dir = File(System.getProperty("repro.outputDir")!!).apply { mkdirs() }
        File(dir, "gap-probe.txt").writeText(text + "\n")
    }
}
