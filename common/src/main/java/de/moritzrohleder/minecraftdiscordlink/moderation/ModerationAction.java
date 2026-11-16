package de.moritzrohleder.minecraftdiscordlink.moderation;

/**
 * Kinds of moderation actions in the moderation log.
 */
public enum ModerationAction {
    /** A player was kicked. */
    KICK("KICK", "Kicked"),
    /** All players, or all but the operators, were kicked; the target says how many. */
    KICK_ALL("KICK ALL", "Kicked"),
    /** A player was banned, permanently or temporarily. */
    BAN("BAN", "Banned"),
    /** The ban of a player who was already banned was replaced, e.g. with a new duration. */
    BAN_UPDATED("BAN UPDATED", "Ban updated:"),
    /** A player was muted for a time. */
    MUTE("MUTE", "Muted"),
    /** The mute of a player who was already muted was replaced. */
    MUTE_UPDATED("MUTE UPDATED", "Mute updated:"),
    /** A player's mute was lifted. */
    UNMUTE("UNMUTE", "Unmuted"),
    /** A mute ended. */
    MUTE_EXPIRED("MUTE EXPIRED", "Mute expired:"),
    /** A player's ban was lifted. */
    UNBAN("UNBAN", "Unbanned"),
    /** A temporary ban of a player or an IP address ended. */
    BAN_EXPIRED("BAN EXPIRED", "Ban expired:"),
    /** An IP address was banned. */
    IP_BAN("IP BAN", "Banned IP"),
    /** An IP address ban was lifted. */
    IP_UNBAN("IP UNBAN", "Unbanned IP"),
    /** A player was added to the vanilla whitelist. */
    WHITELIST_ADD("WHITELIST ADD", "Added to the whitelist:"),
    /** A player was removed from the vanilla whitelist. */
    WHITELIST_REMOVE("WHITELIST REMOVE", "Removed from the whitelist:"),
    /** The vanilla whitelist was switched on. */
    WHITELIST_ON("WHITELIST ON", "Whitelist switched on"),
    /** The vanilla whitelist was switched off. */
    WHITELIST_OFF("WHITELIST OFF", "Whitelist switched off"),
    /** A Discord role was added to the whitelist. */
    ROLE_WHITELIST_ADD("ROLE WHITELIST ADD", "Role added to the whitelist:"),
    /** A Discord role was removed from the whitelist. */
    ROLE_WHITELIST_REMOVE("ROLE WHITELIST REMOVE", "Role removed from the whitelist:"),
    /** The ban sync could not change the linked Discord account; moderators have to do it by hand. */
    SYNC_FAILED("SYNC FAILED", "Ban sync failed:"),
    /** The maintenance mode was switched on. */
    MAINTENANCE_ON("MAINTENANCE ON", "Maintenance mode switched on"),
    /** The maintenance mode was switched off. */
    MAINTENANCE_OFF("MAINTENANCE OFF", "Maintenance mode switched off"),
    /** A player was warned. */
    WARN("WARN", "Warned"),
    /** A warning was lifted; the entry refers to the warning. */
    UNWARN("UNWARN", "Warning lifted:"),
    /** A lifted or expired warning counts again; the entry refers to the warning. */
    WARN_REACTIVATED("WARN REACTIVATED", "Warning reactivated:"),
    /** The reason of an entry was changed; the entry refers to it and has the new reason. */
    CASE_UPDATED("CASE UPDATED", "Reason changed:"),
    /** A restart was planned by a command; the entry has its time. */
    RESTART_PLANNED("RESTART PLANNED", "Restart planned"),
    /** A planned restart was cancelled. */
    RESTART_CANCELLED("RESTART CANCELLED", "Restart cancelled"),
    /** The next regular restart is skipped once. */
    RESTART_SKIPPED("RESTART SKIPPED", "Regular restart skipped"),
    /** The server restarts now. */
    RESTART("RESTART", "Server restart"),
    /** A whitelist application was accepted; the target is the Minecraft name. */
    APPLICATION_ACCEPTED("APPLICATION ACCEPTED", "Application accepted:"),
    /** A whitelist application was denied; the target is the Minecraft name. */
    APPLICATION_DENIED("APPLICATION DENIED", "Application denied:");

    private final String label;
    private final String title;

    ModerationAction(String label, String title) {
        this.label = label;
        this.title = title;
    }

    /**
     * Returns the label in the moderation log file.
     *
     * @return e.g. {@code BAN}
     */
    public String label() {
        return label;
    }

    /**
     * Returns the start of a sentence describing the action, followed by its target if it has one.
     *
     * @return e.g. {@code Banned}
     */
    public String title() {
        return title;
    }

    /**
     * Checks whether the action has a duration: a ban, a mute or a planned restart.
     *
     * @return whether the log shows the duration
     */
    public boolean hasDuration() {
        return this == BAN || this == BAN_UPDATED || this == IP_BAN || this == MUTE || this == MUTE_UPDATED
                || this == RESTART_PLANNED;
    }

    /**
     * Checks whether the action has a target (a player, an IP address or a role).
     *
     * @return {@code false} for switching a whitelist or the maintenance mode on or off and for restarts
     */
    public boolean hasTarget() {
        return this != WHITELIST_ON && this != WHITELIST_OFF && this != MAINTENANCE_ON && this != MAINTENANCE_OFF
                && this != RESTART_PLANNED && this != RESTART_CANCELLED && this != RESTART_SKIPPED && this != RESTART;
    }
}
