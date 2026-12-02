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
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.impl.source.tree.injected.InjectedLanguageManagerImpl
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlTag
import com.intellij.psi.xml.XmlText
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Injects a five-root template language into the text of an XML `<host>` tag, and checks that every injected file a
 * thread gets back has a root for every language of its view provider.
 *
 * `InjectionRegistrarImpl.createAndRegisterInjected` takes `ourInjectionPsiLock` once per root. The base root's block
 * publishes the injected document on the host; each later block attaches one more root to the view provider. A thread
 * that injects the same host between those blocks merges into the published file and returns it before it has its
 * other roots.
 */
class InjectedRootsRaceTest : BasePlatformTestCase() {

    private class TemplateInjector : MultiHostInjector {
        @Volatile
        var base: Language = Repro0

        /** Injections into the host since the last [resetCounts], and the most that ran at once. */
        val injections = AtomicInteger()
        val mostAtOnce = AtomicInteger()
        private val inFlight = AtomicInteger()

        /** The daemon pass each injection ran in, across all passes. */
        val passes: MutableMap<String, Int> = ConcurrentHashMap()

        fun resetCounts() {
            injections.set(0)
            mostAtOnce.set(0)
        }

        override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
            val host = context as? XmlText ?: return
            if ((host.parent as? XmlTag)?.name != HOST_TAG) return
            val length = host.textLength
            if (length == 0) return
            injections.incrementAndGet()
            val pass = StackWalker.getInstance().walk { frames ->
                frames.map { it.className.substringAfterLast('.') }.filter { it.endsWith("Pass") }.findFirst().orElse("no pass")
            }
            passes.merge(pass, 1, Int::plus)
            mostAtOnce.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try {
                registrar.startInjecting(base)
                    .addPlace(null, null, host as PsiLanguageInjectionHost, TextRange(0, length))
                    .doneInjecting()
            } finally {
                inFlight.decrementAndGet()
            }
        }

