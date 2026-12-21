package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.LocalDate;
import org.junit.Test;

public class ValleyTest {

    // Sunrise 08:00, sunset 16:00 (minutes of the day).
    private static final int RISE = 480, SET = 960;

    @Test
    public void phasesFollowTheSun() {
        assertEquals(Valley.Phase.NIGHT, Valley.phaseFor(0, RISE, SET));
        assertEquals(Valley.Phase.NIGHT, Valley.phaseFor(RISE - 41, RISE, SET));
        assertEquals(Valley.Phase.DAWN, Valley.phaseFor(RISE - 40, RISE, SET));
        assertEquals(Valley.Phase.DAWN, Valley.phaseFor(RISE + 49, RISE, SET));
        assertEquals(Valley.Phase.DAY, Valley.phaseFor(RISE + 50, RISE, SET));
        assertEquals(Valley.Phase.DAY, Valley.phaseFor(SET - 51, RISE, SET));
        assertEquals(Valley.Phase.DUSK, Valley.phaseFor(SET - 50, RISE, SET));
        assertEquals(Valley.Phase.DUSK, Valley.phaseFor(SET + 39, RISE, SET));
        assertEquals(Valley.Phase.NIGHT, Valley.phaseFor(SET + 40, RISE, SET));
    }

    @Test
    public void fixedTimesWithoutALocation() {
        assertEquals(Valley.Phase.NIGHT, Valley.phaseFor(6 * 60 + 19));
        assertEquals(Valley.Phase.DAWN, Valley.phaseFor(6 * 60 + 20));
        assertEquals(Valley.Phase.DAY, Valley.phaseFor(7 * 60 + 50));
        assertEquals(Valley.Phase.DUSK, Valley.phaseFor(18 * 60 + 10));
        assertEquals(Valley.Phase.NIGHT, Valley.phaseFor(19 * 60 + 40));
    }

    @Test
    public void festiveSeasonRunsFirstOfDecemberToSixthOfJanuary() {
        assertFalse(Valley.festive("auto", LocalDate.of(2026, 11, 30)));
        assertTrue(Valley.festive("auto", LocalDate.of(2026, 12, 1)));
        assertTrue(Valley.festive("auto", LocalDate.of(2027, 1, 6)));
        assertFalse(Valley.festive("auto", LocalDate.of(2027, 1, 7)));
        assertTrue(Valley.festive("on", LocalDate.of(2026, 7, 1)));
        assertFalse(Valley.festive("off", LocalDate.of(2026, 12, 25)));
    }
}
