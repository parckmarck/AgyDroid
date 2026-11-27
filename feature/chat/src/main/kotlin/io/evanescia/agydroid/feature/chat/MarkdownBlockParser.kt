package io.evanescia.agydroid.feature.chat

import androidx.compose.runtime.Immutable

/**
 * Lightweight, allocation-conscious Markdown block parser producing `@Immutable` blocks so
 * historical completed chat bubbles are cached without re-parsing while the active streaming
 * bubble updates smoothly at 40ms intervals.
 */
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
                    blocks.add(Block.CodeBlock(language = codeLanguage, code = codeBuf.toString().trimEnd('\n')))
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
            // Unclosed streaming code fence: render live in-progress code block!
            blocks.add(Block.CodeBlock(language = codeLanguage, code = codeBuf.toString().trimEnd('\n')))
        } else {
            flushParagraph()
        }

        return ParsedDocument(blocks)
    }
}
