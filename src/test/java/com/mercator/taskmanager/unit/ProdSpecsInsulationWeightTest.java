package com.mercator.taskmanager.unit;

import com.mercator.taskmanager.prod_specs.ProdSpecsCardParser;
import com.mercator.taskmanager.prod_specs.ProdSpecsCardPrompt;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Плотность утеплителя (insulation_weight) в признаках карточки: разбор ответа и промпт. */
class ProdSpecsInsulationWeightTest {

    private static Map<String, Object> parse(String insulationWeightJson) {
        return ProdSpecsCardParser.parse(
                "{\"garment_type\": \"куртка\", \"insulation_weight\": " + insulationWeightJson + "}");
    }

    @Test
    void weightIsReducedToInteger() {
        assertEquals("150", parse("\"150\"").get("insulation_weight"));
        assertEquals("150", parse("\"150 г/м²\"").get("insulation_weight"));
        assertEquals("150", parse("\"150г/м2\"").get("insulation_weight"));
        assertEquals("150", parse("\"плотность г/м2 150\"").get("insulation_weight"));
        assertEquals("200", parse("200").get("insulation_weight"));
        assertEquals("150", parse("150.0").get("insulation_weight"));
        assertEquals("100", parse("\"100-150\"").get("insulation_weight"));
        assertEquals("150", parse("\"2 слоя 150\"").get("insulation_weight"));
    }

    @Test
    void notAWeightBecomesNull() {
        for (String value : new String[] {"null", "\"нет\"", "\"5\"", "\"5000\"", "[]", "{}", "\"\""}) {
            assertNull(parse(value).get("insulation_weight"), value);
        }
    }

    @Test
    void fieldIsAlwaysPresent() {
        Map<String, Object> attrs = ProdSpecsCardParser.parse("{\"garment_type\": \"куртка\"}");

        assertTrue(attrs.containsKey("insulation_weight"));
        assertNull(attrs.get("insulation_weight"));
    }

    @Test
    void weightAloneIsEnoughToBeAnAttribute() {
        Map<String, Object> attrs = ProdSpecsCardParser.parse("{\"insulation_weight\": \"150\"}");

        assertEquals("150", attrs.get("insulation_weight"));
    }

    @Test
    void promptDescribesTheField() {
        assertTrue(ProdSpecsCardPrompt.SYSTEM_PROMPT.contains("insulation_weight"));
        assertEquals("v3", ProdSpecsCardPrompt.VERSION);
    }
}