package de.moritzrohleder.minecraftdiscordlink.restart;

import de.moritzrohleder.minecraftdiscordlink.Constants;
import de.moritzrohleder.minecraftdiscordlink.config.ConfigManager;
import de.moritzrohleder.minecraftdiscordlink.config.ModConfig;
import de.moritzrohleder.minecraftdiscordlink.linking.Linking.Reply;
import de.moritzrohleder.minecraftdiscordlink.moderation.Moderation;
import de.moritzrohleder.minecraftdiscordlink.moderation.ModerationAction;
import de.moritzrohleder.minecraftdiscordlink.text.Durations;
import de.moritzrohleder.minecraftdiscordlink.text.MinecraftText;
import de.moritzrohleder.minecraftdiscordlink.text.Placeholders;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Restarts with a countdown: regular ones from {@code restart.schedule} and one-time ones planned by a command.
 * {@link #tick()} runs every second on the server thread; it shows the countdown at {@code restart.warnings} in the
 * Minecraft chat, as title and in the chat channel, and stops the server when the time has come. The mod only stops
 * the server; the start script or the hosting panel starts it again.
 * <p>
 * A planned restart and a skipped regular restart are kept in memory only: after a restart they are over anyway.
 * Not thread-safe: all methods must be called on the server thread.
 */
public final class Restarts {

    /** Moderator of regular restarts in the moderation log. */
    private static final String SCHEDULE = Constants.MOD_NAME;
    /** Reason of regular restarts. */
    private static final String SCHEDULED_REASON = "Scheduled restart";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final MinecraftServer server;
    private final Moderation moderation;
    private final Consumer<String> discord;
    private final ZoneId zone;

    /** The restart planned by a command, empty if none. */
    private Optional<Planned> planned = Optional.empty();
    /** The regular restart that is skipped once, empty if none. */
    private Optional<Instant> skipped = Optional.empty();
    /** The restart the countdown was shown for, to start the countdown again when the next restart changes. */
    private Optional<Instant> counting = Optional.empty();
    /** The warnings already shown for {@link #counting}, in seconds before the restart. */
    private final Set<Long> shown = new HashSet<>();
    private boolean restarting;

    /**
     * Creates the restarts.
     *
     * @param server     the running server
     * @param moderation the moderation, for the log
     * @param discord    sends a text to the chat channel
     * @param zone       the time zone of the schedule, normally the server's
     */
    public Restarts(MinecraftServer server, Moderation moderation, Consumer<String> discord, ZoneId zone) {
        this.server = server;
        this.moderation = moderation;
        this.discord = discord;
        this.zone = zone;
    }

    /**
     * Shows the countdown and restarts the server when the time has come. Called every second.
     */
    public void tick() {
        if (restarting) {
            return;
        }
        Instant now = Instant.now();
        Optional<Next> next = next(now);
        if (next.isEmpty()) {
            counting = Optional.empty();
            shown.clear();
            return;
        }
        if (!counting.equals(Optional.of(next.get().time()))) {
            counting = Optional.of(next.get().time());
            shown.clear();
        }
        Duration left = Duration.between(now, next.get().time());
        if (left.isNegative() || left.isZero()) {
            restart(next.get());
            return;
        }
        // The shortest warning not shown yet that has been reached; longer ones are skipped when a restart is
        // planned shortly before it happens
        Optional<Duration> warning = config().warnings().stream()
                .filter(time -> left.compareTo(time) <= 0 && !shown.contains(time.toSeconds()))
                .min(Duration::compareTo);
        if (warning.isPresent()) {
            config().warnings().stream().filter(time -> time.compareTo(left) >= 0)
                    .forEach(time -> shown.add(time.toSeconds()));
            // A countdown starting late, e.g. a restart planned in 2 minutes, shows the actual time left
            announce(warning.get().minus(left).toSeconds() <= 1 ? warning.get() : rounded(left),
                    next.get().reason());
        }
    }

    /**
     * Plans a one-time restart, replacing one planned before.
     *
     * @param in        how long until the restart
     * @param reason    the reason, empty for a default
     * @param moderator who planned it
     * @return the result
     */
    public Reply planIn(Duration in, Optional<String> reason, String moderator) {
        Instant time = Instant.now().plus(in).truncatedTo(ChronoUnit.SECONDS);
        String text = reason.orElse("Restart");
        planned = Optional.of(new Planned(time, text, moderator));
        moderation.recordServerAction(ModerationAction.RESTART_PLANNED, moderator, Optional.of(time),
                Optional.of(text));
        return Reply.success("The server restarts in " + Durations.formatCountdown(in) + " (" + format(time) + "): "
                + text);
    }

    /**
     * Cancels the restart planned by a command.
     *
     * @param reason    the reason
     * @param moderator who cancelled it
     * @return the result
     */
    public Reply cancel(Optional<String> reason, String moderator) {
        if (planned.isEmpty()) {
            return Reply.error("No restart is planned by a command."
                    + nextScheduled(Instant.now()).map(time -> " Use skip for the regular restart at "
                    + format(time) + ".").orElse(""));
        }
        planned = Optional.empty();
        moderation.recordServerAction(ModerationAction.RESTART_CANCELLED, moderator, Optional.empty(), reason);
        announceCancelled();
        return Reply.success("The planned restart was cancelled.");
    }

    /**
     * Skips the next regular restart once.
     *
     * @param reason    the reason
     * @param moderator who skipped it
     * @return the result
     */
    public Reply skip(Optional<String> reason, String moderator) {
        Optional<Instant> next = nextScheduled(Instant.now());
        if (next.isEmpty()) {
            return Reply.error("No regular restart is coming up.");
        }
        skipped = next;
        moderation.recordServerAction(ModerationAction.RESTART_SKIPPED, moderator, Optional.empty(),
                Optional.of(reason.map(text -> text + " ").orElse("") + "(" + format(next.get()) + ")"));
        announceCancelled();
        return Reply.success("The regular restart at " + format(next.get()) + " is skipped."
                + nextScheduled(Instant.now()).map(time -> " The next one is at " + format(time) + ".").orElse(""));
    }

    /**
     * Describes the next restart.
     *
     * @return e.g. {@code The server restarts at 2026-11-17 04:00 (in 5h 12m): Scheduled restart}
     */
    public String status() {
        Instant now = Instant.now();
        Optional<Next> next = next(now);
        if (next.isEmpty()) {
            return "No restart is planned." + (config().enabled() ? "" : " Restarts are switched off.");
        }
        String text = "The server restarts at " + format(next.get().time()) + " (in "
                + Durations.formatCountdown(Duration.between(now, next.get().time())) + "): " + next.get().reason()
                + (next.get().moderator().equals(SCHEDULE) ? " (regular)" : " (planned by " + next.get().moderator()
                + ")");
        return skipped.filter(time -> time.isAfter(now)).map(time -> text + ". Skipped: the regular restart at "
                + format(time) + ".").orElse(text);
    }

    /**
     * Returns the time of the next restart, e.g. for the status message.
     *
     * @return the time, empty if none is coming up
     */
    public Optional<Instant> nextTime() {
        return next(Instant.now()).map(Next::time);
    }

    /**
     * Finds the next restart: the planned one or the next regular one that is not skipped, whichever comes first.
     *
     * @param now the current time
     * @return the next restart, empty if none, or if restarts are switched off
     */
    private Optional<Next> next(Instant now) {
        if (!config().enabled()) {
            return Optional.empty();
        }
        Optional<Next> regular = nextScheduled(now).map(time -> new Next(time, SCHEDULED_REASON, SCHEDULE));
        Optional<Next> command = planned.map(plan -> new Next(plan.time(), plan.reason(), plan.moderator()));
        if (command.isEmpty()) {
            return regular;
        }
        return regular.filter(time -> time.time().isBefore(command.get().time())).or(() -> command);
    }

    /**
     * Finds the next regular restart that is not skipped.
     *
     * @param now the current time
     * @return the time, empty if the schedule is empty
     */
    private Optional<Instant> nextScheduled(Instant now) {
        List<RestartSchedule.Entry> schedule = config().schedule();
        Optional<Instant> next = RestartSchedule.next(schedule, now.atZone(zone).minusSeconds(1))
                .map(ZonedDateTime::toInstant);
        if (next.isPresent() && next.equals(skipped)) {
            next = RestartSchedule.next(schedule, next.get().atZone(zone)).map(ZonedDateTime::toInstant);
        }
        return next;
    }

    /**
     * Shows the countdown in Minecraft and Discord.
     *
     * @param left   the time left, as configured
     * @param reason the reason of the restart
     */
    private void announce(Duration left, String reason) {
        ModConfig.Restart config = config();
        Map<String, String> values = Map.of("time", Durations.formatCountdown(left), "reason", reason);
        Component chat = MinecraftText.formatted(config.warning(), values);
        Optional<Component> title = config.title().isBlank() ? Optional.empty()
                : Optional.of(MinecraftText.formatted(config.title(), values));
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.sendSystemMessage(chat);
            title.ifPresent(text -> {
                player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 50, 10));
                player.connection.send(new ClientboundSetTitleTextPacket(text));
            });
        }
        Constants.LOG.info("Restart in {}: {}", values.get("time"), reason);
        discord.accept(Placeholders.resolve(config.discordWarning(), values));
    }

    /**
     * Tells players and Discord that a restart with a running countdown was cancelled.
     */
    private void announceCancelled() {
        if (shown.isEmpty()) {
            return;
        }
        shown.clear();
        counting = Optional.empty();
        ModConfig.Restart config = config();
        server.getPlayerList().broadcastSystemMessage(MinecraftText.formatted(config.cancelled(), Map.of()), false);
        discord.accept(config.discordCancelled());
    }

    /**
     * Restarts the server: logs it, kicks the players with the restart message and stops the server.
     *
     * @param next the restart
     */
    private void restart(Next next) {
        restarting = true;
        moderation.recordServerAction(ModerationAction.RESTART, next.moderator(), Optional.empty(),
                Optional.of(next.reason()));
        Component kick = MinecraftText.formatted(config().kick(), Map.of("reason", next.reason()));
        for (ServerPlayer player : List.copyOf(server.getPlayerList().getPlayers())) {
            player.connection.disconnect(kick);
        }
        server.halt(false);
    }

    /**
     * Rounds the time left for the countdown: to seconds below a minute, otherwise to minutes.
     *
     * @param left the time left
     * @return the rounded time
     */
    static Duration rounded(Duration left) {
        long seconds = Math.round(left.toMillis() / 1000.0);
        return seconds < 60 ? Duration.ofSeconds(seconds) : Duration.ofMinutes(Math.round(seconds / 60.0));
    }

    private String format(Instant time) {
        return TIME.format(time.atZone(zone));
    }

    private static ModConfig.Restart config() {
        return ConfigManager.get().restart();
    }

    /**
     * A restart planned by a command.
     *
     * @param time      when
     * @param reason    the reason
     * @param moderator who planned it
     */
    private record Planned(Instant time, String reason, String moderator) {
    }

    /**
     * The next restart.
     *
     * @param time      when
     * @param reason    the reason
     * @param moderator who planned it, the mod for regular restarts
     */
    private record Next(Instant time, String reason, String moderator) {
    }
}
