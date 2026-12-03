package com.tune2ai.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OcrTest {
    @Test
    public void aPageIsDrawnWithItsLongSideAtTheTarget() {
        // A4 in points is 595 x 842: the long side (height) becomes the target, the width keeps the proportion.
        float scale = Ocr.scale(595, 842, Ocr.TARGET_LONG_SIDE);
        assertEquals(Ocr.TARGET_LONG_SIDE, Math.round(842 * scale));
        assertEquals(1555, Math.round(595 * scale), 1);
        // A landscape page is scaled by its width.
        assertEquals(Ocr.TARGET_LONG_SIDE, Math.round(842 * Ocr.scale(842, 595, Ocr.TARGET_LONG_SIDE)));
    }

    @Test
    public void aPageWithNoSizeDoesNotDivideByZero() {
        assertTrue(Ocr.scale(0, 0, 2200) > 0);
    }

    @Test
    public void aBigPhotoIsDecodedSmallerButNeverBelowTheTarget() {
        // 4000 x 3000: halving once gives 2000 (< 2200), so no reduction; 8000 x 6000 can halve to 4000, not to 2000.
        assertEquals(1, Ocr.sampleSize(4000, 3000, 2200));
        assertEquals(2, Ocr.sampleSize(8000, 6000, 2200));
        assertEquals(4, Ocr.sampleSize(16000, 12000, 2200));
        assertEquals(1, Ocr.sampleSize(1000, 800, 2200));
    }

    @Test
    public void lowConfidenceIsAThresholdOnTesseractsScore() {
        assertTrue(Ocr.LOW_CONFIDENCE > 0 && Ocr.LOW_CONFIDENCE < 100);
    }
}