        override fun elementsToInjectIn(): List<Class<out PsiElement>> = listOf(XmlText::class.java)
    }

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

    private val injector = TemplateInjector()
    private var pad = 0

    /** The platform's order of the injected view provider's roots in this JVM, which is also `parseFile`'s loop order. */
    private lateinit var order: List<Language>

    override fun setUp() {
        super.setUp()
        InjectedLanguageManager.getInstance(project).registerMultiHostInjector(injector, testRootDisposable)
        for (language in ReproLanguages.ALL) {
            LanguageAnnotators.INSTANCE.addExplicitExtension(language, RootAnnotator(), testRootDisposable)
        }
        myFixture.configureByText("host.xml", "<root><$HOST_TAG>template text</$HOST_TAG><pad>0</pad></root>")
        order = injectedFiles(host()).single().viewProvider.languages.toList()
        assertEquals("roots", ReproLanguages.ALL, order.toSet())
    }

    override fun tearDown() {
        try {
            ViewProviderProbe.onGetViewProvider = null
        } finally {
            super.tearDown()
        }
    }

    // ---- deterministic: pause one registrar between its lock blocks ----

    fun testThreadInjectingDuringTheGapGetsAFileWithoutItsOtherRoots() {
        val run = pauseFirstRegistrarAtSecondRoot(base = order.first()) { secondThreadInjects() }
        val b = run.during.single()
        report("gap-enumerate-base-first", run.describe() + listOf("thread B got ${b.file} ${describe(b)}; the file thread A returns: ${b.file in run.firstThreadGot.map { it.file }}"))
        assertTrue(
            "a thread that injects the host while another thread's registrar is between its lock blocks should get an " +
                "injected file with a root for every language, but it got ${b.file}, ${describe(b)}; " +
                "root order ${ids(order)}, base ${order.first().id}",
            b.missing.isEmpty()
        )
    }

    fun testThreadInjectingAtTheSamePointGetsEveryRootWhenTheBaseRootIsLast() {
        val run = pauseFirstRegistrarAtSecondRoot(base = order.last()) { secondThreadInjects() }
        val b = run.during.single()
        report("gap-enumerate-base-last", run.describe() + listOf("thread B got ${b.file} ${describe(b)}; the file thread A returns: ${b.file in run.firstThreadGot.map { it.file }}"))
        assertEmpty("roots missing from ${b.file}", b.missing)
    }

    fun testHighlightingPassDuringTheGapRunsNoAnnotatorOnTheMissingRoots() {
        myFixture.doHighlighting()
        val run = pauseFirstRegistrarAtSecondRoot(base = order.first()) { highlightOnce() }
        val notAnnotated = order - run.during
        report("gap-daemon-base-first", run.describe() + listOf("annotator ran on ${ids(run.during)}, not on ${ids(notAnnotated)}"))
        assertTrue(
            "a highlighting pass that runs while another thread's registrar is between its lock blocks should run the " +
                "annotator on every root, but it did not run on ${ids(notAnnotated)}; root order ${ids(order)}, " +
                "base ${order.first().id}",
            notAnnotated.isEmpty()
        )
    }

    fun testHighlightingPassAtTheSamePointAnnotatesEveryRootWhenTheBaseRootIsLast() {
        myFixture.doHighlighting()
        val run = pauseFirstRegistrarAtSecondRoot(base = order.last()) { highlightOnce() }
        val notAnnotated = order - run.during
        report("gap-daemon-base-last", run.describe() + listOf("annotator ran on ${ids(run.during)}, not on ${ids(notAnnotated)}"))
        assertEmpty("roots the annotator did not run on", notAnnotated)
    }

    // ---- stress: many threads inject the same freshly invalidated host ----

    fun testStressBaseFirst() = stress("stress-base-first", base = order.first(), serialise = false)

    fun testStressBaseFirstSerialised() = stress("stress-base-first-serialised", base = order.first(), serialise = true)

    fun testStressBaseLast() = stress("stress-base-last", base = order.last(), serialise = false)

    fun testDaemonStressBaseFirst() = daemonStress("daemon-stress-base-first", base = order.first())

    fun testDaemonStressBaseLast() = daemonStress("daemon-stress-base-last", base = order.last())

    // ---- what the editor shows: run by the highlightImpact task, not by test ----

    fun testHighlightImpactBaseFirst() = highlightImpact("impact-base-first", base = order.first())

    fun testHighlightImpactBaseLast() = highlightImpact("impact-base-last", base = order.last())

    fun testHighlightImpactOfTheGap() = gapImpact("impact-gap-base-first", base = order.first())

    fun testHighlightImpactOfTheGapBaseLast() = gapImpact("impact-gap-base-last", base = order.last())

    private fun highlightImpact(name: String, base: Language) {
        injector.base = base
        val view = EditorView(myFixture, order).apply { install(testRootDisposable) }
        val counts = view.stress(IMPACT_SECONDS, ::nextRound, { RootAnnotator.seen.clear() }, { RootAnnotator.seen.toSet() })
        report(name, listOf("base ${base.id}, $IMPACT_SECONDS s") + counts.lines())
        assertEquals("highlighting passes that left a root out of the editor's warnings, of ${counts.passes}", 0, counts.failing)
    }

    /** The highlighting gap test, then what the editor shows after its pass, and whether anything but an edit restores it. */
    private fun gapImpact(name: String, base: Language) {
        val view = EditorView(myFixture, order).apply { install(testRootDisposable) }
        injector.base = base
        myFixture.doHighlighting()
        val before = view.snapshot()
        val run = pauseFirstRegistrarAtSecondRoot(base) { highlightOnce() }
        val after = view.snapshot()
        view.waitWithoutEdit()
        val afterWait = view.snapshot()
        RootAnnotator.seen.clear()
        myFixture.doHighlighting()
        val rerunAnnotated = RootAnnotator.seen.toSet()
        val afterRerun = view.snapshot()
        nextRound()
        myFixture.doHighlighting()
        val afterEdit = view.snapshot()
        DaemonCodeAnalyzer.getInstance(project).restart(myFixture.file, "repro")
        view.waitWithoutEdit()
        val afterRestartAndWait = view.snapshot()
        report(
            name,
            run.describe() + listOf(
                "before the pause: ${view.describe(before)}",
                "the pass during the pause ran the annotator on ${ids(run.during)}; after it: ${view.describe(after)}",
                "after a ${EditorView.WAIT_MS} ms wait with no edit: ${view.describe(afterWait)}",
                "doHighlighting() with no edit or restart ran the annotator on ${ids(rerunAnnotated)}; after it: ${view.describe(afterRerun)}",
                "after an edit outside the host and doHighlighting() with no restart: ${view.describe(afterEdit)}",
                "after a restart and a ${EditorView.WAIT_MS} ms wait: ${view.describe(afterRestartAndWait)}",
            )
        )
        assertEquals("roots with an annotator warning after a pass during the gap; root order ${ids(order)}, base ${base.id}", order, after.annotated)
    }

    private fun daemonStress(name: String, base: Language) {
        injector.base = base
        myFixture.doHighlighting()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DAEMON_SECONDS)
        var passes = 0
        var failing = 0
        var first: Int? = null
        val missingSets = sortedMapOf<String, Int>()
        val injectionsPerPass = sortedMapOf<Int, Int>()
        var overlapping = 0
        var notReinjected = 0
        var previous: PsiFile? = null
        while (System.nanoTime() < deadline) {
            nextRound()
            passes++
            injector.resetCounts()
            val seen = highlightOnce()
            injectionsPerPass.merge(injector.injections.get(), 1, Int::plus)
            if (injector.mostAtOnce.get() > 1) overlapping++
            val notAnnotated = order - seen
            if (notAnnotated.isNotEmpty()) {
                failing++
                if (first == null) first = passes
                missingSets.merge(ids(notAnnotated), 1, Int::plus)
            }
            val current = injectedFiles(host()).single()
            if (current === previous) notReinjected++
            previous = current
        }
        report(
            name,
            listOf(
                "base ${base.id}, $DAEMON_SECONDS s",
                "passes $passes, passes with a root not annotated $failing, first at pass ${first ?: "-"}",
                "roots not annotated: $missingSets",
                "injections of the host per pass (count: passes): $injectionsPerPass",
                "passes in which two injections of the host overlapped: $overlapping",
                "the pass each injection ran in (pass: injections): ${injector.passes.toSortedMap()}",
                "passes that kept the previous pass's injected file: $notReinjected",
            )
        )
        assertEquals("passes that kept the previous pass's injected file, so did not re-inject", 0, notReinjected)
        assertEquals("highlighting passes in which the annotator missed a root, of $passes", 0, failing)
    }

    // ---- machinery ----

    private class GapRun<T>(
        val base: Language,
        val pausedAt: Language,
        val lockHeldAtPause: Boolean,
        val publishedAtPause: List<String>,
        val during: T,
        val firstThreadGot: List<Observed>,
    )

    private fun GapRun<*>.describe(): List<String> = listOf(
        "base ${base.id}; thread A paused where the registrar asks the ${pausedAt.id} root for its view provider; " +
            "holds ourInjectionPsiLock there: $lockHeldAtPause",
        "a lock-free reader of the host's injected documents, during the pause: " +
            publishedAtPause.ifEmpty { listOf("nothing published") }.joinToString("; "),
        "thread A, after the pause, got " + firstThreadGot.joinToString { "${it.file} ${describe(it)}" },
    )

    /**
     * Starts thread A injecting the host with [base] as the base language, pauses it where `createAndRegisterInjected`
     * asks the second root of its loop for its view provider, outside `ourInjectionPsiLock`, runs [during] on this thread,
     * then lets A finish.
     */
    private fun <T> pauseFirstRegistrarAtSecondRoot(base: Language, during: () -> T): GapRun<T> {
        injector.base = base
        nextRound()
        val host = host()
        val pauseAt = order[1]
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threadA = AtomicReference<Thread>()
        val lockHeld = AtomicReference<Boolean>()
        ViewProviderProbe.onGetViewProvider = { file, caller ->
            if (caller?.className == REGISTRAR && caller.methodName == "createAndRegisterInjected" &&
                Thread.currentThread() === threadA.get() && reached.count > 0 && file.language === pauseAt
            ) {
                lockHeld.set(Thread.holdsLock(injectionPsiLock()))
                reached.countDown()
                release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }
        try {
            val a: Future<List<Observed>> = ApplicationManager.getApplication().executeOnPooledThread(Callable {
                threadA.set(Thread.currentThread())
                ReadAction.computeBlocking<List<Observed>, RuntimeException> { observe(host) }
            })
            assertTrue("thread A reached the ${pauseAt.id} root", reached.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val published = lockFreeView()
            val result = during()
            release.countDown()
            val firstThreadGot = a.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            return GapRun(base, pauseAt, lockHeld.get(), published, result, firstThreadGot)
        } finally {
            release.countDown()
            ViewProviderProbe.onGetViewProvider = null
        }
    }

    private fun secondThreadInjects(): List<Observed> =
        ApplicationManager.getApplication().executeOnPooledThread(Callable {
            ReadAction.computeBlocking<List<Observed>, RuntimeException> { observe(host()) }
        }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun highlightOnce(): Set<Language> {
        RootAnnotator.seen.clear()
        DaemonCodeAnalyzer.getInstance(project).restart(myFixture.file, "repro")
        myFixture.doHighlighting()
        return RootAnnotator.seen.toSet()
    }

    /** What a reader that takes no lock sees: the host's injected documents and the roots of each one's file. */
    private fun lockFreeView(): List<String> {
        val hostFile = myFixture.file
        val documentManager = PsiDocumentManager.getInstance(project)
        return InjectedLanguageManager.getInstance(project).getCachedInjectedDocumentsInRange(hostFile, hostFile.textRange).map { window ->
            val file = documentManager.getCachedPsiFile(window)
            if (file == null) "a document with no file" else "$file ${describe(Observed(file, missingRoots(file)))}"
        }
    }

    private fun stress(name: String, base: Language, serialise: Boolean) {
        injector.base = base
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
        var overlapping = 0
        while (System.nanoTime() < deadline) {
            nextRound()
            rounds++
            injector.resetCounts()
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
            if (injector.mostAtOnce.get() > 1) overlapping++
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
        report(
            name,
            listOf(
                "base ${base.id}, $threads threads, serialised: $serialise, $STRESS_SECONDS s",
                "rounds $rounds, rounds with a file missing a root $failingRounds, first at round ${firstFailingRound ?: "-"}",
                "rounds in which two injections of the host overlapped: $overlapping",
                "files returned $observations, of which missing a root $missingObservations",
                "roots missing: $missingSets",
                "rounds that returned a file from the round before: $staleRounds",
                "rounds whose cached file still missed a root after every thread returned: $incompleteAfterRound",
            ) + listOfNotNull(example?.let { "first failing $it" })
        )
        assertEquals("rounds that returned the previous round's file, so did not re-inject", 0, staleRounds)
        assertEquals("rounds of $rounds in which a thread got an injected file missing a root", 0, failingRounds)
    }

    /** Injects the host and checks the files right after the call returns. */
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

    private fun host(): XmlText =
        PsiTreeUtil.collectElementsOfType(myFixture.file, XmlText::class.java).single { (it.parent as? XmlTag)?.name == HOST_TAG }

    /**
     * Edits the host file outside the host, so the cached injection is out of date, and drops the host's injected
     * documents, so the next injection finds no earlier document to merge into, as on a host's first injection.
     */
    private fun nextRound() {
        val document = myFixture.editor.document
        WriteCommandAction.runWriteCommandAction(project) {
            val text = document.charsSequence
            val start = text.indexOf("<pad>") + "<pad>".length
            document.replaceString(start, text.indexOf("</pad>"), (++pad).toString())
            PsiDocumentManager.getInstance(project).commitDocument(document)
        }
        InjectedLanguageManager.getInstance(project).dropFileCaches(myFixture.file)
    }

    private fun report(name: String, lines: List<String>) {
        val header = listOf(
            "${javaClass.simpleName}.${getName()} at ${LocalDateTime.now()}",
            "${ApplicationInfo.getInstance().build}, ${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")}, " +
                "${Runtime.getRuntime().availableProcessors()} CPUs",
            "root order ${ids(order)}",
        )
        val text = (header + lines).joinToString("\n")
        println(text.prependIndent("REPRO "))
        val dir = File(System.getProperty("repro.outputDir") ?: error("repro.outputDir is set by the Gradle test task")).apply { mkdirs() }
        File(dir, "$name.txt").writeText(text + "\n")
    }

    private companion object {
        const val HOST_TAG = "host"
        const val REGISTRAR = "com.intellij.psi.impl.source.tree.injected.InjectionRegistrarImpl"
        const val TIMEOUT_SECONDS = 60L
        val STRESS_SECONDS = System.getProperty("repro.stressSeconds")?.toLong() ?: 10L
        val STRESS_THREADS = System.getProperty("repro.stressThreads")?.toInt() ?: 8
        val DAEMON_SECONDS = System.getProperty("repro.daemonSeconds")?.toLong() ?: 10L
        val IMPACT_SECONDS = System.getProperty("repro.impactSeconds")?.toLong() ?: 60L

        fun ids(languages: Collection<Language>): String = languages.joinToString(prefix = "[", postfix = "]") { it.id }

        fun injectionPsiLock(): Any =
            InjectedLanguageManagerImpl::class.java.getDeclaredField("ourInjectionPsiLock").apply { isAccessible = true }.get(null)
    }
}
