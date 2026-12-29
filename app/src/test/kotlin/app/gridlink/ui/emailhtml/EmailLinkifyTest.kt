package app.gridlink.ui.emailhtml

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What [linkifyHtml] turns into links, and (the important half) what it must leave alone: this
 * runs over a stranger's markup on every message.
 */
class EmailLinkifyTest {

    @Test fun bareUrlInPlainTextBecomesALink() {
        assertEquals(
            """<pre class="plain">See <a href="https://github.com/tatelink/gridlink-mail/releases/tag/v2.1.14">https://github.com/tatelink/gridlink-mail/releases/tag/v2.1.14</a> now</pre>""",
            linkifyHtml("""<pre class="plain">See https://github.com/tatelink/gridlink-mail/releases/tag/v2.1.14 now</pre>"""),
        )
    }

    @Test fun sentencePunctuationStaysOutside() {
        assertEquals(
            """Go to <a href="https://example.com/a">https://example.com/a</a>. Then (<a href="https://example.com/b">https://example.com/b</a>), done""",
            linkifyHtml("""Go to https://example.com/a. Then (https://example.com/b), done"""),
        )
    }

    @Test fun balancedParenthesisInsideTheUrlIsKept() {
        assertEquals(
            """<a href="https://en.wikipedia.org/wiki/Mail_(protocol)">https://en.wikipedia.org/wiki/Mail_(protocol)</a>""",
            linkifyHtml("""https://en.wikipedia.org/wiki/Mail_(protocol)"""),
        )
    }

    @Test fun escapedAmpersandIsPartOfTheUrl() {
        assertEquals(
            """<a href="https://x.example/?a=1&amp;b=2">https://x.example/?a=1&amp;b=2</a>""",
            linkifyHtml("""https://x.example/?a=1&amp;b=2"""),
        )
    }

    @Test fun wwwGetsHttps() {
        assertEquals(
            """visit <a href="https://www.gridlink.me">www.gridlink.me</a>""",
            linkifyHtml("""visit www.gridlink.me"""),
        )
    }

    @Test fun emailAddressBecomesMailto() {
        assertEquals(
            """write <a href="mailto:support@gridlink.me">support@gridlink.me</a>.""",
            linkifyHtml("""write support@gridlink.me."""),
        )
    }

    @Test fun existingLinksAreNotWrappedAgain() {
        val html = """<a href="https://a.example">https://a.example</a> and <a href="x">mail me@b.example</a>"""
        assertEquals(html, linkifyHtml(html))
    }

    @Test fun attributesAreNeverTouched() {
        val html = """<img src="https://cdn.example/p.png" alt="www.example.com"><div title="me@x.example">hi</div>"""
        assertEquals(html, linkifyHtml(html))
    }

    @Test fun styleAndScriptAreNeverTouched() {
        val html = """<style>@import url(https://f.example/a.css);</style><p>x</p>"""
        assertEquals(html, linkifyHtml(html))
    }

    @Test fun textAfterAnAnchorClosesIsLinkified() {
        assertEquals(
            """<a href="x">x</a> then <a href="https://y.example">https://y.example</a>""",
            linkifyHtml("""<a href="x">x</a> then https://y.example"""),
        )
    }

    @Test fun midWordSchemeIsNotALink() {
        assertEquals("foohttp://x.example", linkifyHtml("foohttp://x.example"))
    }

    @Test fun textWithNothingToLinkIsReturnedAsIs() {
        val html = "<p>Nothing here to link, just words.</p>"
        assertEquals(html, linkifyHtml(html))
    }
}
