package de.moritzrohleder.minecraftdiscordlink.restart;

import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The times of regular restarts from {@code restart.schedule}: every day at a time ({@code 04:00}) or on a weekday at
 * a time ({@code Mon 04:00}), in the server's time zone.
 */
public final class RestartSchedule {

    private static final Pattern ENTRY = Pattern.compile("(?:([A-Za-z]{3,9})\\s+)?(\\d{1,2}:\\d{2})");
    private static final Map<String, DayOfWeek> DAYS = Map.ofEntries(
            Map.entry("mon", DayOfWeek.MONDAY), Map.entry("monday", DayOfWeek.MONDAY),
            Map.entry("tue", DayOfWeek.TUESDAY), Map.entry("tuesday", DayOfWeek.TUESDAY),
            Map.entry("wed", DayOfWeek.WEDNESDAY), Map.entry("wednesday", DayOfWeek.WEDNESDAY),
            Map.entry("thu", DayOfWeek.THURSDAY), Map.entry("thursday", DayOfWeek.THURSDAY),
            Map.entry("fri", DayOfWeek.FRIDAY), Map.entry("friday", DayOfWeek.FRIDAY),
            Map.entry("sat", DayOfWeek.SATURDAY), Map.entry("saturday", DayOfWeek.SATURDAY),
            Map.entry("sun", DayOfWeek.SUNDAY), Map.entry("sunday", DayOfWeek.SUNDAY));

    private RestartSchedule() {
    }

    /**
     * Parses an entry of {@code restart.schedule}.
     *
     * @param text e.g. {@code 04:00} or {@code Mon 04:00} (case-insensitive, full day names work too)
     * @return the entry, empty if invalid
     */
    public static Optional<Entry> parse(String text) {
        Matcher matcher = ENTRY.matcher(text.strip());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        Optional<DayOfWeek> day = Optional.empty();
        if (matcher.group(1) != null) {
            DayOfWeek parsed = DAYS.get(matcher.group(1).toLowerCase(Locale.ROOT));
            if (parsed == null) {
                return Optional.empty();
            }
            day = Optional.of(parsed);
        }
        try {
            String time = matcher.group(2).length() == 4 ? "0" + matcher.group(2) : matcher.group(2);
            return Optional.of(new Entry(day, LocalTime.parse(time)));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }

    /**
     * Finds the next regular restart after a time.
     *
     * @param entries the schedule
     * @param after   the time; a restart exactly at this time does not count
     * @return the next restart, empty if the schedule is empty
     */
    public static Optional<ZonedDateTime> next(List<Entry> entries, ZonedDateTime after) {
        return entries.stream().map(entry -> entry.next(after)).min(Comparator.naturalOrder());
    }

    /**
     * An entry of the schedule.
     *
     * @param day  the weekday, empty for every day
     * @param time the time of day
     */
    public record Entry(Optional<DayOfWeek> day, LocalTime time) {

        /**
         * Finds the next time of this entry after a time.
         *
         * @param after the time; a restart exactly at this time does not count
         * @return the next time
         */
        ZonedDateTime next(ZonedDateTime after) {
            ZonedDateTime candidate = after.truncatedTo(ChronoUnit.DAYS).with(time);
            for (int i = 0; i < 8; i++) {
                ZonedDateTime day = after.toLocalDate().plusDays(i).atTime(time).atZone(after.getZone());
                if (day.isAfter(after) && this.day.map(weekday -> weekday == day.getDayOfWeek()).orElse(true)) {
                    return day;
                }
            }
            return candidate.plusWeeks(1);
        }

        @Override
        public String toString() {
            return day.map(weekday -> weekday.name().substring(0, 1) + weekday.name().substring(1, 3)
                    .toLowerCase(Locale.ROOT) + " ").orElse("") + time;
        }
    }
}
