package dev.shinsou.kmp.content.acquisition

import dev.shinsou.kmp.domain.content.RichAlign
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The CSS subset the rich reading reads (docs/architecture/0010 section 3.2): selectors, cascade and lengths. */
class RichCssTest {
    @Test
    fun selectorsOfTypeClassAndIdHaveTheirSpecificity() {
        assertEquals(1, parseSelector("p")!!.specificity)
        assertEquals(100, parseSelector(".a")!!.specificity)
        assertEquals(10_000, parseSelector("#a")!!.specificity)
        assertEquals(10_000 + 200 + 2, parseSelector("div#a.b.c p")!!.specificity)
        assertEquals(listOf(false, true), parseSelector("a b > c")!!.childCombinators)
        assertEquals(0, parseSelector("*")!!.specificity)
    }

    @Test
    fun selectorsOutsideTheSubsetAreDropped() {
        listOf("a[href]", "p:first-child", "p::before", "a + b", "a ~ b", "> a", "a >", "svg|a", "").forEach {
            assertNull(parseSelector(it), it)
        }
    }

    @Test
    fun aStylesheetGivesItsRulesImportsAndSkipsAtRules() {
        val sheet = parseStylesheet(
            "/* c */ @import url('base.css') print; @import \"more.css\"; @charset \"utf-8\"; p, .a{color:red;text-align:center} " +
                "@media screen{p{x:y}} @font-face{font-family:F;src:url(f.woff)} h1{font-size:2em !important}",
            firstOrder = 5,
        )
        assertEquals(listOf("base.css", "more.css"), sheet.imports)
        assertEquals(3, sheet.rules.size)
        assertEquals(listOf(5, 6, 7), sheet.rules.map { it.order })
        assertEquals(listOf("color", "text-align"), sheet.rules[0].declarations.map { it.property })
        assertTrue(sheet.rules[2].declarations.single().important)
        assertEquals("2em", sheet.rules[2].declarations.single().value)
    }

    @Test
    fun theIndexFindsMatchingRulesInTheOrderTheyWin() {
        val rules = parseStylesheet(".a{x:1}p{x:2}p.a{x:3}div p{x:4}#i{x:5}*{x:0}", 0).rules
        val index = CssRuleIndex(rules)
        val element = CssElement("p", "i", listOf("a"))
        val values = index.declarationsFor(element, listOf(CssElement("div", null, emptyList()))).normal.map { it.value }
        assertEquals(listOf("0", "2", "4", "1", "3", "5"), values)
        assertTrue(index.declarationsFor(CssElement("span", null, emptyList()), emptyList()).normal.map { it.value } == listOf("0"))
    }

    @Test
    fun lengthsAreReadInThousandths() {
        assertEquals(1500L to "em", parseCssLength("1.5em")!!.let { it.milli to it.unit })
        assertEquals(-250L to "em", parseCssLength("-.25em")!!.let { it.milli to it.unit })
        assertEquals(150_000L to "%", parseCssLength("150%")!!.let { it.milli to it.unit })
        assertEquals(0L to "px", parseCssLength("0")!!.let { it.milli to it.unit })
        assertNull(parseCssLength("auto"))
        assertNull(parseCssLength("calc(1px)"))
        assertEquals(125L, parseCssLength("2px")!!.toEmMilli())
        assertEquals(1000L, parseCssLength("12pt")!!.toEmMilli())
        assertNull(parseCssLength("50%")!!.toEmMilli())
        assertEquals(0, emToSteps(-5, 8))
        assertEquals(3, emToSteps(1_250, 8))
        assertEquals(8, emToSteps(100_000, 8))
    }

    @Test
    fun theStyleTakesWhatItReadsAndInheritsWhatInherits() {
        val style = CssStyle().applying(
            parseDeclarations("font-weight:600;-webkit-writing-mode:vertical-rl;text-indent:1em;margin-top:2em;font-size:200%;text-align:end"),
            1000,
        )
        assertTrue(style.bold)
        assertEquals(RichAlign.END, style.align)
        assertEquals(2, style.indentSteps)
        assertEquals(4, style.marginTopSteps)
        assertEquals(2000, style.scaleMilli)
        assertTrue(style.writingModeDeclared)
        val child = style.forChild()
        assertEquals(0, child.marginTopSteps)
        assertTrue(child.bold)
        assertEquals(2000, child.scaleMilli)
        assertNotNull(child.writingMode)
        assertEquals(false, child.writingModeDeclared)
        // Relative sizes count from the parent's, `rem` from the root's.
        assertEquals(3000, child.applying(parseDeclarations("font-size:1.5em"), 1000).scaleMilli)
        assertEquals(1500, child.applying(parseDeclarations("font-size:1.5rem"), 1000).scaleMilli)
        assertEquals(1000, child.applying(parseDeclarations("font-size:16px"), 1000).scaleMilli)
    }
}
