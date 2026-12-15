package io.evanescia.agydroid.feature.chat

import androidx.compose.runtime.Immutable
import io.evanescia.agydroid.core.acp.protocol.PlanEntryItem

// Copy the source, not the formatted blocks: markup, indentation and line endings matter.
internal fun copyableText(source: String): String? = source.takeUnless { it.isBlank() }

internal fun planText(steps: List<PlanEntryItem>): String =
    steps.filter { it.content.isNotBlank() }.joinToString("\n") { step ->
        val icon = when (step.status) {
            "completed", "done" -> "✓"
            "in_progress" -> "●"
            else -> "○"
        }
        "$icon ${step.content}"
    }

object MarkdownBlockParser {
    @Immutable
    data class ParsedDocument(
        val blocks: List<Block>,
    )

    @Immutable
    sealed interface Block {
        @Immutable
        data class Heading(val level: Int, val text: String) : Block

        @Immutable
        data class CodeBlock(val language: String, val code: String) : Block

        @Immutable
        data class ListItem(val bullet: String, val text: String) : Block

        @Immutable
        data class Quote(val text: String) : Block

        @Immutable
        data class Paragraph(val text: String) : Block
    }

    private val numberedItemRegex = Regex("""^(\d+\.)\s+(.*)$""")

    fun parse(rawMarkdown: String): ParsedDocument {
        if (rawMarkdown.isBlank()) return ParsedDocument(emptyList())

        val blocks = ArrayList<Block>()
        val lines = rawMarkdown.replace("\r\n", "\n").split('\n')

        var inCodeFence = false
        var codeLanguage = ""
        val codeBuf = StringBuilder()
        val paragraphBuf = StringBuilder()

        fun flushParagraph() {
            if (paragraphBuf.isNotEmpty()) {
                blocks.add(Block.Paragraph(paragraphBuf.toString().trimEnd()))
                paragraphBuf.setLength(0)
            }
        }

        for (line in lines) {
            val trimmedStart = line.trimStart()
            if (trimmedStart.startsWith("```")) {
                if (!inCodeFence) {
                    flushParagraph()
                    inCodeFence = true
                    codeLanguage = trimmedStart.removePrefix("```").trim()
                    codeBuf.setLength(0)
                } else {
                    blocks.add(Block.CodeBlock(language = codeLanguage, code = codeBuf.toString().removeSuffix("\n")))
                    inCodeFence = false
                    codeLanguage = ""
                    codeBuf.setLength(0)
                }
                continue
            }

            if (inCodeFence) {
                codeBuf.append(line).append('\n')
                continue
            }

            if (line.isBlank()) {
                flushParagraph()
                continue
            }

            when {
                trimmedStart.startsWith("### ") -> {
                    flushParagraph()
                    blocks.add(Block.Heading(3, trimmedStart.removePrefix("### ").trim()))
                }
                trimmedStart.startsWith("## ") -> {
                    flushParagraph()
                    blocks.add(Block.Heading(2, trimmedStart.removePrefix("## ").trim()))
                }
                trimmedStart.startsWith("# ") -> {
                    flushParagraph()
                    blocks.add(Block.Heading(1, trimmedStart.removePrefix("# ").trim()))
                }
                trimmedStart.startsWith("- ") || trimmedStart.startsWith("* ") -> {
                    flushParagraph()
                    blocks.add(Block.ListItem("•", trimmedStart.substring(2).trim()))
                }
                trimmedStart.startsWith("> ") -> {
                    flushParagraph()
                    blocks.add(Block.Quote(trimmedStart.removePrefix("> ").trim()))
                }
                else -> {
                    val numMatch = numberedItemRegex.matchEntire(trimmedStart)
                    if (numMatch != null) {
                        flushParagraph()
                        blocks.add(Block.ListItem(numMatch.groupValues[1], numMatch.groupValues[2].trim()))
                    } else {
                        if (paragraphBuf.isNotEmpty()) paragraphBuf.append('\n')
                        paragraphBuf.append(line)
                    }
                }
            }
        }

        if (inCodeFence) {
            blocks.add(Block.CodeBlock(language = codeLanguage, code = codeBuf.toString().removeSuffix("\n")))
        } else {
            flushParagraph()
        }

        return ParsedDocument(blocks)
    }
}
