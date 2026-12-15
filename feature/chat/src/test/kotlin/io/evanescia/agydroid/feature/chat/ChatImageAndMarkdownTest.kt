package io.evanescia.agydroid.feature.chat

import io.evanescia.agydroid.core.acp.protocol.PlanEntryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatImageAndMarkdownTest {
    @Test
    fun `copy preserves source markdown and excludes blank payloads`() {
        val reply = "# 标题\r\n**段落**\r\n- 列表\r\n> 引用\r\n```kt\r\n  x()\r\n\r\n```"
        assertEquals(reply, copyableText(reply))
        val code = MarkdownBlockParser.parse(reply).blocks.last() as MarkdownBlockParser.Block.CodeBlock
        assertEquals("  x()\n", copyableText(code.code))
        val partial = MarkdownBlockParser.parse("```\n  partial\n").blocks.single() as MarkdownBlockParser.Block.CodeBlock
        assertEquals("  partial\n", copyableText(partial.code))
        assertNull(copyableText(""))
        assertNull(copyableText("\n \t"))
    }

    @Test
    fun `plan copies the displayed status and content without controls`() {
        assertEquals("✓ A\n● B\n○ C", planText(listOf(
            PlanEntryItem("A", status = "completed"), PlanEntryItem("B", status = "in_progress"), PlanEntryItem("C"),
        )))
        assertNull(copyableText(planText(listOf(PlanEntryItem(" ")))))
    }

    @Test
    fun `image processor caps long edge at 1536px preserving aspect ratio and never upscales small images`() {
        assertEquals(1536 to 1152, ChatImageProcessor.computeScaledDimensions(4032, 3024))
        assertEquals(698 to 1536, ChatImageProcessor.computeScaledDimensions(1440, 3168))
        assertEquals(800 to 600, ChatImageProcessor.computeScaledDimensions(800, 600))
    }

    @Test
    fun `markdown parser handles headings, lists, quotes, and unclosed mid-stream code fences`() {
        val streamingMd = """
            ## 修复方案
            - 检查 `ProotCommandBuilder`
            - 运行测试

            ```kotlin
            fun hello() {
                println("streaming...")
        """.trimIndent()

        val doc = MarkdownBlockParser.parse(streamingMd)
        assertEquals(4, doc.blocks.size)
        assertTrue(doc.blocks[0] is MarkdownBlockParser.Block.Heading)
        assertTrue(doc.blocks[1] is MarkdownBlockParser.Block.ListItem)
        assertTrue(doc.blocks[2] is MarkdownBlockParser.Block.ListItem)
        val code = doc.blocks[3] as MarkdownBlockParser.Block.CodeBlock
        assertEquals("kotlin", code.language)
        assertTrue(code.code.contains("println(\"streaming...\")"))
    }
}
