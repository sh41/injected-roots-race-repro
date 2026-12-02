package com.github.sh41.injectedrootsracerepro

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.Language
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.lexer.LexerBase
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.FileViewProvider
import com.intellij.psi.FileViewProviderFactory
import com.intellij.psi.MultiplePsiFilesPerDocumentFileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.templateLanguages.TemplateLanguageFileViewProvider
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import javax.swing.Icon

/**
 * Five trivial languages. A file of any one of them is a template file whose view provider has one root per language:
 * its own as the base, and the other four as non-base roots. Each root's lexer reads the whole text as one token.
 *
 * Any of the five can be the base so that a test can pick the base's position in the platform's root order, which
 * comes from a `HashSet` keyed on identity hashes and so differs between JVM runs.
 */
abstract class ReproLanguage(id: String) : Language(id) {
    val fileNodeType: IFileElementType by lazy { IFileElementType(this) }
    val textToken: IElementType by lazy { IElementType("${id}_TEXT", this) }
}

object Repro0 : ReproLanguage("Repro0")
object Repro1 : ReproLanguage("Repro1")
object Repro2 : ReproLanguage("Repro2")
object Repro3 : ReproLanguage("Repro3")
object Repro4 : ReproLanguage("Repro4")

object ReproLanguages {
    val ALL: Set<ReproLanguage> = linkedSetOf(Repro0, Repro1, Repro2, Repro3, Repro4)

    fun after(language: Language): Language {
        val list = ALL.toList()
        return list[(list.indexOf(language) + 1) % list.size]
    }
}

abstract class ReproFileType(private val language: ReproLanguage, private val extension: String) : LanguageFileType(language) {
    override fun getName(): String = language.id
    override fun getDescription(): String = "${language.id} template"
    override fun getDefaultExtension(): String = extension
    override fun getIcon(): Icon? = null
}

object Repro0FileType : ReproFileType(Repro0, "repro0")
object Repro1FileType : ReproFileType(Repro1, "repro1")
object Repro2FileType : ReproFileType(Repro2, "repro2")
object Repro3FileType : ReproFileType(Repro3, "repro3")
object Repro4FileType : ReproFileType(Repro4, "repro4")

class ReproLexer(private val token: IElementType) : LexerBase() {
    private var buffer: CharSequence = ""
    private var end = 0
    private var tokenStart = 0
    private var tokenEnd = 0

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        end = endOffset
        tokenStart = startOffset
        tokenEnd = endOffset
    }

    override fun getState(): Int = 0
    override fun getTokenType(): IElementType? = if (tokenStart < tokenEnd) token else null
    override fun getTokenStart(): Int = tokenStart
    override fun getTokenEnd(): Int = tokenEnd
    override fun advance() {
        tokenStart = tokenEnd
    }

    override fun getBufferSequence(): CharSequence = buffer
    override fun getBufferEnd(): Int = end
}

class ReproParser : PsiParser {
    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val marker = builder.mark()
        while (!builder.eof()) builder.advanceLexer()
        marker.done(root)
        return builder.treeBuilt
    }
}

abstract class ReproParserDefinition(private val language: ReproLanguage) : ParserDefinition {
    override fun createLexer(project: Project?) = ReproLexer(language.textToken)
    override fun createParser(project: Project?) = ReproParser()
    override fun getFileNodeType(): IFileElementType = language.fileNodeType
    override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
    override fun getStringLiteralElements(): TokenSet = TokenSet.EMPTY
    override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = ReproFile(viewProvider, language)
}

class Repro0ParserDefinition : ReproParserDefinition(Repro0)
class Repro1ParserDefinition : ReproParserDefinition(Repro1)
class Repro2ParserDefinition : ReproParserDefinition(Repro2)
class Repro3ParserDefinition : ReproParserDefinition(Repro3)
class Repro4ParserDefinition : ReproParserDefinition(Repro4)

/** Lets a test run code wherever the platform asks a root for its view provider. Production code never sets it. */
object ViewProviderProbe {
    @Volatile
    var onGetViewProvider: ((file: ReproFile, caller: StackWalker.StackFrame?) -> Unit)? = null
}

class ReproFile(viewProvider: FileViewProvider, language: ReproLanguage) : PsiFileBase(viewProvider, language) {
    override fun getFileType(): FileType = language.associatedFileType!!

    override fun getViewProvider(): FileViewProvider {
        val viewProvider = super.getViewProvider()
        ViewProviderProbe.onGetViewProvider?.let { probe ->
            probe(this, StackWalker.getInstance().walk { frames -> frames.skip(1).findFirst().orElse(null) })
        }
        return viewProvider
    }

    override fun toString(): String = "ReproFile(${language.id})@${Integer.toHexString(System.identityHashCode(this))}"
}

class ReproFileViewProvider(
    manager: PsiManager,
    file: VirtualFile,
    eventSystemEnabled: Boolean,
    private val base: Language,
) : MultiplePsiFilesPerDocumentFileViewProvider(manager, file, eventSystemEnabled), TemplateLanguageFileViewProvider {
    override fun getBaseLanguage(): Language = base
    override fun getLanguages(): Set<Language> = ReproLanguages.ALL
    override fun getTemplateDataLanguage(): Language = ReproLanguages.after(base)
    override fun cloneInner(fileCopy: VirtualFile) = ReproFileViewProvider(manager, fileCopy, false, base)
    override fun createFile(lang: Language): PsiFile? =
        if (lang in ReproLanguages.ALL) LanguageParserDefinitions.INSTANCE.forLanguage(lang)?.createFile(this) else null
}

class ReproFileViewProviderFactory : FileViewProviderFactory {
    override fun createFileViewProvider(
        file: VirtualFile,
        language: Language?,
        manager: PsiManager,
        eventSystemEnabled: Boolean,
    ): FileViewProvider = ReproFileViewProvider(manager, file, eventSystemEnabled, language ?: Repro0)
}
