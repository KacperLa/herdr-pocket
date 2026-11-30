package dev.kaspy.herdr

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.*
import org.junit.Test

class LucidMarkdownTest {
    @Test fun headingsEmphasisAndCodeAreSelectableTextWithNativeStyles() {
        val result = renderLucidMarkdown("# Title\n\n**bold** and *italic* with `code`\n\n```kotlin\nval x = 1\n```")
        assertEquals("Title\n\nbold and italic with code\n\nval x = 1", result.text)
        assertTrue(result.spanStyles.any { it.item.fontWeight == FontWeight.Bold })
        assertTrue(result.spanStyles.any { it.item.fontStyle == FontStyle.Italic })
        assertEquals(2, result.spanStyles.count { it.item.fontFamily == FontFamily.Monospace })
    }

    @Test fun nestedListsQuotesAndTablesKeepTheirStructure() {
        val result = renderLucidMarkdown("3. First\n   - Nested\n4. Next\n\n> Quote\n\n| A | B |\n| --- | --- |\n| one | two |\n| three | four |")
        assertEquals("3. First\n    • Nested\n4. Next\n\n│ Quote\n\nA  │  B\none  │  two\nthree  │  four", result.text)
    }

    @Test fun linksRequireHttpAndEmbeddedContentDoesNotLoad() {
        val result = renderLucidMarkdown("[web](https://example.com) [file](file:///etc/passwd) " +
            "[intent](intent://example.com) [userinfo](https://user@example.com) ![alt](https://example.com/image.png) <b>raw</b>")
        assertEquals("web file intent userinfo alt <b>raw</b>", result.text)
        assertEquals(listOf("https://example.com"),
            result.getLinkAnnotations(0, result.length).map { (it.item as LinkAnnotation.Url).url })
    }

    @Test fun streamedUnclosedFenceRemainsLiteralAndEntitiesCantReintroduceBidiOverrides() {
        val partial = renderLucidMarkdown("Start &#x202e;here\n\n```\n**still code**")
        assertEquals("Start here\n\n**still code**", partial.text)
        assertTrue(partial.spanStyles.any { it.item.fontFamily == FontFamily.Monospace })
    }

    @Test fun deeplyNestedMarkupFallsBackToSelectableSource() {
        val text = "> ".repeat(70) + "deep"
        assertEquals(text, renderLucidMarkdown(text).text)
    }
}
