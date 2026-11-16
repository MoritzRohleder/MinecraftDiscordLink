package de.moritzrohleder.minecraftdiscordlink.moderation;

import de.moritzrohleder.minecraftdiscordlink.text.Durations;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.UUID;

/**
 * One entry of the moderation log.
 *
 * @param time      when the action happened
 * @param action    the kind of action
 * @param target    the player name, IP address or role, empty for switching a whitelist on or off
 * @param player    the UUID of the target player, if the target is a player
 * @param moderator who did it, e.g. {@code Discord @anedhel}, {@code Steve} or {@code Server}
 * @param until     when a temporary ban ends, empty otherwise
 * @param reason    the reason, empty if none was given
 * @param network   whether the action applies to all servers sharing the Discord server
 * @param linked    the Discord account linked to the target player, if any
 * @param id        the number of the entry in the moderation history, 0 before it is recorded
 * @param ref       the number of the entry this one refers to, e.g. the warning a revocation lifts; 0 if none
 */
public record ModerationEntry(Instant time, ModerationAction action, String target, Optional<UUID> player,
                              String moderator, Optional<Instant> until, Optional<String> reason, Network network,
                              Optional<LinkedAccount> linked, long id, long ref) {

    /**
     * Creates an entry that is not recorded yet.
     *
     * @param time      when the action happened
     * @param action    the kind of action
     * @param target    the player name, IP address or role
     * @param player    the UUID of the target player
     * @param moderator who did it
     * @param until     when a temporary ban or mute ends
     * @param reason    the reason
     * @param network   whether the action applies to all servers
     * @param linked    the Discord account linked to the target player
     */
    public ModerationEntry(Instant time, ModerationAction action, String target, Optional<UUID> player,
                           String moderator, Optional<Instant> until, Optional<String> reason, Network network,
                           Optional<LinkedAccount> linked) {
        this(time, action, target, player, moderator, until, reason, network, linked, 0, 0);
    }

    /**
     * Creates an entry without a linked Discord account.
     *
     * @param time      when the action happened
     * @param action    the kind of action
     * @param target    the player name, IP address or role
     * @param player    the UUID of the target player
     * @param moderator who did it
     * @param until     when a temporary ban or mute ends
     * @param reason    the reason
     * @param network   whether the action applies to all servers
     */
    public ModerationEntry(Instant time, ModerationAction action, String target, Optional<UUID> player,
                           String moderator, Optional<Instant> until, Optional<String> reason, Network network) {
        this(time, action, target, player, moderator, until, reason, network, Optional.empty(), 0, 0);
    }

    /**
     * Creates an entry of an action on this server only.
     *
     * @param time      when the action happened
     * @param action    the kind of action
     * @param target    the player name, IP address or role, empty for switching a whitelist on or off
     * @param player    the UUID of the target player, if the target is a player
     * @param moderator who did it
     * @param until     when a temporary ban ends, empty otherwise
     * @param reason    the reason, empty if none was given
     */
    public ModerationEntry(Instant time, ModerationAction action, String target, Optional<UUID> player,
                           String moderator, Optional<Instant> until, Optional<String> reason) {
        this(time, action, target, player, moderator, until, reason, Network.LOCAL, Optional.empty(), 0, 0);
    }

    /**
     * The Discord account linked to a player.
     *
     * @param id       the Discord user ID
     * @param username the username, empty if unknown (e.g. the member left the Discord server)
     */
    public record LinkedAccount(long id, Optional<String> username) {

        /**
         * Formats the account for the log file.
         *
         * @return e.g. {@code @anedhel}, or the ID if the username is unknown
         */
        public String label() {
            return username.map(name -> "@" + name).orElse(String.valueOf(id));
        }
    }

    /**
     * Whether a ban or unban applies to all servers sharing the Discord server.
     */
    public enum Network {
        /** Only this server. */
        LOCAL,
        /** All servers; made on this server, which tells the others through the moderation channel. */
        ALL_SERVERS,
        /** All servers; made on another server and received through the moderation channel. */
        RECEIVED
    }

    /** Format of times in the log file, in the server's time zone. */
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** Format of the end of a temporary ban, in the server's time zone. */
    private static final DateTimeFormatter UNTIL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    /** Shown instead of a missing reason. */
    public static final String NO_REASON = "no reason given";

    /**
     * Returns this entry with its number in the moderation history.
     *
     * @param id the number
     * @return the numbered entry
     */
    public ModerationEntry withId(long id) {
        return new ModerationEntry(time, action, target, player, moderator, until, reason, network, linked, id, ref);
    }

    /**
     * Returns this entry with a reference to another entry.
     *
     * @param referenced the number of the referenced entry
     * @return the changed entry
     */
    public ModerationEntry withRef(long referenced) {
        return new ModerationEntry(time, action, target, player, moderator, until, reason, network, linked, id,
                referenced);
    }

    /**
     * Returns this entry with another reason, e.g. after it was edited.
     *
     * @param newReason the new reason
     * @return the changed entry
     */
    public ModerationEntry withReason(Optional<String> newReason) {
        return new ModerationEntry(time, action, target, player, moderator, until, newReason, network, linked, id,
                ref);
    }

    /**
     * Describes the entry for the moderation history of a player, without number and time.
     *
     * @param zone the time zone of the server
     * @return e.g. {@code BAN · 7d (until 2026-11-06 15:40) · by Discord @anedhel · Griefing}
     */
    public String historyText(ZoneId zone) {
        StringBuilder text = new StringBuilder(action.label());
        if (ref > 0) {
            text.append(" #").append(ref);
        }
        if (action.hasDuration()) {
            text.append(" · ").append(durationText(zone));
        }
        if (network != Network.LOCAL) {
            text.append(" · all servers");
        }
        return text.append(" · by ").append(moderator).append(" · ").append(reason.orElse(NO_REASON)).toString();
    }

    /**
     * Formats a duration of less than a minute, e.g. of a restart planned in 40 seconds.
     *
     * @param end the end of the duration
     * @return e.g. {@code 40s}, empty for a minute or longer
     */
    private Optional<String> shortDuration(Instant end) {
        Duration exact = Duration.between(time, end);
        return exact.toSeconds() < 60 ? Optional.of(Math.max(0, exact.toSeconds()) + "s") : Optional.empty();
    }

    /**
     * Returns the duration of a temporary ban, rounded to minutes.
     *
     * @return the duration, empty if the ban is permanent or the action is no ban
     */
    public Optional<Duration> duration() {
        // Rounded, as the end of a ban is stored with seconds and the start is a little later than typed
        return until.map(end -> Duration.ofMinutes(Math.round(Duration.between(time, end).toSeconds() / 60.0)));
    }

    /**
     * Formats the line of the moderation log file, e.g.
     * {@code 2026-10-30 15:40:12 | #42 | BAN | Steve | by Discord @anedhel | 7d (until 2026-11-06 15:40) | Griefing}.
     * Permanent bans show {@code permanent}; actions without duration leave that column out, entries without number
     * the number.
     *
     * @param zone the time zone of the server
     * @return the line, without line break
     */
    public String toLogLine(ZoneId zone) {
        StringBuilder line = new StringBuilder(TIME.format(time.atZone(zone)));
        if (id > 0) {
            line.append(" | #").append(id);
        }
        line.append(" | ").append(action.label());
        if (action.hasTarget()) {
            line.append(" | ").append(target);
            linked.ifPresent(account -> line.append(" (").append(account.label()).append(')'));
        }
        if (ref > 0) {
            line.append(" | #").append(ref);
        }
        line.append(" | by ").append(moderator);
        if (action.hasDuration()) {
            line.append(" | ").append(durationText(zone));
        }
        if (network != Network.LOCAL) {
            line.append(" | all servers");
        }
        return line.append(" | ").append(reason.orElse(NO_REASON)).toString();
    }

    /**
     * Describes how long a ban or mute lasts.
     *
     * @param zone the time zone of the server
     * @return e.g. {@code 7d (until 2026-11-06 15:40)} or {@code permanent}
     */
    public String durationText(ZoneId zone) {
        return until.map(end -> shortDuration(end).orElseGet(() -> Durations.formatCompact(duration().orElseThrow()))
                + " (until "
                + UNTIL.format(end.atZone(zone)) + ")").orElse("permanent");
    }
}
