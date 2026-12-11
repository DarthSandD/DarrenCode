package com.vscodroid

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The first screen of every cold start, and the one that was blank.
 *
 * `WebView.loadData` does not load a document, it builds a `data:` URL out of one,
 * and an app targeting Q or later gets no escaping from the platform: the first
 * `#` ends the URL and the rest becomes a fragment. The placeholder opens with
 * `background:#1e1e1e`, so the WebView parsed an unterminated `<body` start tag,
 * dropped it at end of input and painted its own default white for the whole of
 * the server start, and again behind the Retry link.
 *
 * Two halves, because either one alone passes over the defect. [dataUrlSafe] can
 * be driven here; the call sites cannot, so they are read off the source the way
 * `SafFolderLogCallSiteTest` reads the same file. A helper nothing calls escapes
 * nothing.
 *
 * NEGATIVE CONTROL, measured rather than assumed:
 *  - dropping `.replace("#", "%23")` from [dataUrlSafe] reddens
 *    `the character that ends a data URL is encoded`.
 *  - swapping the two replacements so `#` is escaped before `%` reddens
 *    `a percent is encoded first, so an escape is not escaped twice`, and the case
 *    above it as well, since a bare `#` then comes out as `%2523`.
 *  - deleting `dataUrlSafe(` from either `loadData` call in MainActivity.kt
 *    reddens `every loading-page load goes through the escape`.
 */
class LoadingPlaceholderTest {

