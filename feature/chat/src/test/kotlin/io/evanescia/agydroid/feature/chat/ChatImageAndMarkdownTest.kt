package io.evanescia.agydroid.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatImageAndMarkdownTest {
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
