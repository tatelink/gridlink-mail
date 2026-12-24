package app.gridlink.ui.gridlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * What [composeBodyWithSignature] promises. The append-only rule is the one worth pinning: the
 * composer's formatting marks are character ranges over this string, so a signature that ever
 * lands ahead of the body silently moves every bold and italic in the message.
 */
class GridlinkSignatureTest {

    @Test fun `a new message gets the delimiter and the signature`() {
        assertEquals(
            "\n\n-- \nTate",
            composeBodyWithSignature("", "Tate", isReply = false, onReplies = true, delimiter = true),
        )
    }

    @Test fun `no delimiter means the signature field is exactly what goes in`() {
        assertEquals(
            "\n\nTate",
            composeBodyWithSignature("", "Tate", isReply = false, onReplies = true, delimiter = false),
        )
    }

    @Test fun `the signature is APPENDED, never inserted ahead of the body`() {
        val seeded = composeBodyWithSignature(
            body = "See the attached invoice.",
            signature = "Tate",
            isReply = false,
            onReplies = true,
            delimiter = true,
        )
        assertEquals("See the attached invoice.\n\n-- \nTate", seeded)
    }

    @Test fun `a reply is skipped when replies are off`() {
        assertNull(
            composeBodyWithSignature("", "Tate", isReply = true, onReplies = false, delimiter = true),
        )
    }

    @Test fun `a reply is signed when replies are on`() {
        assertEquals(
            "\n\n-- \nTate",
            composeBodyWithSignature("", "Tate", isReply = true, onReplies = true, delimiter = true),
        )
    }

    @Test fun `the replies setting does not touch a new message`() {
        assertEquals(
            "\n\n-- \nTate",
            composeBodyWithSignature("", "Tate", isReply = false, onReplies = false, delimiter = true),
        )
    }

    @Test fun `a blank signature adds nothing at all`() {
        assertNull(composeBodyWithSignature("", "", isReply = false, onReplies = true, delimiter = true))
        assertNull(composeBodyWithSignature("", "   \n ", isReply = false, onReplies = true, delimiter = true))
    }

    @Test fun `surrounding whitespace in the stored signature is not carried into the body`() {
        assertEquals(
            "\n\n-- \nTate\nGridlink",
            composeBodyWithSignature(
                body = "",
                signature = "\n  Tate\nGridlink  \n",
                isReply = false,
                onReplies = true,
                delimiter = true,
            ),
        )
    }

    // ---- changing From swaps the signature ----

    private fun swap(body: String, seeded: String?, next: String, reply: Boolean = false, onReplies: Boolean = true) =
        gridlinkSwapSignature(body, seeded, next, isReply = reply, onReplies = onReplies, delimiter = true)

    @Test fun `changing From swaps an untouched signature for the new identity's`() {
        assertEquals("Hello\n\n-- \nSupport", swap("Hello\n\n-- \nTate", "Tate", "Support"))
    }

    @Test fun `a signature the user edited is theirs, and is left alone`() {
        assertNull(swap("Hello\n\n-- \nTate (mobile)", "Tate", "Support"))
    }

    @Test fun `moving to an identity with no signature drops the old block`() {
        assertEquals("Hello", swap("Hello\n\n-- \nTate", "Tate", ""))
    }

    @Test fun `moving from no signature to one appends it under the opening rules`() {
        assertEquals("Hello\n\n-- \nSupport", swap("Hello", null, "Support"))
        assertNull(swap("Hello", null, "Support", reply = true, onReplies = false))
    }

    // ---- rich HTML company signatures ----

    @Test fun `an identity with signatureHtml never appends stripped plain text into the editable body`() {
        assertNull(
            composeBodyWithSignature(
                body = "Quarterly update attached.",
                signature = "Brandon | Acme Corp",
                isReply = false,
                onReplies = true,
                delimiter = true,
                signatureHtml = "<table><tr><td><b>Brandon</b> | Acme Corp</td></tr></table>",
            ),
        )
        assertEquals("", gridlinkPlainSignatureForBody("Brandon", "<b>Brandon</b>"))
        assertEquals("Brandon", gridlinkPlainSignatureForBody("Brandon", "   "))
    }

    @Test fun `switching From plain to HTML strips the old plain signature tail`() {
        val nextPlain = gridlinkPlainSignatureForBody("Acme Corp", "<div><b>Acme Corp</b></div>")
        assertEquals(
            "Hello team",
            gridlinkSwapSignature(
                body = "Hello team\n\n-- \nTate",
                seeded = "Tate",
                next = nextPlain,
                isReply = false,
                onReplies = true,
                delimiter = true,
            ),
        )
    }

