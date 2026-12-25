package com.attendance.insightface;

import com.attendance.service.insightface.EmbeddingCodec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddingCodecTest {

    @Test
    void roundTripPreservesValues() {
        float[] original = {0.1f, -0.2f, 3.14159f, 0f, -42.5f, 1e-6f};
        byte[] bytes = EmbeddingCodec.toBytes(original);
        assertEquals(original.length * Float.BYTES, bytes.length);

        float[] restored = EmbeddingCodec.toFloats(bytes);
        assertArrayEquals(original, restored, 0f);
    }

    @Test
    void emptyAndNullAreHandled() {
        assertNull(EmbeddingCodec.toBytes(null));
        assertEquals(0, EmbeddingCodec.toFloats(null).length);
        assertEquals(0, EmbeddingCodec.toFloats(new byte[0]).length);
    }

    @Test
    void normalizeProducesUnitVector() {
        float[] v = {3f, 4f}; // length 5
        float[] n = EmbeddingCodec.normalize(v);
        double len = Math.sqrt((double) n[0] * n[0] + (double) n[1] * n[1]);
        assertEquals(1.0, len, 1e-6);
        assertEquals(0.6f, n[0], 1e-6);
        assertEquals(0.8f, n[1], 1e-6);
    }

    @Test
    void normalizeLeavesZeroVectorUnchanged() {
        float[] zero = {0f, 0f, 0f};
        float[] n = EmbeddingCodec.normalize(zero);
        assertArrayEquals(zero, n, 0f);
    }
}
