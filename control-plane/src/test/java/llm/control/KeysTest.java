package llm.control;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeysTest {

    @Test
    void generatesSkPrefixedHexKeys() {
        String key = Keys.generate();
        assertTrue(key.startsWith("sk-llm-"), key);
        assertEquals(48, key.length() - "sk-llm-".length());
        assertTrue(key.substring("sk-llm-".length()).matches("[0-9a-f]{48}"), key);
    }

    @Test
    void generationIsRandom() {
        assertNotEquals(Keys.generate(), Keys.generate());
    }

    @Test
    void hashIsStableSha256() {
        // Vector: sha-256("sk-llm-test"); both control-plane and gateway must produce exactly this.
        assertEquals("1277d21348be4be916bd69aee9657b143f125d8f894ee260aec93433f66e4d76",
                Keys.hash("sk-llm-test"));
    }
}