    @Test fun `composeHtmlSignatureBlock wraps markup with optional delimiter and respects replies and omit`() {
        val raw = "<table style=\"color:#0F172A\"><tr><td><b>Brandon</b></td></tr></table>"
        assertEquals(
            "<div class=\"gridlink_sig\">-- <br>$raw</div>",
            composeHtmlSignatureBlock(raw, isReply = false, onReplies = false, delimiter = true),
        )
        assertEquals(
            "<div class=\"gridlink_sig\">$raw</div>",
            composeHtmlSignatureBlock(raw, isReply = false, onReplies = false, delimiter = false),
        )
        assertNull(
            composeHtmlSignatureBlock(raw, isReply = true, onReplies = false, delimiter = true),
        )
        assertEquals(
            "<div class=\"gridlink_sig\">-- <br>$raw</div>",
            composeHtmlSignatureBlock(raw, isReply = true, onReplies = true, delimiter = true),
        )
        assertNull(
            composeHtmlSignatureBlock(raw, isReply = false, onReplies = true, delimiter = true, omitted = true),
        )
    }

    @Test fun `plainSignatureFromHtmlBlock preserves RFC 3676 delimiter trailing space`() {
        val withDelim = composeHtmlSignatureBlock(
            "<div><b>Brandon</b><br>Gridlink</div>",
            delimiter = true,
        )
        assertEquals("\n\n-- \nBrandon\nGridlink", plainSignatureFromHtmlBlock(withDelim))

        val withoutDelim = composeHtmlSignatureBlock(
            "<div><b>Brandon</b><br>Gridlink</div>",
            delimiter = false,
        )
        assertEquals("\n\nBrandon\nGridlink", plainSignatureFromHtmlBlock(withoutDelim))
    }

    @Test fun `extractSignatureDataImages promotes base64 logos to cid parts and keeps https URLs intact`() {
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val webpBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x01, 0x02)
        val pngB64 = Base64.getEncoder().encodeToString(pngBytes)
        val webpB64 = Base64.getEncoder().encodeToString(webpBytes)
        val html = """
            <div class="gridlink_sig">-- <br>
              <table><tr>
                <td><img alt="Logo" src="data:image/png;base64,$pngB64" width="120"></td>
                <td><img src='data:image/webp;base64,$webpB64'></td>
                <td><img src="data:image/png;base64,$pngB64"></td>
                <td><img src="https://cdn.gridlink.example/badge.png"></td>
              </tr></table>
            </div>
        """.trimIndent()

        val prepared = extractSignatureDataImages(html, token = "abc123def456")
        assertEquals(2, prepared.images.size)

        val first = prepared.images[0]
        assertEquals("glsig-abc123def456-1@gridlink", first.cid)
        assertEquals("image/png", first.mimeType)
        assertEquals("signature-1.png", first.fileName)
        assertArrayEquals(pngBytes, first.bytes)

        val second = prepared.images[1]
        assertEquals("glsig-abc123def456-2@gridlink", second.cid)
        assertEquals("image/webp", second.mimeType)
        assertEquals("signature-2.webp", second.fileName)
        assertArrayEquals(webpBytes, second.bytes)

        assertFalse(prepared.html.contains("data:image/"))
        assertTrue(prepared.html.contains("src=\"cid:glsig-abc123def456-1@gridlink\""))
        assertTrue(prepared.html.contains("src=\"cid:glsig-abc123def456-2@gridlink\""))
        assertTrue(prepared.html.contains("https://cdn.gridlink.example/badge.png"))
    }

    @Test fun `draft HTML round-trip splits nested-div signature block and preserves body formatting spans`() {
        val body = GridlinkBody(
            text = "Please review the Q4 numbers.",
            spans = listOf(GridlinkSpan(18, 20, GridlinkMark.BOLD)),
        )
        val rawBytes = byteArrayOf(1, 2, 3, 4)
        val dataUri = "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(rawBytes)}"
        val sigBlock = composeHtmlSignatureBlock(
            "<div style=\"display:flex\"><div><b>Brandon</b></div>" +
                "<div><img src=\"$dataUri\"></div></div>",
            delimiter = true,
        )!!
        val prepared = extractSignatureDataImages(sigBlock, token = "drafttoken12")
        val savedDraftHtml = appendHtmlSignature(formattedHtml(body), prepared.html)

        val (bodyHtmlOnly, extractedSig) = splitHtmlSignatureBlock(savedDraftHtml)
        assertNotNull(extractedSig)
        val parsedBody = parseFormattedHtml(bodyHtmlOnly)
        assertNotNull(parsedBody)
        assertEquals("Please review the Q4 numbers.", parsedBody!!.text)
        assertEquals(listOf(GridlinkSpan(18, 20, GridlinkMark.BOLD)), parsedBody.spans)

        val rehydrated = rehydrateSignatureCidImages(
            extractedSig!!,
            mapOf("glsig-drafttoken12-1@gridlink" to dataUri),
        )
        assertEquals(sigBlock, rehydrated)
    }

    @Test fun `buildHtmlSignaturePreviewDocument upgrades cleartext logo URLs and keeps data and https`() {
        val doc = buildHtmlSignaturePreviewDocument(
            "<div><img src=\"http://acme.example/logo.png\">" +
                "<img src=\"data:image/gif;base64,R0lGODlhAQABAAAAACw=\"></div>",
        )
        assertTrue(doc.contains("https://acme.example/logo.png"))
        assertTrue(doc.contains("data:image/gif;base64,R0lGODlhAQABAAAAACw="))
        assertTrue(doc.contains("img-src https: data: cid:;"))
    }
}
