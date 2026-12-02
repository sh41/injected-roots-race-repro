package com.github.sh41.injectedrootsracerepro

import com.intellij.codeHighlighting.Pass
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.daemon.impl.EditorTracker
import com.intellij.codeInsight.daemon.impl.FileStatusMap
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.Language
import com.intellij.lang.LanguageAnnotators
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ReadAction
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.CodeInsightTestFixture
import java.util.concurrent.TimeUnit

private fun isInjectedLeaf(element: PsiElement): Boolean =
    element.firstChild == null && InjectedLanguageManager.getInstance(element.project).isInjectedFragment(element.containingFile)

fun annotatorWarning(language: Language) = "repro annotator: ${language.id} root"

fun inspectionWarning(language: Language) = "repro inspection: ${language.id} root"

/** A warning on each injected leaf, so a pass that runs no annotator on a root shows in the editor's markup. */
class WarningAnnotator : Annotator {
    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (!isInjectedLeaf(element)) return
        holder.newAnnotation(HighlightSeverity.WARNING, annotatorWarning(element.language)).range(element).create()
    }
}

/** The same warning from a local inspection, which the daemon runs in its own pass. */
class RootInspection : LocalInspectionTool() {
    override fun getShortName() = "ReproRootInspection"
    override fun getDisplayName() = "Repro root"
    override fun getGroupDisplayName() = "Repro"
    override fun isEnabledByDefault() = true

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (isInjectedLeaf(element)) holder.registerProblem(element, inspectionWarning(element.language))
        }
    }
}

/**
 * What the editor shows after a highlighting pass, and whether the daemon counts the host file as done: the roots whose
 * annotator and inspection warnings are in the document's markup, `isAllAnalysisFinished`, and whether the injected
 * and inspection passes still have a dirty range, which is what decides whether their next run does anything.
 */
class EditorView(private val fixture: CodeInsightTestFixture, private val roots: List<Language>) {

    class Snapshot(
        val annotated: List<Language>,
        val inspected: List<Language>,
        val allAnalysisFinished: Boolean,
        val injectedPassClean: Boolean,
        val inspectionPassClean: Boolean,
    ) {
        val clean get() = allAnalysisFinished && injectedPassClean && inspectionPassClean
    }

    fun install(disposable: Disposable) {
        for (language in roots) LanguageAnnotators.INSTANCE.addExplicitExtension(language, WarningAnnotator(), disposable)
        fixture.enableInspections(RootInspection())
    }

    fun snapshot(): Snapshot {
        val document = fixture.editor.document
        val file = fixture.file
        val shown = ReadAction.computeBlocking<Set<String?>, RuntimeException> {
            DaemonCodeAnalyzerImpl.getHighlights(document, HighlightSeverity.WARNING, fixture.project).mapTo(HashSet()) { it.description }
        }
        return Snapshot(
            annotated = roots.filter { annotatorWarning(it) in shown },
            inspected = roots.filter { inspectionWarning(it) in shown },
            allAnalysisFinished = daemon().isAllAnalysisFinished(file),
            injectedPassClean = FileStatusMap.getDirtyTextRange(document, file, Pass.INJECTED_GENERAL) == null,
            inspectionPassClean = FileStatusMap.getDirtyTextRange(document, file, Pass.LOCAL_INSPECTIONS) == null,
        )
    }