    private val source = SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES)

    @Test
    fun `the character that ends a data URL is encoded`() {
        assertEquals("%23", dataUrlSafe("#"))
        assertEquals("background:%231e1e1e;color:%23888", dataUrlSafe("background:#1e1e1e;color:#888"))
    }

    @Test
    fun `a percent is encoded first, so an escape is not escaped twice`() {
        // The ordering bug this is most likely to acquire, and it takes a subject
        // holding both characters to see: with "#" escaped first, the "%" of the
        // "%23" it just wrote is escaped again into "%2523", and the page shows
        // the three characters "%23" where a hash belonged. A subject with only
        // one of the two comes out the same either way, which is why the case
        // below cannot stand in for this one.
        assertEquals("%23%25", dataUrlSafe("#%"))
        assertEquals("width:50%25", dataUrlSafe("width:50%"))
    }

    @Test
    fun `markup with nothing to encode is returned unchanged`() {
        val plain = """<html><body><p>Starting server...</p></body></html>"""
        assertEquals(plain, dataUrlSafe(plain))
    }

    @Test
    fun `every loading-page load goes through the escape`() {
        // The setup one is what a launch shows; the retry one is what both error
        // pages' controls reach, and it is the copy a user sees only after
        // something has already gone wrong.
        val calls = SourceScan.withoutComments(source).lines().filter { line ->
            line.contains(".loadData(")
        }

        assertEquals(
            2, calls.size,
            "expected the loads in setupWebView and retryServerStart. If a call site was " +
                "added or removed, update this count and check the new one escapes its " +
                "content. A third one showing the loading page without also sending a " +
                "start is the shape that leaves a user on 'starting' with nothing to " +
                "press. Found: " + calls.map { it.trim() },
        )
        calls.forEach { line ->
            assertTrue(line.contains("dataUrlSafe(")) {
                "a loading page is handed to loadData raw, so everything from its first " +
                    "'#' is read as the URL fragment and the WebView shows a blank white " +
                    "screen for the whole server start. Found: ${line.trim()}"
            }
        }
    }

    @Test
    fun `the page still carries the colours that made it fail`() {
        // Without this the pair above can be satisfied by a placeholder with no
        // '#' left in it, which would be a different page rather than a fixed one:
        // the background is the whole point of showing it at all. The colour is
        // the one the workbench last painted, the window's before it ever has.
        val page = loadingPageHtml(0xFF1E1E1E.toInt(), "Starting server...", "DarrenCode")
        assertTrue(page.contains("background:#1e1e1e")) {
            "the loading page no longer sets the background it exists to show"
        }
        assertFalse(dataUrlSafe(page).contains("#")) { "the loading page reaches loadData with a '#' in it" }
    }

    /**
     * The sentence on it, and the one on the renderer-crash page, are resources.
     *
     * A literal written into Kotlin is the same in every locale for ever, and
     * these two were the only sentences the app showed that way: the first
     * screen of every cold start, and the page telling the user why the editor
     * stopped coming back. Both pages are assembled from markup in this file,
     * which is why the gate over widget calls never saw them.
     */
    @Test
    fun `the sentences on both placeholder pages come from the resource table`() {
        val code = SourceScan.withoutComments(source)
        val strings = File("src/main/res/values/strings.xml").readText()

        listOf("server_starting", "error_renderer_crash_loop").forEach { name ->
            assertTrue(strings.contains("<string name=\"$name\">")) {
                "strings.xml no longer defines $name, so the page interpolating it " +
                    "cannot be built"
            }
            assertTrue(code.contains("R.string.$name")) {
                "MainActivity.kt no longer reads R.string.$name; the sentence has gone " +
                    "back to being a literal, or the page has lost it"
            }
        }
        listOf("Starting server", "closed unexpectedly").forEach { words ->
            assertFalse(code.contains("\"$words") || code.contains(" $words")) {
                "'$words' is written into MainActivity.kt as a literal again, where no " +
                    "translation can reach it"
            }
        }
    }

    /**
     * The heading over that sentence is the app's own name, not a literal.
     *
     * It was the string "VSCodroid" written into the markup, which survived the
     * rename of every other surface: it is what a first-run setup shows, so the
     * old name was the first thing a new person saw. Driven, not read off the
     * source: a name passed through [loadingPageHtml] has to reach the page.
     */
    @Test
    fun `the heading on the loading page is the app name it is handed`() {
        val page = loadingPageHtml(0xFF1E1E1E.toInt(), "Starting server...", "Renamed")
        assertTrue("<h2 style=\"color:#ccc;\">Renamed</h2>" in page) {
            "the loading page does not show the name it was handed; found: " +
                Regex("<h2[^>]*>(.*?)</h2>").find(page)?.groupValues?.get(1)
        }
        assertFalse(page.contains("VSCodroid")) {
            "the loading page still carries the pre-rename name"
        }
        // The name is escaped like the sentence under it: [loadingPageHtml] splices
        // both into markup, and the same gate covers each.
        assertTrue(loadingPageHtml(0xFF1E1E1E.toInt(), "", "A & B").contains("A &amp; B</h2>")) {
            "the app name is spliced into the heading unescaped"
        }
    }

    /**
     * Both landing sites get the name from the resource table.
     *
     * The driven case above proves the argument reaches the page; this proves
     * anything actually passes `app_name` to it, which a default or a stale
     * literal at a call site would not.
     */
    @Test
    fun `every loading page is handed the app name from the resource table`() {
        // The two files that land one, each with the call site and the app name in
        // it: MainActivity.kt shows it while the server starts, and the WebView
        // client answers the offline copy. The declaration in MainActivityHelpers.kt
        // is not a landing site and is deliberately not in this list.
        val callers = listOf(
            "src/main/kotlin/com/vscodroid/MainActivity.kt",
            "src/main/kotlin/com/vscodroid/webview/VSCodroidWebViewClient.kt",
        )
        callers.forEach { name ->
            val lines = SourceScan.withoutComments(SourceScan.read(name)).lines()
                .filter { "loadingPageHtml(" in it && "internal fun" !in it }
            assertEquals(1, lines.size) { "$name has ${lines.size} landing sites" }
            assertTrue("getString(R.string.app_name)" in lines[0]) {
                "$name hands the loading page a literal or nothing rather than the " +
                    "app name; found: ${lines[0].trim()}"
            }
        }
    }
}
