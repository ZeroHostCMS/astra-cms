package io.astra.apps.stms;

import io.astra.spi.doc.DocValidationException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ValuesTest {

    @Test
    void aNumberIsFiniteHoweverItIsWritten() {
        assertEquals(2.5, Values.number("2,5", "demand_kg"));
        assertEquals(3, Values.number(3, "demand_kg"));
        for (Object v : List.of("NaN", "Infinity", "1e400", Double.NaN, Double.NEGATIVE_INFINITY, "heavy")) {
            assertThrows(DocValidationException.class, () -> Values.number(v, "demand_kg"), String.valueOf(v));
        }
    }
}