    /**
     * Pumps the EDT for [WAIT_MS] with the daemon's own update by timer on, as in the IDE, so a daemon that still had
     * work would run it. The test framework turns that timer off for each test, and in 2026.1 the timer's update
     * highlights only the editor tracker's active editors, which a light fixture leaves empty.
     */
    fun waitWithoutEdit() {
        val daemon = daemon()
        val tracker = EditorTracker.getInstance(fixture.project)
        tracker.setActiveEditorsInTests(listOf(fixture.editor))
        daemon.setUpdateByTimerEnabled(true)
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
            while (System.nanoTime() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(50)
            }
        } finally {
            daemon.setUpdateByTimerEnabled(false)
            tracker.setActiveEditorsInTests(emptyList())
        }
    }

    fun daemon() = DaemonCodeAnalyzer.getInstance(fixture.project) as DaemonCodeAnalyzerImpl

    fun describe(s: Snapshot): String =
        "annotator warnings on ${ids(s.annotated)}, inspection warnings on ${ids(s.inspected)}; " +
            "isAllAnalysisFinished ${s.allAnalysisFinished}, injected pass dirty ${!s.injectedPassClean}, " +
            "inspection pass dirty ${!s.inspectionPassClean}"

    /**
     * Edits and highlights pass after pass, as the daemon stress tests do. After a pass that ran no annotator on a root,
     * or left a root's warning out of the markup, checks what the editor shows and what brings it back: a wait with no
     * edit, then a `doHighlighting()` with no edit or restart, then, on alternate failing passes, an edit outside the host
     * with no restart, or a restart and a wait, which shows that the wait lets the daemon re-highlight a dirty file.
     */
    fun stress(seconds: Long, edit: () -> Unit, clearAnnotated: () -> Unit, annotated: () -> Set<Language>): Counts {
        val c = Counts()
        fixture.doHighlighting()
        var previousComplete = snapshot().let { it.annotated == roots && it.inspected == roots }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < deadline) {
            edit()
            c.passes++
            clearAnnotated()
            DaemonCodeAnalyzer.getInstance(fixture.project).restart(fixture.file, "repro")
            fixture.doHighlighting()
            val missed = roots - annotated()
            val s = snapshot()
            val noWarning = roots - s.annotated.toSet()
            val noInspection = roots - s.inspected.toSet()
            if (missed.isEmpty() && noWarning.isEmpty() && noInspection.isEmpty()) {
                if (s.clean) c.cleanAfterCompletePass++
                previousComplete = true
                continue
            }
            c.failing++
            c.missingSets.merge("annotator ${ids(missed)}, warning ${ids(noWarning)}, inspection ${ids(noInspection)}", 1, Int::plus)
            if (missed.isNotEmpty()) {
                c.annotatorMissed++
                if (!previousComplete) c.previousIncomplete++
                when {
                    noWarning.containsAll(missed) -> c.warningGone++
                    noWarning.none { it in missed } -> c.warningKept++
                    else -> c.warningPartly++
                }
            } else if (noWarning.isNotEmpty()) {
                c.warningMissingThoughAnnotated++
            }
            if (noInspection.isNotEmpty()) {
                c.inspectionMissed++
                if (missed.isNotEmpty()) c.inspectionAndAnnotatorMissed++
            }
            if (s.allAnalysisFinished) c.finishedAfterFailing++
            if (s.injectedPassClean) c.injectedCleanAfterFailing++
            if (s.inspectionPassClean) c.inspectionCleanAfterFailing++
            if (c.example == null) c.example = describe(s)

            clearAnnotated()
            waitWithoutEdit()
            if (annotated().isNotEmpty()) c.annotatorRanInWait++
            if (complete(snapshot())) c.backAfterWait++

            clearAnnotated()
            fixture.doHighlighting()
            if (annotated().isNotEmpty()) c.annotatorRanAgain++
            if (complete(snapshot())) c.backAfterRerun++

            if (c.failing % 2 == 1) {
                c.triedEdit++
                edit()
                fixture.doHighlighting()
                snapshot().let {
                    if (it.annotated == roots) c.annotatorBackAfterEdit++
                    if (it.inspected == roots) c.inspectionBackAfterEdit++
                }
            } else {
                c.triedRestart++
                clearAnnotated()
                DaemonCodeAnalyzer.getInstance(fixture.project).restart(fixture.file, "repro")
                waitWithoutEdit()
                if (annotated().isNotEmpty()) c.annotatorRanInRestartWait++
                if (complete(snapshot())) c.backAfterRestartAndWait++
            }
            if (!complete(snapshot())) {
                DaemonCodeAnalyzer.getInstance(fixture.project).restart(fixture.file, "repro")
                fixture.doHighlighting()
            }
            previousComplete = complete(snapshot())
        }
        return c
    }

    private fun complete(s: Snapshot) = s.annotated == roots && s.inspected == roots

    class Counts {
        var passes = 0
        var failing = 0
        var cleanAfterCompletePass = 0
        var annotatorMissed = 0
        var previousIncomplete = 0
        var warningGone = 0
        var warningKept = 0
        var warningPartly = 0
        var warningMissingThoughAnnotated = 0
        var inspectionMissed = 0
        var inspectionAndAnnotatorMissed = 0
        var finishedAfterFailing = 0
        var injectedCleanAfterFailing = 0
        var inspectionCleanAfterFailing = 0
        var backAfterWait = 0
        var annotatorRanInWait = 0
        var triedEdit = 0
        var triedRestart = 0
        var annotatorRanInRestartWait = 0
        var annotatorRanAgain = 0
        var backAfterRerun = 0
        var annotatorBackAfterEdit = 0
        var inspectionBackAfterEdit = 0
        var backAfterRestartAndWait = 0
        val missingSets = sortedMapOf<String, Int>()
        var example: String? = null

        fun lines(): List<String> = listOf(
            "passes $passes, passes with a root missing from the annotator, the warnings or the inspection $failing",
            "  complete passes after which the daemon counted the file as done: $cleanAfterCompletePass of ${passes - failing}",
            "  what was missing (count: passes): $missingSets",
            "1. passes in which the annotator missed a root $annotatorMissed: its warning gone from the markup $warningGone, " +
                "still shown $warningKept, some gone $warningPartly; after a pass that was itself incomplete $previousIncomplete",
            "   passes in which every root was annotated but a warning is missing: $warningMissingThoughAnnotated",
            "2. after a failing pass: isAllAnalysisFinished $finishedAfterFailing, injected pass not dirty $injectedCleanAfterFailing, " +
                "inspection pass not dirty $inspectionCleanAfterFailing, of $failing",
            "   every warning back after a ${WAIT_MS} ms wait with no edit: $backAfterWait, in which the annotator ran at all: " +
                "$annotatorRanInWait; then after doHighlighting() with no edit or restart: $backAfterRerun, in which the annotator " +
                "ran at all: $annotatorRanAgain, of $failing",
            "   then, of $triedEdit, after an edit outside the host and a pass with no restart: every annotator warning back " +
                "$annotatorBackAfterEdit, every inspection warning back $inspectionBackAfterEdit; of $triedRestart, after a " +
                "restart and a ${WAIT_MS} ms wait: every warning back $backAfterRestartAndWait, the annotator ran $annotatorRanInRestartWait",
            "3. passes in which the inspection's warning is missing for a root $inspectionMissed, " +
                "of which the annotator also missed a root $inspectionAndAnnotatorMissed",
        ) + listOfNotNull(example?.let { "first failing pass: $it" })
    }

    companion object {
        const val WAIT_MS = 2000L

        fun ids(languages: Collection<Language>): String = languages.joinToString(prefix = "[", postfix = "]") { it.id }
    }
}
