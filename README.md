# A thread can get a multi-root injected file before its other roots are attached

Minimal reproduction for an IntelliJ Platform race. Built from the [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template). `main` builds against IntelliJ IDEA 2026.3.1 (`IU-263.8311.100`), the latest release; [On IntelliJ IDEA 2026.3](#on-intellij-idea-20263) gives its results, and [What the editor shows](#what-the-editor-shows) what a user sees when the race hits. The branch [`2026.1`](../../tree/2026.1) builds against 2026.1.5 (`IU-261.27258.48`). The sections from [Summary](#summary) on are the 2026.1.5 record, and their source links are to 2026.1.5.

## Reproduce

```shell
./gradlew bundledRace
```

This fails, and the failure is the bug. It runs [`MarkdownInjectionRaceTest`][test-bundled], which uses only bundled code ([detail](#with-bundled-code-only)), in 8 fresh test JVMs one after another, then prints one line per JVM and a total. From one run on 2026.3.1, which took 5 minutes on the machine [below](#results):

```
bundledRace: MarkdownInjectionRaceTest in 8 fresh JVMs
JVM 1: root order [Markdown, HTML], so the base root Markdown is first; stress: 287 of 1211 rounds missed a root; highlighting: 0 of 697 passes missed a root
JVM 2: root order [Markdown, HTML], so the base root Markdown is first; stress: 180 of 1274 rounds missed a root; highlighting: 0 of 769 passes missed a root
JVM 3: root order [Markdown, HTML], so the base root Markdown is first; stress: 238 of 1293 rounds missed a root; highlighting: 0 of 689 passes missed a root
JVM 4: root order [Markdown, HTML], so the base root Markdown is first; stress: 247 of 1229 rounds missed a root; highlighting: 0 of 782 passes missed a root
JVM 5: root order [Markdown, HTML], so the base root Markdown is first; stress: 264 of 1241 rounds missed a root; highlighting: 0 of 753 passes missed a root
JVM 6: root order [Markdown, HTML], so the base root Markdown is first; stress: 231 of 1198 rounds missed a root; highlighting: 0 of 728 passes missed a root
JVM 7: root order [HTML, Markdown], so the base root Markdown is last; stress: 0 of 1545 rounds missed a root; highlighting: 0 of 536 passes missed a root
JVM 8: root order [HTML, Markdown], so the base root Markdown is last; stress: 0 of 1570 rounds missed a root; highlighting: 0 of 572 passes missed a root
base root first in 6 of 8 JVMs; the race showed in 6 of those 6
```

and Gradle then fails with `the race showed in 6 of the 6 JVMs whose base root came first; reports in build/bundled-race`. Each JVM's reports are in `build/bundled-race/jvm-N/`, and its test results in `build/reports/tests/bundledRaceN/`. The task is never up to date, so it needs no `--rerun`.

Only a JVM whose loop order puts the base root, Markdown, first has the gap, and that order is the JVM's own `HashSet` order of the two languages ([cause](#cause), step 6), so a single JVM may not show it. The task fails if any base-first JVM shows the race. In two runs of the task on 2026.3.1, 4 and 6 of the 8 JVMs came out base-first; the stress test missed a root in each of those 10 and the highlighting test in none, and neither did in any of the 6 base-last JVMs. Three runs on 2026.3.0.1 gave 6, 8 and 6 base-first JVMs, with the same result. If no JVM comes out base-first, it fails with a message that says the run could not show the race either way and asks for a rerun. `-Prepro.jvms=` sets the number of JVMs.

`./gradlew test` runs [every test](#run) in one JVM:

- **Every run.** The five-root tests choose the base root themselves, so the JVM's order does not matter to them. The two gap tests pause one thread between the registrar's lock blocks, and fail in every run; their two controls pass in every run. `testStressBaseFirst` has failed in every run measured, and `testDaemonStressBaseFirst` in most.
- **Depending on the JVM's order.** The bundled-code tests cannot choose: the languages are the plugins'. In a JVM that has the base root last, their base-first tests are skipped by a JUnit assumption that names the order and points at `bundledRace`, and their base-last controls run; in a base-first JVM it is the other way round. So a run whose order is wrong for them reports them as skipped, never as passed.

## On IntelliJ IDEA 2026.3

Building against 2026.3 takes two changes: the bundled XML plugin (`bundledPlugin("com.intellij.xml")`), because 2026.3 moves the XML PSI there, and IntelliJ Platform Gradle Plugin 2.19.0. 2026.3 no longer bundles Velocity, so `main` drops `VelocityInjectionRaceTest`; the [bundled-code test](#with-bundled-code-only) runs on Markdown alone. The tests are otherwise unchanged, and so is the code they exercise: in 2026.3.1 the registrar's [per-root loop][loop-263], its [lock][sync-263] and the [merge into an existing window][merge-263] read as in 2026.1.5. 2026.3.1 changes `InjectionRegistrarImpl` from 2026.3.0.1 by one line, after these.

`bundledRace` on 2026.3.1 ran on OpenJDK 64-Bit Server VM 25.0.5.1+1-b635.102; its results are [above](#reproduce). On `263.8311.164-EAP-CANDIDATE`, the newest build in the IntelliJ snapshots repository (`snapshots()`, `useInstaller = false`), whose IDE reports itself as `IU-263.8311.164`, one run of `bundledRace` gave the same result: 4 of 8 JVMs came out base-first, the stress test missed a root in all 4 (194 to 398 rounds of about 1,200) and the highlighting test in none, and neither did in the 4 base-last JVMs. `LATEST-EAP-SNAPSHOT` resolves to 2026.3.1 itself, and the repository has no build of the next major version.

The whole suite was measured on 2026.3.0.1, with `./gradlew test --rerun` in 8 fresh JVMs on `IU-263.7307.353`, OpenJDK 64-Bit Server VM 25.0.4.1+1-b635.79, on the same machine as below, 10 s per stress test. Every run fails the two gap tests and `testStressBaseFirst`, 7 of 8 fail `testDaemonStressBaseFirst`, and the Markdown stress test fails in each JVM where Markdown comes first:

| | base root first: failing / total | base root last: failing / total |
|---|---|---|
| gap, thread B | 8 of 8 JVMs get a file with 1 of its 5 roots | 8 of 8 get every root |
| gap, `doHighlighting()` | 8 of 8 annotate 1 of the 5 roots | 8 of 8 annotate every root |
| 8 threads at once | 5,330 / 16,559 rounds (32.2%), in 8 of 8 JVMs, first in round 1 or 2 | 0 / 38,978 |
| the same, serialised | 0 / 30,139 | |
| `doHighlighting()` after each edit | 27 / 8,500 passes, in 7 of 8 JVMs | 0 / 7,525 |
| Markdown, JVMs | 3 | 5 |
| Markdown, 8 threads at once | 1,993 / 7,618 rounds (26.2%), in 3 of 3 JVMs | 0 / 12,001 |
| Markdown, the same, serialised | 0 / 5,955 | 0 / 9,924 |
| Markdown, `doHighlighting()` | 3 / 2,309 passes, in 2 of 3 JVMs | 0 / 3,672 |

No round returned the previous round's file, and after every round the cached file had every root. `idea.log` again holds nothing about injection; its warnings are from startup and the test environment. From one run:

- `a thread that injects the host while another thread's registrar is between its lock blocks should get an injected file with a root for every language, but it got ReproFile(Repro0)@7a7db37e, with no root for [Repro1, Repro2, Repro3, Repro4]; root order [Repro0, Repro1, Repro2, Repro3, Repro4], base Repro0`
- `rounds of 1876 in which a thread got an injected file missing a root expected:<0> but was:<628>`
- `highlighting passes in which the annotator missed a root, of 1142 expected:<0> but was:<7>`
- `rounds of 2572 in which a thread got an injected file missing a root; root order [Markdown, HTML], so the base root Markdown is first expected:<0> but was:<655>`

[loop-263]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L317-L339
[sync-263]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L319-L320
[merge-263]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L554-L567

## What the editor shows

```shell
./gradlew highlightImpact
```

This runs the four `testHighlightImpact*` tests on the five-root fixture, which `./gradlew test` leaves out. The bundled-code fixture's highlighting misses are too rare to measure this on: none in the 10 base-first JVMs of `bundledRace` on 2026.3.1, nor in the 20 on 2026.3.0.1. The annotator also adds a WARNING with a fixed message, `repro annotator: <root> root`, on one leaf of each root, and a `LocalInspectionTool` registered for every root's language does the same with `repro inspection: <root> root`. After each pass the test reads what the user sees, [`DaemonCodeAnalyzerImpl.getHighlights(document, HighlightSeverity.WARNING, project)`][getHighlights], and the daemon's own state: [`isAllAnalysisFinished(file)`][isAllAnalysisFinished] and [`FileStatusMap.getDirtyTextRange`][getDirtyTextRange] for the injected pass and the inspection pass. After a pass with a root missing it then waits 2 s with no edit, with the daemon's update timer on (tests turn it off), and runs `doHighlighting()` with no edit or restart. Then, on alternate failing passes, it either edits outside the host and highlights with no restart, or restarts the daemon and waits. `-Prepro.impactSeconds=` (default 60) sets the length of the two stress tests. Reports go to `build/impact/`, and the task fails on purpose, in the two base-first tests.

Measured in three runs on 2026.3.1, each of which took 141 s. With the base root first, of 1,498 passes, 43 left a root out of the annotator's or the inspection's warnings. With it last, 0 of 4,465 did.

1. **A missed root's warning vanishes.** In the 16 passes where the annotator missed a root, that root's warning was gone from the markup in all 16. It was never left stale. No pass that annotated every root lost a warning.
2. **It does not come back on its own.** After all 43 failing passes, `isAllAnalysisFinished` was true and neither pass had a dirty range, as after the 1,455 complete passes. The 2 s wait brought back no warning, and the annotator did not run during it. `doHighlighting()` with no edit brought back none and ran no annotator either. An edit outside the host brought back every annotator warning in 20 of 22 passes, and every inspection warning in 20 of 22. Restarting the daemon and waiting brought back everything in 21 of 21.
3. **Inspections lose their problem too.** The inspection's warning was missing for a root in 28 passes, in only one of which the annotator also missed a root. So a pass can lose a root's inspection problems and keep its annotations, and the reverse.

The gap tests make the same check deterministically: thread A is paused between the registrar's lock blocks while one pass runs. With the base root first, in each of the three runs, that pass annotated only the base root, and only the base root's annotator and inspection warnings were shown. `isAllAnalysisFinished` was true and neither pass was dirty, after the pass, after the wait and after a `doHighlighting()` with no edit, which ran no annotator. An edit outside the host brought every warning back, except one inspection warning in one run. A restart and a wait brought back everything, in every run. With the base root last, every warning was shown throughout.

**Why, from the platform's source** (2026.3.1). A pass that finishes applies its results to the editor and then marks itself up to date ([`PassExecutorService`][pes-apply]). `markUpToDateIfStillValid` ([`TextEditorHighlightingPass`][mark-up-to-date]) marks it if [`isValid()`][is-valid] holds, and that checks only that the PSI and document stamps are those the pass started with and that the file is valid; nothing checks that the injected file had every root. [`FileStatusMap.markFileUpToDate`][mark-file-up-to-date] then sets that pass's dirty scope to `null` ([L183][set-dirty-null]). With a `null` dirty range, the factories for the injected pass ([`InjectedGeneralHighlightingPassFactory`][ighp-factory-empty]) and the inspection pass ([`LocalInspectionsPassFactory`][lip-factory-empty]) create an `EmptyPass`, so later passes do not run them until an edit or [`restart`][restart] marks the file dirty again.

[getHighlights]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/lang-impl/src/com/intellij/codeInsight/daemon/impl/DaemonCodeAnalyzerImpl.java#L264
[isAllAnalysisFinished]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/lang-impl/src/com/intellij/codeInsight/daemon/impl/DaemonCodeAnalyzerImpl.java#L683-L693
[restart]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/lang-impl/src/com/intellij/codeInsight/daemon/impl/DaemonCodeAnalyzerImpl.java#L654
[getDirtyTextRange]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/FileStatusMap.java#L76-L94
[mark-file-up-to-date]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/FileStatusMap.java#L166
[set-dirty-null]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/FileStatusMap.java#L183
[pes-apply]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/lang-impl/src/com/intellij/codeInsight/daemon/impl/PassExecutorService.java#L565-L568
[mark-up-to-date]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/codeHighlighting/TextEditorHighlightingPass.java#L135-L141
[is-valid]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/codeHighlighting/TextEditorHighlightingPass.java#L104-L121
[ighp-factory-empty]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/InjectedGeneralHighlightingPassFactory.java#L36-L38
[lip-factory-empty]: https://github.com/JetBrains/intellij-community/blob/dfb83d3bd4a493e25e55aa051aa0293667e72072/platform/lang-impl/src/com/intellij/codeInsight/daemon/impl/LocalInspectionsPassFactory.java#L34-L36

## Why the bundled daemon test rarely misses

```shell
./gradlew gapProbe -Prepro.probeSizes=1,30,300,3000 -Prepro.probeSeconds=60
```

[`MarkdownGapProbeTest`][test-probe] injects `// language=Markdown` into a literal of `# Hello ` followed by N inline tags (`<b>name1</b> <b>name2</b> ...`), for each N in `repro.probeSizes`. For each size it first runs two timed loops, 3 s each. In both, one thread injects the freshly invalidated literal while another polls the host's published injected documents for a file without its HTML root. The first loop polls with no lock, as `InjectedGeneralHighlightingPass` reads them. The second polls holding `ourInjectionPsiLock`, as a second registrar's merge does. Then it runs the daemon stress for `repro.probeSeconds` (default 10). A second injector, which injects nothing, records which threads inject the host in each pass. In a base-last JVM it reports the first size's loops and stops. Its report is `build/gap-probe/gap-probe.txt`; `test` and `bundledRace` do not run it.

Measured on 2026.3.1 in 10 JVMs, 5 of them base-first:

| tags | literal | published file seen without HTML, no lock: median | the same, holding the lock: rounds | daemon at 60 s, base first: passes missing a root |
|---|---|---|---|---|
| 1 | 20 chars | 41-51 µs, in nearly every round | 7 of 658 | 0 of 3,309 (2 JVMs) |
| 10 | 138 | 51-52 µs | 2 of 541 | 0 of 3,123 (2 JVMs) |
| 30 | 418 | 18-21 µs | 17 of 2,541 | 5 of 5,689 (4 JVMs, 2 with a miss) |
| 100 | 1,399 | 29-48 µs | 10 of 2,153 | 1 of 2,481 (2 JVMs) |
| 300 | 4,399 | 95 µs | 3 of 1,138 | 1 of 1,966 (2 JVMs) |
| 1,000 | 14,900 | 332 µs | 2 of 306 | not run at 60 s; 0 of 85 at 10 s |
| 3,000 | 46,900 | 916-940 µs | 3 of 342 | 0 of 452 (2 JVMs) |

At 10 s per size, in one base-first JVM, 1, 100 and 1,000 tags missed in 0 of 261, 126 and 85 passes. In every daemon pass two or three threads injected the host (`InjectedGeneralHighlightingPass`, `LineMarkersPass` and one with no pass on its stack), their first calls a median 0.8 to 1.9 ms apart. In base-last JVMs neither loop ever saw a file without its HTML root.

A larger HTML root keeps the published file incomplete for longer, up to almost 1 ms at 46,900 characters. But a second registrar sees it only if it takes the lock in the step between the first registrar's two lock blocks, and that step does not grow: a reader holding the lock saw the incomplete file in at most 2.2% of rounds at any size. The daemon count does not follow the lock-free window, and no literal tried gave a miss in most base-first JVMs.

[test-probe]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/MarkdownGapProbeTest.kt

## Summary

**Symptom.** When two threads inject the same host at once, and the injected language's view provider has more than one root (a `TemplateLanguageFileViewProvider`), one thread can get back an injected file whose view provider has only some of its roots: `viewProvider.getPsi(language)` returns `null` for the others, and `getAllFiles()` leaves them out. A highlighting pass that gets such a file runs no annotator on the missing roots, so that pass's results lack their highlighting. The file is complete again once the first thread finishes. In the [Elixir plugin](https://github.com/intellij-elixir/intellij-elixir) this shows up as rare CI flakes: a template sigil's injected Elixir gets no annotator run although the injection itself ran.

**With bundled code only** ([detail](#with-bundled-code-only)). No test language or injector is needed. IntelliLang's `// language=Markdown` or `// language=VTL` comment above a Java string literal injects a bundled template language whose injected file has two roots, the language's own and HTML, in a `MultipleRootsInjectedFileViewProvider.Template`. In JVMs where the base root comes first, 8 threads injecting that literal at once get a file with no HTML root in 19% (Markdown) and 31% (Velocity) of rounds, in every such JVM; in JVMs where it comes last, in none. A missed root logs nothing, so a run leaves nothing in `idea.log` to collect.

**In this repro** (a five-root template language injected into the text of one XML tag; [full results](#results)):

| | base root first in the loop | base root last in the loop |
|---|---|---|
| a thread injects while another thread's registrar is paused between two lock blocks | 6 of 6 JVMs: the file has 1 of its 5 roots | 6 of 6 JVMs: every root |
| a highlighting pass runs while another thread's registrar is paused there | 6 of 6 JVMs: the annotator runs on 1 of the 5 roots | 6 of 6 JVMs: every root |
| 8 threads inject the same host at once, no pause | 2,672 of 35,136 rounds (7.6%) return a file missing a root, from round 1, in 6 of 6 JVMs | 0 of 55,160 rounds |
| 2 threads, no pause | 3,301 of 22,228 rounds (14.9%), in 3 of 3 JVMs | 0 of 36,753 rounds |
| `doHighlighting()` after each host edit, no pause | 5 of 8,678 passes in 10 s runs, in 4 of 6 JVMs; 372 of 52,837 (0.7%) in 120 s runs, in 2 of 2 JVMs | 0 of 45,975 passes |

With each thread's whole injection under one test-owned lock, and the base root first, 0 of 82,127 rounds fail.

**Cause** ([detail](#cause)). `InjectionRegistrarImpl.createAndRegisterInjected` takes `ourInjectionPsiLock` once per root, not once per injection. The base root's block publishes the injected document on the host; each later block attaches one more root to the view provider. Between the blocks, a second thread injecting the same host finds the published document, merges into its file, and returns that file while its view provider still lacks every root after the base root in the loop. The loop order comes from a `HashSet` of `Language` objects, so the gap exists only in the JVM runs where the base root is not last.

**Suggested fix** ([detail](#fix)). Process the base root last, so that a view provider has all its roots before its document is published. That is the order of this repro's base-last controls, which never fail.

## Run

```shell
./gradlew test
```

Gradle needs JDK 21. [`mise.toml`](mise.toml) pins JBR 21.0.11, which the figures here ran Gradle on. The tests themselves run on the IDE's bundled runtime, JBR 25.0.5.1 on 2026.3.1.

`./gradlew test` fails on purpose, and the failures are the bug. Gradle caching is on, so pass `--rerun` to run again; each run is a fresh JVM, with a new root order. Each test prints its report with a `REPRO` prefix and writes it to `build/repro/`. The stress tests run for 10 s each; `-Prepro.stressSeconds=`, `-Prepro.stressThreads=` (default 8) and `-Prepro.daemonSeconds=` change that.

| Test | Result | What it shows |
|---|---|---|
| [`testThreadInjectingDuringTheGapGetsAFileWithoutItsOtherRoots`][test-gap] | **fails** | thread A is paused between the base root's lock block and the next root's; thread B injects the same host and gets A's file, with only the base root |
| [`testThreadInjectingAtTheSamePointGetsEveryRootWhenTheBaseRootIsLast`][test-gap-last] | passes | the control: the same pause at the same loop step, with the base root last, so A has published nothing yet |
| [`testHighlightingPassDuringTheGapRunsNoAnnotatorOnTheMissingRoots`][test-daemon-gap] | **fails** | the same pause, with `doHighlighting()` in place of thread B: the annotator runs on the base root only |
| [`testHighlightingPassAtTheSamePointAnnotatesEveryRootWhenTheBaseRootIsLast`][test-daemon-gap-last] | passes | its control, with the base root last |
| [`testStressBaseFirst`][test-stress] | **fails** | no pause: 8 threads inject the same freshly invalidated host at once, round after round |
| [`testStressBaseFirstSerialised`][test-stress-serialised] | passes | the control: the same, with each thread's injection under one test-owned lock |
| [`testStressBaseLast`][test-stress-last] | passes | the control: the same, with the base root last |
| [`testDaemonStressBaseFirst`][test-daemon-stress] | **fails** in most runs | no pause: edit the host file, then `doHighlighting()`, pass after pass |
| [`testDaemonStressBaseLast`][test-daemon-stress-last] | passes | its control, with the base root last |
| [`MarkdownInjectionRaceTest`][test-bundled] | **fails** in JVMs where the base root comes first | [bundled code only](#with-bundled-code-only): the same stress and daemon tests, base first and base last, on a Java string literal under `// language=Markdown`, each skipped in a JVM whose order is the other one, and `testCommentInjectionGivesAMultiRootTemplateFile`, which checks the fixture |
| [`testHighlightImpactBaseFirst`][test-impact], [`testHighlightImpactBaseLast`][test-impact-last] | base first **fails**; not run by `test` | [what the editor shows](#what-the-editor-shows): the daemon stress test, reading the editor's warnings and the daemon's state after each pass; run by `highlightImpact` |
| [`testHighlightImpactOfTheGap`][test-impact-gap], [`testHighlightImpactOfTheGapBaseLast`][test-impact-gap-last] | base first **fails**; not run by `test` | the highlighting gap test and its control, then the same reads after the pass, a wait, a pass with no edit, an edit and a restart |

The failures from one run (root order `[Repro2, Repro4, Repro0, Repro1, Repro3]`):

- `a thread that injects the host while another thread's registrar is between its lock blocks should get an injected file with a root for every language, but it got ReproFile(Repro2)@4be4944, with no root for [Repro4, Repro0, Repro1, Repro3]; root order [Repro2, Repro4, Repro0, Repro1, Repro3], base Repro2`
- `a highlighting pass that runs while another thread's registrar is between its lock blocks should run the annotator on every root, but it did not run on [Repro4, Repro0, Repro1, Repro3]; root order [Repro2, Repro4, Repro0, Repro1, Repro3], base Repro2`
- `rounds of 6101 in which a thread got an injected file missing a root expected:<0> but was:<453>`
- `highlighting passes in which the annotator missed a root, of 1334 expected:<0> but was:<2>`

and the report of the first:

```
base Repro2; thread A paused where the registrar asks the Repro4 root for its view provider; holds ourInjectionPsiLock there: false
a lock-free reader of the host's injected documents, during the pause: ReproFile(Repro2)@4be4944 with no root for [Repro4, Repro0, Repro1, Repro3]
thread A, after the pause, got ReproFile(Repro2)@4be4944 with every root
thread B got ReproFile(Repro2)@4be4944 with no root for [Repro4, Repro0, Repro1, Repro3]; the file thread A returns: true
```

Its control, in the same run, with base `Repro3` and the pause at the same loop step:

```
a lock-free reader of the host's injected documents, during the pause: nothing published
thread A, after the pause, got ReproFile(Repro3)@60b8d841 with every root
thread B got ReproFile(Repro3)@60b8d841 with every root; the file thread A returns: true
```

## With bundled code only

[`BundledTemplateInjectionRaceTest`][test-bundled] uses no test language and no test injector. It opens this Java file:

```java
class Host {
    int pad = 0;
    void render() {
        // language=Markdown
        String template = "# Hello <b>name</b>";
    }
}
```

The comment is IntelliLang's: the Java plugin's language-injection module injects the named language into the literal. Markdown's file view provider, `DefaultMarkdownFileViewProvider` in the bundled Markdown plugin, is a `TemplateLanguageFileViewProvider` with two roots, Markdown as the base and HTML as the template data language, so the injected file's view provider is `MultipleRootsInjectedFileViewProvider$Template` with a `MarkdownFile` root and an `HtmlFileImpl` root; `testCommentInjectionGivesAMultiRootTemplateFile` checks that. `VelocityInjectionRaceTest` does the same with `// language=VTL` over `"#if($name)<b>Hello, $name</b>#end"`: the bundled Velocity plugin's `VtlFileViewProvider` gives a `VtlFile` root and an `HtmlFileImpl` root. The build adds the bundled plugins `com.intellij.java`, `org.intellij.plugins.markdown` and `com.intellij.velocity`.

The tests are the stress tests above, on the string literal: 8 threads injecting it at once after each edit (`testStressBaseFirst`), the same with each injection under a test-owned lock (`testStressBaseFirstSerialised`), and `doHighlighting()` after each edit (`testDaemonStressBaseFirst`), with an annotator registered for both roots to record which it ran on. The base root's place in the loop can no longer be chosen, since the language and its template data language are the plugins'. It is the JVM's own `HashSet` order of the two languages, which each report records, so JVMs where it comes last are the control: there `testStressBaseLast` and `testDaemonStressBaseLast` run, and the base-first tests are skipped. [`bundledRace`](#reproduce) runs the class in several JVMs so that some come out base-first. The deterministic gap tests need a test-owned file class, since their pause is an override of `getViewProvider()`, and have no bundled-code form: no other test-owned code runs between the registrar's lock blocks.

Measured on IntelliJ IDEA 2026.1.5 as [below](#results), Markdown in 8 fresh JVMs and Velocity in 18, 10 s per test:

| | base root first: failing / total | base root last: failing / total |
|---|---|---|
| Markdown, JVMs | 6 | 2 |
| Markdown, 8 threads at once | 3,686 / 19,135 rounds (19.3%), in 6 of 6 JVMs | 0 / 7,471 |
| Markdown, the same, serialised | 0 / 15,881 | 0 / 6,383 |
| Markdown, `doHighlighting()` | 9 / 5,538 passes, in 4 of 6 JVMs | 0 / 2,042 |
| Velocity, JVMs | 10 | 8 |
| Velocity, 8 threads at once | 12,091 / 39,399 rounds (30.7%), in 10 of 10 JVMs | 0 / 33,020 |
| Velocity, the same, serialised | 0 / 35,773 | 0 / 33,442 |
| Velocity, `doHighlighting()` | 13 / 9,050 passes, in 7 of 10 JVMs | 0 / 8,174 |

The two languages' orders are independent: in one JVM Markdown came first and Velocity last. Every missing set was `[HTML]`, and every failing stress run first failed within its first 7 rounds. No round returned the previous round's file, and after every round the cached file had both roots. A failing run reads:

- `rounds of 4326 in which a thread got an injected file missing a root; root order [Markdown, HTML], so the base root Markdown is first expected:<0> but was:<1242>`
- `highlighting passes in which the annotator missed a root, of 861; root order [Markdown, HTML], so the base root Markdown is first expected:<0> but was:<6>`

The Velocity figures are 10 JVMs of `--tests '*VelocityInjectionRaceTest*'` and 8 of the whole suite; the Markdown figures, the 8 of the whole suite.

**No IDE logs.** Nothing the platform runs notices a missing root, so a missed pass logs nothing. In the test runs above, `idea.log` holds no line about injection or the missing roots; its only warning, in one run, is a slow workspace-model listener at startup. In a running IDE the effect is a highlighting pass that runs no annotator on the missing root, at about the per-pass rates above, so there is no IDE log to send and no reliable way to show it by hand.

## The fixture

**The language.** Five trivial languages, `Repro0` to `Repro4` ([`ReproLanguages.kt`][languages]). A file of any of them has a `MultiplePsiFilesPerDocumentFileViewProvider` that is also a `TemplateLanguageFileViewProvider`, with one root per language: its own as the base, the other four as non-base roots. Each root's lexer reads the whole text as one token. Any of the five can be the base so that a test can choose where the base root falls in the platform's loop order. That order is the injected view provider's [`getLanguages()`][getLanguages], which rebuilds the set with `ContainerUtil.map2Set`, a `HashSet` keyed on identity hashes, so it changes from one JVM to the next. `setUp` reads it from a real injected view provider; the base-first tests inject its first language, the base-last tests its last.

**The injection.** A test-registered `MultiHostInjector` injects the chosen language into the whole text of the `<host>` tag of `<root><host>template text</host><pad>0</pad></root>`, as one place.

**A fresh injection each round.** Each round edits the digits in `<pad>`, commits, and calls `InjectedLanguageManager.dropFileCaches` on the host file. The edit makes the host's cached injection out of date. Dropping the host's injected documents means the next injection finds no earlier document to merge into, as on a host's first injection, for instance when a file is opened. Every round checks that it got a new injected file; none got the previous round's.

**The check.** Right after `InjectedLanguageManager.enumerate` returns, each thread asks the injected file's view provider `getPsi(language)` for every language and records those that return `null`. The check is not atomic: a root attached while it runs can be reported missing next to later roots that are present, which accounts for the few missing sets in the results that are not a tail of the loop order.

**The pause.** The deterministic tests need no instrumentation. `createAndRegisterInjected` calls `psiFile.getViewProvider()` on each root [before it takes the lock][sync] for that root, and `PsiFileImpl.getViewProvider()` ([2026.1.5][getViewProvider-261], [master][getViewProvider-master]) is not final, so the test language's file class overrides it to call a probe. The probe pauses thread A only where `createAndRegisterInjected` itself asks the second root in the loop: it checks the calling frame with `StackWalker`, and records whether A holds `ourInjectionPsiLock` there (it does not). It changes no state. While A is paused, the test reads the host's injected documents as a lock-free reader does, then runs thread B (`enumerate` on a pooled thread, in a read action) or `doHighlighting()`, then lets A finish.

**The daemon tests.** An annotator registered for all five languages records which roots' leaves it ran on. Each pass clears the record and calls `DaemonCodeAnalyzer.restart`, then `doHighlighting()`. The daemon creates its own instances of an annotator, so the record is static. In these passes `InjectedGeneralHighlightingPass` and `LineMarkersPass` each inject the host, and in 79-98% of passes their injections overlap.

## Results

Measured with `./gradlew test --rerun` on IntelliJ IDEA 2026.1.5 (`IU-261.27258.48`), OpenJDK 64-Bit Server VM 25.0.4+1-b329.128, on an AMD Ryzen 9 9950X3D (24 threads, 47 GB) under WSL2 (Linux 6.18.58.1). Other Gradle builds were running on the machine throughout. Root order is the loop order, with `ReproN` written as `N`; the base-first tests use its first language, the base-last tests its last.

### Six runs of the whole suite, 8 threads, 10 s per stress test

| run | root order | gap, thread B | gap, `doHighlighting()` | base first: rounds failing | serialised: rounds failing | base last: rounds failing | daemon, base first: passes failing |
|---|---|---|---|---|---|---|---|
| 1 | `1 2 0 3 4` | 1 of 5 roots | 1 of 5 roots annotated | 496 / 5,536 | 0 / 7,756 | 0 / 9,173 | 0 / 1,498 |
| 2 | `2 3 1 0 4` | 1 of 5 | 1 of 5 | 439 / 5,632 | 0 / 8,694 | 0 / 9,313 | 1 / 1,468 |
| 3 | `1 3 0 4 2` | 1 of 5 | 1 of 5 | 391 / 6,027 | 0 / 8,915 | 0 / 9,255 | 0 / 1,529 |
| 4 | `4 0 2 1 3` | 1 of 5 | 1 of 5 | 441 / 5,831 | 0 / 8,271 | 0 / 9,172 | 1 / 1,542 |
| 5 | `1 4 0 3 2` | 1 of 5 | 1 of 5 | 452 / 6,009 | 0 / 8,386 | 0 / 9,158 | 1 / 1,307 |
| 6 | `2 4 0 1 3` | 1 of 5 | 1 of 5 | 453 / 6,101 | 0 / 8,293 | 0 / 9,089 | 2 / 1,334 |

Both gap controls got every root in all six runs. Every base-first stress run first failed in round 1. In run 1, 1,666 of the 44,288 files returned missed a root: all four roots after the base in 779, the last three in 422, the last two in 204 and the last one in 261, which is the registrar attaching them one block at a time. In the unserialised runs two injections overlapped in all but a few rounds; in the serialised runs, in none. After every round of every run the host's cached injected file had every root.

### Three runs, 2 threads (`-Prepro.stressThreads=2 --tests '*InjectedRootsRaceTest.testStress*'`)

| run | root order | base first: rounds failing | serialised: rounds failing | base last: rounds failing |
|---|---|---|---|---|
| 1 | `1 0 4 2 3` | 1,071 / 7,432, first in round 4 | 0 / 10,748 | 0 / 12,414 |
| 2 | `4 3 0 2 1` | 923 / 6,863, first in round 20 | 0 / 10,536 | 0 / 12,271 |
| 3 | `0 2 1 3 4` | 1,307 / 7,933, first in round 92 | 0 / 10,528 | 0 / 12,068 |

### Two runs of the daemon tests, 120 s each (`-Prepro.daemonSeconds=120 --tests '*InjectedRootsRaceTest.testDaemonStress*'`)

| run | root order | base first: passes failing | base last: passes failing |
|---|---|---|---|
| 1 | `2 0 3 4 1` | 193 / 26,204, first in pass 452 | 0 / 22,818 |
| 2 | `4 0 1 2 3` | 179 / 26,633, first in pass 85 | 0 / 23,157 |

The two injections of a pass overlapped in 96% and 98% of the base-first passes, and 81% and 85% of the base-last passes. A third of the failing passes (124 of 372) miss a set of roots that is not a tail of the loop order, most often a single root from the middle (run 1: `[Repro3]` in 27 passes and `[Repro4]` in 46), far more often than the `enumerate` check does. The cause of those shapes is not established; the base-last runs show that they too need the base root first in the loop. Nor is it established why these runs fail far more often per pass than the 10 s runs of the whole suite.

## Cause

Line links are to 2026.1.5 (`b1b4aca3`) and to `master` at `547df726`. The code involved behaves the same in both; `master` only adds `PsiVersioningService` bookkeeping around the injector call.

1. **The registrar publishes the base root first, then attaches the others, each under its own lock.** [`createAndRegisterInjected`][loop] ([master][loop-master]) loops over the parsed roots and takes `ourInjectionPsiLock` anew for each ([2026.1.5][sync], [master][sync-master]). For the base root it calls [`createOrMergeInjectedFile`][createOrMerge] ([master][createOrMerge-master]), whose [`registerDocument`][registerDocument] ([master][registerDocument-master]) adds the new document window to the host's injected documents. For every other root it calls [`cacheEverything`][cacheEverything-call] ([master][cacheEverything-call-master]), whose `forceCachedPsi` call ([2026.1.5][forceCachedPsi-call], [master][forceCachedPsi-call-master]) is what [puts the root into the view provider][forceCachedPsi] ([master][forceCachedPsi-master]). So after the base root's block and before the next, the window is published and its view provider has only the roots processed so far.
2. **Each thread runs the injectors itself.** [`probeElementsUpInner`][probe] ([master][probe-master]) finds no up-to-date cached result and calls `processInPlaceInjectorsFor` with no lock, so two threads that reach a freshly invalidated host together both run the registrar.
3. **The second thread merges into the published file and returns it.** In the second thread's base-root block, `registerDocument` finds the first thread's window, with equal ranges, [merges into its file and returns that file][merge] ([master][merge-master]). The second thread's other roots went into its own view provider, which is now unused. The file it returns has the first thread's view provider, which still lacks the roots the first thread has not reached.
4. **A missing root reads as absent.** `MultiplePsiFilesPerDocumentFileViewProvider.getPsiInner` ([2026.1.5 and master][getPsiInner]) falls back to `createFile(language)`, which [returns `null` for any non-base language][createFile] ([master][createFile-master]), and [`getAllFiles()`][getAllFiles] skips it. The daemon highlights an injected file's roots from `getAllFiles()`, through [`Divider.divideInsideAndOutsideAllRoots`][divider] in `InjectedGeneralHighlightingPass` ([2026.1.5][ighp-divider], [master][ighp-divider-master]), so no annotator runs on the missing roots in that pass.
5. **Readers without the lock see it too.** `InjectedGeneralHighlightingPass` starts from [`getCachedInjectedDocumentsInRange` and `getPsiFile`][ighp-cached] ([master][ighp-cached-master]), which take no lock. During the pause, that read already returns the file with only its base root.
6. **The order decides whether there is a gap.** [`parseFile`][parseFile] ([master][parseFile-master]) orders the roots by the injected view provider's [`getLanguages()`][getLanguages] ([master][getLanguages-master]), a new `HashSet` on each call. `Language` does not override `hashCode`, so the order follows identity hashes and differs between JVM runs. When the base root happens to be last, nothing is published until every root is attached, and there is no gap.

## Fix

**Process the base root last.** If `createAndRegisterInjected` handled every non-base root before the base root, `registerDocument` would publish a window whose view provider already has all its roots, and a thread that merges into it, or a lock-free reader, would get a complete file. The base-last controls run the platform's code unchanged in exactly that order, including `cacheEverything` and `assertEverythingIsAllright` on the non-base roots before the base root is registered, and never fail.

**Or take the lock once for the whole loop.** This also closes the gap, at the cost of holding `ourInjectionPsiLock` across every root's `cacheEverything`. The serialised control is coarser than that, since it holds a lock across each thread's whole injection, so it shows only that the failure needs two injections at once.

---

[loop]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L315-L337
[loop-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L316-L338
[sync]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L317-L318
[sync-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L318-L319
[createOrMerge]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L319-L321
[createOrMerge-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L320-L322
[registerDocument]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L529-L573
[registerDocument-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L528-L575
[merge]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L552-L565
[merge-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L553-L566
[cacheEverything-call]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L323-L325
[cacheEverything-call-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L324-L326
[forceCachedPsi-call]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L443
[forceCachedPsi-call-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L442
[forceCachedPsi]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/MultipleRootsInjectedFileViewProvider.java#L107-L110
[forceCachedPsi-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/MultipleRootsInjectedFileViewProvider.java#L122-L125
[getLanguages]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/MultipleRootsInjectedFileViewProvider.java#L81-L86
[getLanguages-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/MultipleRootsInjectedFileViewProvider.java#L91-L96
[parseFile]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L750-L754
[parseFile-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectionRegistrarImpl.java#L774-L778
[probe]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectedLanguageUtilBase.java#L255-L259
[probe-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/psi/impl/source/tree/injected/InjectedLanguageUtilBase.java#L245-L251
[getPsiInner]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/core-impl/src/com/intellij/psi/MultiplePsiFilesPerDocumentFileViewProvider.java#L71-L94
[getAllFiles]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/core-impl/src/com/intellij/psi/MultiplePsiFilesPerDocumentFileViewProvider.java#L47-L61
[createFile]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/core-impl/src/com/intellij/psi/AbstractFileViewProvider.java#L147-L148
[createFile-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/core-impl/src/com/intellij/psi/AbstractFileViewProvider.java#L157-L158
[getViewProvider-261]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/core-impl/src/com/intellij/psi/impl/source/PsiFileImpl.java#L592
[getViewProvider-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/core-impl/src/com/intellij/psi/impl/source/PsiFileImpl.java#L663
[divider]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/Divider.java#L57
[ighp-cached]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/InjectedGeneralHighlightingPass.java#L127-L136
[ighp-cached-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/InjectedGeneralHighlightingPass.java#L134-L143
[ighp-divider]: https://github.com/JetBrains/intellij-community/blob/b1b4aca3b97cb0a770e3e8fc055dccdd6b1d6f92/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/InjectedGeneralHighlightingPass.java#L212
[ighp-divider-master]: https://github.com/JetBrains/intellij-community/blob/547df7262a046444ec82cdb12e046e7e08a18768/platform/analysis-impl/src/com/intellij/codeInsight/daemon/impl/InjectedGeneralHighlightingPass.java#L219
[languages]: src/main/kotlin/com/github/sh41/injectedrootsracerepro/ReproLanguages.kt
[test-gap]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L129
[test-gap-last]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L141
[test-daemon-gap]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L148
[test-daemon-gap-last]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L161
[test-stress]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L171
[test-stress-serialised]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L173
[test-stress-last]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L175
[test-daemon-stress]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L177
[test-daemon-stress-last]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L179
[test-bundled]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/BundledTemplateInjectionRaceTest.kt
[test-impact]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L183
[test-impact-last]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L185
[test-impact-gap]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L187
[test-impact-gap-last]: src/test/kotlin/com/github/sh41/injectedrootsracerepro/InjectedRootsRaceTest.kt#L189
