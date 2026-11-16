package de.moritzrohleder.minecraftdiscordlink.restart;

import de.moritzrohleder.minecraftdiscordlink.text.Durations;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestartScheduleTest {

    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    /** A Monday. */
    private static final ZonedDateTime MONDAY_NOON = ZonedDateTime.of(2026, 11, 16, 12, 0, 0, 0, BERLIN);

    @Test
    void parsesEntries() {
        assertEquals(Optional.of(new RestartSchedule.Entry(Optional.empty(), LocalTime.of(4, 0))),
                RestartSchedule.parse("04:00"));
        assertEquals(Optional.of(new RestartSchedule.Entry(Optional.empty(), LocalTime.of(4, 30))),
                RestartSchedule.parse("4:30"));
        assertEquals(Optional.of(new RestartSchedule.Entry(Optional.of(DayOfWeek.THURSDAY), LocalTime.of(4, 0))),
                RestartSchedule.parse("thu 04:00"));
        assertEquals(Optional.of(new RestartSchedule.Entry(Optional.of(DayOfWeek.SUNDAY), LocalTime.of(23, 59))),
                RestartSchedule.parse(" Sunday 23:59 "));
        assertTrue(RestartSchedule.parse("25:00").isEmpty());
        assertTrue(RestartSchedule.parse("Funday 04:00").isEmpty());
        assertTrue(RestartSchedule.parse("04").isEmpty());
        assertEquals("Mon 04:00", RestartSchedule.parse("monday 4:00").orElseThrow().toString());
    }

    @Test
    void findsTheNextRestart() {
        RestartSchedule.Entry daily = RestartSchedule.parse("04:00").orElseThrow();
        RestartSchedule.Entry evening = RestartSchedule.parse("18:00").orElseThrow();
        RestartSchedule.Entry monday = RestartSchedule.parse("Mon 04:00").orElseThrow();
        RestartSchedule.Entry thursday = RestartSchedule.parse("Thu 04:00").orElseThrow();

        assertEquals(MONDAY_NOON.withHour(4).plusDays(1), RestartSchedule.next(List.of(daily), MONDAY_NOON)
                .orElseThrow());
        assertEquals(MONDAY_NOON.withHour(18), RestartSchedule.next(List.of(daily, evening), MONDAY_NOON)
                .orElseThrow());
        // Monday 04:00 has passed today: next Monday; Thursday comes first
        assertEquals(MONDAY_NOON.withHour(4).plusDays(7), RestartSchedule.next(List.of(monday), MONDAY_NOON)
                .orElseThrow());
        assertEquals(MONDAY_NOON.withHour(4).plusDays(3), RestartSchedule.next(List.of(monday, thursday),
                MONDAY_NOON).orElseThrow());
        // Exactly at the time: the next one
        assertEquals(MONDAY_NOON.plusDays(1), RestartSchedule.next(List.of(RestartSchedule.parse("12:00")
                .orElseThrow()), MONDAY_NOON).orElseThrow());
        assertTrue(RestartSchedule.next(List.of(), MONDAY_NOON).isEmpty());
    }

    @Test
    void parsesAndFormatsCountdowns() {
        assertEquals(Optional.of(Duration.ofSeconds(30)), Durations.parseWithSeconds("30s"));
        assertEquals(Optional.of(Duration.ofSeconds(90)), Durations.parseWithSeconds("1m30s"));
        assertEquals(Optional.of(Duration.ofMinutes(10)), Durations.parseWithSeconds("10M"));
        assertTrue(Durations.parseWithSeconds("0s").isEmpty());
        assertTrue(Durations.parseWithSeconds("s").isEmpty());
        assertEquals("30s", Durations.formatCountdown(Duration.ofSeconds(30)));
        assertEquals("10m", Durations.formatCountdown(Duration.ofMinutes(10)));
        assertEquals("1h 30m", Durations.formatCountdown(Duration.ofMinutes(90)));
        assertEquals(Duration.ofMinutes(2), Restarts.rounded(Duration.ofSeconds(119)));
        assertEquals(Duration.ofSeconds(45), Restarts.rounded(Duration.ofMillis(44_600)));
    }
}
