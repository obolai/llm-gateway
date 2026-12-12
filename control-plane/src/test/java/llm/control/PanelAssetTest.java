package llm.control;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build-time gates on the panel shell. The page renders ledger values —
 * model aliases, provider strings, session ids — into a browser, so the
 * asset may only build DOM through createElement/textContent: string-built
 * HTML sinks are banned outright, and the scan is case-insensitive so a
 * renamed method or a comment cannot smuggle one past. It may also never
 * reference an absolute URL: the page talks to its own origin only, and a
 * CDN script on the token-gated admin surface would be a supply-chain hole.
 *
 * Self-check: planting the string "innerHTML" anywhere in
 * src/main/resources/panel/index.html must turn bansStringBuiltDomSinks red;
 * the same plant with "https://" must turn noAbsoluteUrls red.
 */
class PanelAssetTest {

    private static final int MAX_LINES = 800;

    private static String asset() {
        byte[] bytes;
        try {
            bytes = PanelAsset.load();
        } catch (Exception e) {
            throw new IllegalStateException("panel asset unreadable", e);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Test
    void loadsAsUtf8UnderTheLineBudget() {
        String page = asset();
        assertFalse(page.isBlank());
        // U+FFFD means the bytes were not valid UTF-8 somewhere.
        assertFalse(page.contains("�"), "asset is not valid UTF-8");
        assertTrue(page.lines().count() <= MAX_LINES,
                () -> page.lines().count() + " lines, budget is " + MAX_LINES);
        assertNotNull(page);
    }

    @Test
    void bansStringBuiltDomSinks() {
        String page = asset().toLowerCase();
        assertFalse(page.contains("innerhtml"), "string-built DOM sink in the panel asset");
        assertFalse(page.contains("outerhtml"), "string-built DOM sink in the panel asset");
        assertFalse(page.contains("insertadjacenthtml"), "string-built DOM sink in the panel asset");
        assertFalse(page.contains("document.write"), "string-built DOM sink in the panel asset");
    }

    @Test
    void noAbsoluteUrls() {
        String page = asset().toLowerCase();
        assertFalse(page.contains("http://"), "absolute URL in the panel asset");
        assertFalse(page.contains("https://"), "absolute URL in the panel asset");
    }
}
