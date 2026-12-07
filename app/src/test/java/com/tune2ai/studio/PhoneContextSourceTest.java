package com.tune2ai.studio;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;

import org.junit.Test;

public class PhoneContextSourceTest {
    @Test
    public void searchTermsKeepNamesAndContentWords() {
        assertEquals(Arrays.asList("hdfc", "otp"), PhoneContextSource.searchTerms("what is my hdfc otp"));
        assertEquals(Collections.singletonList("ravi"), PhoneContextSource.searchTerms("what did ravi send me?"));
        assertEquals(Arrays.asList("amazon", "delivery"), PhoneContextSource.searchTerms("any sms from amazon about delivery"));
    }

    @Test
    public void genericQuestionsHaveNoTerms() {
        assertEquals(Collections.emptyList(), PhoneContextSource.searchTerms("show my latest messages"));
        assertEquals(Collections.emptyList(), PhoneContextSource.searchTerms("read my sms"));
    }

    @Test
    public void aPeriodInTheQuestionIsFoundByTheTimeParser() {
        com.tune2ai.sdk.services.ingest.TimeWindow w = com.tune2ai.sdk.services.ingest.TimeWindows.parse(
                "total spent for month of nov sms", System.currentTimeMillis(), java.time.ZoneId.systemDefault());
        org.junit.Assert.assertNotNull(w);
        org.junit.Assert.assertTrue(w.getFromMillis() < w.getToMillis());
    }
}
