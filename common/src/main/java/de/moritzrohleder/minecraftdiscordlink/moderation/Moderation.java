package de.moritzrohleder.minecraftdiscordlink.moderation;

import com.mojang.authlib.GameProfile;
import de.moritzrohleder.minecraftdiscordlink.Constants;
import de.moritzrohleder.minecraftdiscordlink.config.ConfigManager;
import de.moritzrohleder.minecraftdiscordlink.config.ModConfig;
import de.moritzrohleder.minecraftdiscordlink.linking.Linking;
import de.moritzrohleder.minecraftdiscordlink.linking.Linking.Reply;
import de.moritzrohleder.minecraftdiscordlink.maintenance.Maintenance;
import de.moritzrohleder.minecraftdiscordlink.mixin.StoredUserEntryAccessor;
import de.moritzrohleder.minecraftdiscordlink.moderation.ModerationContext.Scope;
import de.moritzrohleder.minecraftdiscordlink.text.Durations;
import de.moritzrohleder.minecraftdiscordlink.text.Messages;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.BanListEntry;
import net.minecraft.server.players.IpBanList;
import net.minecraft.server.players.PlayerList;
import net.minecraft.server.players.StoredUserEntry;
import net.minecraft.server.players.StoredUserList;
import net.minecraft.server.players.UserBanList;
import net.minecraft.server.players.UserBanListEntry;
import net.minecraft.server.players.UserWhiteList;
import net.minecraft.server.players.UserWhiteListEntry;
import net.minecraft.world.level.GameRules;

import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The moderation of the server: kicks, bans and whitelist changes from the mod's commands, and the moderation log of
 * all such changes, whoever made them.
 * <p>
 * Bans and whitelist entries are the vanilla ones. Hooks on the vanilla lists report every change to
 * {@link #onAdded}, {@link #onRemoved} and {@link #onWhitelistSwitched}, which log it and start the ban sync. The
 * moderator and reason of a change come from the entry itself (bans) or from the {@link ModerationContext}.
 * <p>
 * All methods must be called on the server thread.
 */
public final class Moderation {

    /** Prefix of moderators from Discord, e.g. {@code Discord @anedhel}. */
    public static final String DISCORD_PREFIX = "Discord ";
    /** Answer when the config file could not be written. */
    private static final String CONFIG_ERROR =
            "The config file could not be changed. See the server log for details.";
    /** The longest mute: the longest timeout Discord allows. */
    public static final Duration MAX_MUTE = Duration.ofDays(28);
    /** Format of the end of a mute for the muted player, in the server's time zone. */
    private static final DateTimeFormatter MUTE_END = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    /** Marks the source of bans on all servers in {@code banned-players.json}. */
    public static final String ALL_SERVERS_SUFFIX = " (all servers)";
    /** Error when a ban on all servers is not possible. */
    private static final String NETWORK_UNAVAILABLE = "Bans on all servers need a server.name, a moderation "
            + "channel (moderation.channel_id) shared by all servers and a connected bot.";
    /** Reason of expired temporary bans in the moderation log. */
    private static final String EXPIRED_REASON = "Temporary ban expired";
    /** Shown as moderator when nobody is known, e.g. for changes by other mods. */
    private static final String UNKNOWN = "unknown";

    private final MinecraftServer server;
    private final ModerationLog log;
    private final MuteStore mutes;
    private final WarningStore warnings;
    private final Linking linking;
    private final Supplier<Optional<DiscordModeration>> discord;

    /**
     * Creates the moderation.
     *
     * @param server  the running server
     * @param log     the moderation log
     * @param mutes    the mutes
     * @param warnings the warnings
     * @param linking  the account linking, for the whitelist via Discord roles
     * @param discord  the Discord side, empty while the bot is not ready
     */
    public Moderation(MinecraftServer server, ModerationLog log, MuteStore mutes, WarningStore warnings,
                      Linking linking, Supplier<Optional<DiscordModeration>> discord) {
        this.server = server;
        this.log = log;
        this.mutes = mutes;
        this.warnings = warnings;
        this.linking = linking;
        this.discord = discord;
    }

    /**
     * Returns the moderation log.
     *
     * @return the moderation log
     */
    public ModerationLog log() {
        return log;
    }

    /**
     * Lists the moderation history of a player, newest first.
     *
     * @param player the player's UUID
     * @param name   the player's current name, for entries taken over from the log file without UUID
     * @return the entries
     */
    public List<ModerationEntry> history(UUID player, String name) {
        return log.history().of(player, name);
    }

    // ---- Actions ----

    /**
     * Kicks an online player.
     *
     * @param name   the player's name
     * @param reason the reason, shown to the player
     * @param scope  the moderator
     * @return the result
     */
    public Reply kick(String name, String reason, Scope scope) {
        ServerPlayer player = server.getPlayerList().getPlayerByName(name);
        if (player == null) {
            return Reply.error(name + " is not online.");
        }
        player.connection.disconnect(Component.literal(reason));
        record(ModerationAction.KICK, player.getGameProfile().getName(), Optional.of(player.getUUID()),
                scope.moderator(), Optional.empty(), Optional.of(reason));
        announce(scope, Component.translatable("commands.kick.success", player.getGameProfile().getName(), reason));
        return Reply.success("Kicked " + player.getGameProfile().getName() + ": " + reason);
    }

    /**
     * Kicks all online players, e.g. to empty the server. Operators stay unless included.
     *
     * @param reason            the reason, shown to the players
     * @param includeOperators  whether operators are kicked as well
     * @param scope             the moderator
     * @return the result
     */
    public Reply kickAll(String reason, boolean includeOperators, Scope scope) {
        List<ServerPlayer> players = List.copyOf(server.getPlayerList().getPlayers()).stream()
                .filter(player -> includeOperators || !server.getPlayerList().isOp(player.getGameProfile()))
                .toList();
        if (players.isEmpty()) {
            return Reply.error(includeOperators ? "Nobody is online." : "Nobody but operators is online.");
        }
        players.forEach(player -> player.connection.disconnect(Component.literal(reason)));
        String target = (includeOperators ? "all players" : "all players but operators") + " (" + players.size()
                + ")";
        record(ModerationAction.KICK_ALL, target, Optional.empty(), scope.moderator(), Optional.empty(),
                Optional.of(reason));
        announce(scope, Component.literal("Kicked " + target + ": " + reason));
        return Reply.success("Kicked " + target + ": " + reason);
    }

    /**
     * Bans a player. A player who is already banned gets the new ban instead, with the duration counted from now. An
     * online player is kicked with the vanilla ban message including the reason.
     *
     * @param profile  the player
     * @param reason   the reason
     * @param duration the duration of a temporary ban, empty for a permanent ban
     * @param scope    the moderator and the ban options
     * @return the result
     */
    public Reply ban(GameProfile profile, String reason, Optional<Duration> duration, Scope scope) {
        return banUntil(profile, reason, duration.map(length -> Instant.now().plus(length)), scope);
    }

    /**
     * Bans a player until a given time, see {@link #ban(GameProfile, String, Optional, Scope)}. Used for bans on all
     * servers received from another server, which keep the end the other server set.
     *
     * @param profile the player
     * @param reason  the reason
     * @param until   the end of a temporary ban, empty for a permanent ban
     * @param scope   the moderator and the ban options
     * @return the result
     */
    public Reply banUntil(GameProfile profile, String reason, Optional<Instant> until, Scope scope) {
        if (scope.network() == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        UserBanList bans = server.getPlayerList().getBans();
        boolean update = bans.isBanned(profile);
        Optional<Instant> end = until.map(time -> time.truncatedTo(ChronoUnit.SECONDS));
        UserBanListEntry ban = new UserBanListEntry(profile, null,
                scope.moderator() + (scope.allServers() ? ALL_SERVERS_SUFFIX : ""), end.map(Date::from).orElse(null),
                reason);
        ModerationContext.run(scope, () -> bans.add(ban));
        ServerPlayer online = server.getPlayerList().getPlayer(profile.getId());
        if (online != null) {
            online.connection.disconnect(banMessage(ban));
        }
        announce(scope, Component.translatable("commands.ban.success", profile.getName(), reason));
        String length = end.map(time -> " for " + Durations.formatCompact(Duration.between(Instant.now(), time)
                .plusSeconds(30))).orElse(" permanently");
        return Reply.success((update ? "Updated the ban of " + profile.getName() + ": now" + length
                : "Banned " + profile.getName() + length) + ": " + reason
                + (scope.allServers() ? " (on all servers)" : ""));
    }

    /**
     * Builds the message a banned player sees, as vanilla shows it on login: the reason and, for a temporary ban,
     * its end.
     *
     * @param ban the ban
     * @return the message
     */
    public static Component banMessage(UserBanListEntry ban) {
        MutableComponent message = Component.translatable("multiplayer.disconnect.banned.reason", ban.getReason());
        if (ban.getExpires() != null) {
            message.append(Component.translatable("multiplayer.disconnect.banned.expiration",
                    new SimpleDateFormat("yyyy-MM-dd 'at' HH:mm:ss z").format(ban.getExpires())));
        }
        return message;
    }

    /**
     * Mutes a player: the player cannot chat or send private messages until the mute ends. A player who is already
     * muted gets the new mute, counted from now.
     *
     * @param profile  the player
     * @param reason   the reason
     * @param duration how long, at most {@link #MAX_MUTE}
     * @param scope    the moderator and the options
     * @return the result
     */
    public Reply mute(GameProfile profile, String reason, Duration duration, Scope scope) {
        if (duration.compareTo(MAX_MUTE) > 0) {
            return Reply.error("A mute lasts at most 28 days, the longest timeout Discord allows.");
        }
        return muteUntil(profile, reason, Instant.now().plus(duration), scope);
    }

    /**
     * Mutes a player until a given time, see {@link #mute(GameProfile, String, Duration, Scope)}. Used for mutes
     * from Discord timeouts and from other servers, which keep their end.
     *
     * @param profile the player
     * @param reason  the reason
     * @param until   when the mute ends
     * @param scope   the moderator and the options
     * @return the result
     */
    public Reply muteUntil(GameProfile profile, String reason, Instant until, Scope scope) {
        if (scope.network() == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        Instant end = until.truncatedTo(ChronoUnit.SECONDS);
        boolean update = mutes.put(new MuteStore.Mute(profile.getId(), profile.getName(), end, reason,
                scope.moderator(), scope.network()));
        record(update ? ModerationAction.MUTE_UPDATED : ModerationAction.MUTE, profile.getName(),
                Optional.of(profile.getId()), scope.moderator(), Optional.of(end), Optional.of(reason),
                scope.network());
        if (!scope.fromSync()) {
            discord.get().ifPresent(bot -> bot.onMinecraftMute(profile.getId(), end, reason));
        }
        ServerPlayer online = server.getPlayerList().getPlayer(profile.getId());
        if (online != null) {
            mutedNotice(profile.getId()).ifPresent(online::sendSystemMessage);
        }
        announce(scope, Component.literal("Muted " + profile.getName() + ": " + reason));
        String length = " for " + Durations.formatCompact(Duration.between(Instant.now(), end).plusSeconds(30));
        return Reply.success((update ? "Updated the mute of " + profile.getName() + ": now" + length
                : "Muted " + profile.getName() + length) + ": " + reason
                + (scope.allServers() ? " (on all servers)" : ""));
    }

    /**
     * Lifts the mute of a player.
     *
     * @param profile the player
     * @param reason  the reason
     * @param scope   the moderator and the options
     * @return the result
     */
    public Reply unmute(GameProfile profile, String reason, Scope scope) {
        if (scope.network() == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        if (mutes.remove(profile.getId()).isEmpty()) {
            return Reply.error(profile.getName() + " is not muted.");
        }
        record(ModerationAction.UNMUTE, profile.getName(), Optional.of(profile.getId()), scope.moderator(),
                Optional.empty(), scope.reason(), scope.network());
        if (!scope.fromSync()) {
            discord.get().ifPresent(bot -> bot.onMinecraftUnmute(profile.getId()));
        }
        announce(scope, Component.literal("Unmuted " + profile.getName()));
        return Reply.success("Unmuted " + profile.getName() + ": " + reason
                + (scope.allServers() ? " (on all servers)" : ""));
    }

    /**
     * Lists the muted players.
     *
     * @return the mutes, sorted by name
     */
    public List<MuteStore.Mute> mutes() {
        return mutes.all();
    }

    /**
     * Checks whether a player is muted.
     *
     * @param player the player's UUID
     * @return whether the player is muted now
     */
    public boolean isMuted(UUID player) {
        return mutes.get(player, Instant.now()).isPresent();
    }

    /**
     * Returns the note a muted player sees when trying to write.
     *
     * @param player the player's UUID
     * @return the note, empty if the player is not muted
     */
    public Optional<Component> mutedNotice(UUID player) {
        return mutes.get(player, Instant.now()).map(mute -> Messages.minecraft(ModConfig.Messages::muted, Map.of(
                "until", MUTE_END.format(mute.until().atZone(ZoneId.systemDefault())),
                "reason", mute.reason())));
    }

    /**
     * Removes mutes that have ended and logs them. Discord ends its timeouts itself.
     */
    public void removeExpiredMutes() {
        for (MuteStore.Mute mute : mutes.removeExpired(Instant.now())) {
            // A mute on all servers ends everywhere at once; only the server that made it reports it
            record(ModerationAction.MUTE_EXPIRED, mute.name(), Optional.of(mute.player()), Constants.MOD_NAME,
                    Optional.empty(), Optional.of("Mute expired"), mute.network());
        }
    }

    /**
     * Lifts the ban of a player.
     *
     * @param profile the player
     * @param reason  the reason
     * @param scope   the moderator
     * @return the result
     */
    public Reply unban(GameProfile profile, String reason, Scope scope) {
        if (scope.network() == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        UserBanList bans = server.getPlayerList().getBans();
        if (!bans.isBanned(profile)) {
            return Reply.error(profile.getName() + " is not banned.");
        }
        ModerationContext.run(scope, () -> bans.remove(profile));
        announce(scope, Component.translatable("commands.pardon.success", profile.getName()));
        return Reply.success("Unbanned " + profile.getName() + ": " + reason
                + (scope.allServers() ? " (on all servers)" : ""));
    }

    /**
     * Adds a player to the vanilla whitelist, also while it is switched off.
     *
     * @param profile the player
     * @param scope   the moderator and the optional reason
     * @return the result, mentioning if the whitelist is off
     */
    public Reply whitelistAdd(GameProfile profile, Scope scope) {
        PlayerList players = server.getPlayerList();
        if (players.getWhiteList().isWhiteListed(profile)) {
            return Reply.error(profile.getName() + " is already whitelisted.");
        }
        ModerationContext.run(scope, () -> players.getWhiteList().add(new UserWhiteListEntry(profile)));
        announce(scope, Component.translatable("commands.whitelist.add.success", profile.getName()));
        return Reply.success("Added " + profile.getName() + " to the whitelist."
                + (players.isUsingWhitelist() ? "" : " Note: the whitelist is off."));
    }

    /**
     * Removes a player from the vanilla whitelist. Online players who are no longer whitelisted are kicked if the
     * server enforces the whitelist.
     *
     * @param profile the player
     * @param scope   the moderator and the optional reason
     * @return the result
     */
    public Reply whitelistRemove(GameProfile profile, Scope scope) {
        PlayerList players = server.getPlayerList();
        if (!players.getWhiteList().isWhiteListed(profile)) {
            return Reply.error(profile.getName() + " is not whitelisted.");
        }
        ModerationContext.run(scope, () -> players.getWhiteList().remove(profile));
        announce(scope, Component.translatable("commands.whitelist.remove.success", profile.getName()));
        server.kickUnlistedPlayers(server.createCommandSourceStack());
        return Reply.success("Removed " + profile.getName() + " from the whitelist.");
    }

    /**
     * Switches the vanilla whitelist on or off. Switching it on kicks online players who are not whitelisted if the
     * server enforces the whitelist.
     *
     * @param on    whether to switch it on
     * @param scope the moderator and the reason
     * @return the result
     */
    public Reply whitelistSwitch(boolean on, Scope scope) {
        PlayerList players = server.getPlayerList();
        if (players.isUsingWhitelist() == on) {
            return Reply.error("The whitelist is already " + (on ? "on." : "off."));
        }
        ModerationContext.run(scope, () -> players.setUsingWhiteList(on));
        announce(scope, Component.translatable(on ? "commands.whitelist.enabled" : "commands.whitelist.disabled"));
        if (on) {
            server.kickUnlistedPlayers(server.createCommandSourceStack());
        }
        return Reply.success("The whitelist is now " + (on ? "on." : "off."));
    }

    /**
     * Adds a role to the whitelist by writing the config file: linked members with the role may join while the
     * whitelist is on.
     *
     * @param roleId the role
     * @param scope  the moderator and the optional reason
     * @return the result
     */
    public Reply roleWhitelistAdd(long roleId, Scope scope) {
        ModConfig.Whitelist current = ConfigManager.get().whitelist();
        if (current.roleIds().contains(roleId)) {
            return Reply.error("The role " + roleLabel(roleId) + " is already whitelisted.");
        }
        List<Long> roles = new ArrayList<>(current.roleIds());
        roles.add(roleId);
        if (!ConfigManager.updateWhitelist(roles)) {
            return Reply.error(CONFIG_ERROR);
        }
        record(ModerationAction.ROLE_WHITELIST_ADD, roleLabel(roleId), Optional.empty(), scope.moderator(),
                Optional.empty(), scope.reason());
        return Reply.success("Added the role " + roleLabel(roleId) + " to the whitelist." + whitelistNote(current));
    }

    /**
     * Removes a role from the whitelist by writing the config file. Online players who lose access are kicked.
     *
     * @param roleId the role
     * @param scope  the moderator and the optional reason
     * @return the result
     */
    public Reply roleWhitelistRemove(long roleId, Scope scope) {
        ModConfig.Whitelist current = ConfigManager.get().whitelist();
        if (!current.roleIds().contains(roleId)) {
            return Reply.error("The role " + roleLabel(roleId) + " is not whitelisted.");
        }
        List<Long> roles = new ArrayList<>(current.roleIds());
        roles.remove(roleId);
        if (!ConfigManager.updateWhitelist(roles)) {
            return Reply.error(CONFIG_ERROR);
        }
        record(ModerationAction.ROLE_WHITELIST_REMOVE, roleLabel(roleId), Optional.empty(), scope.moderator(),
                Optional.empty(), scope.reason());
        linking.recheckAll();
        return Reply.success("Removed the role " + roleLabel(roleId) + " from the whitelist."
                + whitelistNote(current));
    }

    /**
     * Notes why whitelisted roles currently have no effect.
     *
     * @param whitelist the role settings
     * @return the note with a leading space, empty if the roles are in effect
     */
    private String whitelistNote(ModConfig.Whitelist whitelist) {
        if (!whitelist.enabled()) {
            return " Note: whitelisting by roles is switched off in the config (whitelist.enabled).";
        }
        return server.getPlayerList().isUsingWhitelist() ? "" : " Note: the whitelist is off.";
    }

    /**
     * Lists the banned players.
     *
     * @return the bans, sorted by name
     */
    public List<Ban> bans() {
        return server.getPlayerList().getBans().getEntries().stream()
                .map(entry -> {
                    GameProfile profile =
                            (GameProfile) ((StoredUserEntryAccessor) entry).minecraftdiscordlink$getUser();
                    return new Ban(profile == null ? UNKNOWN : profile.getName(), entry.getSource(),
                            Optional.ofNullable(entry.getExpires()).map(Date::toInstant), entry.getReason());
                })
                .sorted(Comparator.comparing(Ban::player, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * Lists the players on the vanilla whitelist.
     *
     * @return the names, sorted
     */
    public List<String> whitelisted() {
        return List.of(server.getPlayerList().getWhiteList().getUserList()).stream()
                .sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    /**
     * Checks whether the vanilla whitelist is on.
     *
     * @return whether the vanilla whitelist is on
     */
    public boolean whitelistOn() {
        return server.getPlayerList().isUsingWhitelist();
    }

    /**
     * Describes a role for answers and the log: its name and ID.
     *
     * @param roleId the role ID
     * @return e.g. {@code @Members (123456789012345678)}
     */
    public String roleLabel(long roleId) {
        return discord.get().flatMap(bot -> bot.roleName(roleId)).map(name -> "@" + name + " (" + roleId + ")")
                .orElse(String.valueOf(roleId));
    }

    /**
     * Removes expired temporary bans of players and IP addresses. Called regularly, on server start and before
     * login checks, as Minecraft itself only removes them silently.
     */
    public void removeExpiredBans() {
        removeExpired(server.getPlayerList().getBans());
        removeExpired(server.getPlayerList().getIpBans());
    }

    /**
     * Removes the expired entries of a ban list. The removal is logged by {@link #onRemoved}.
     *
     * @param list the ban list
     * @param <K>  the type of the banned users
     * @param <V>  the type of the entries
     */
    @SuppressWarnings("unchecked")
    private <K, V extends BanListEntry<K>> void removeExpired(StoredUserList<K, V> list) {
        Date now = new Date();
        List<K> expired = list.getEntries().stream()
                .filter(entry -> entry.getExpires() != null && entry.getExpires().before(now))
                .map(entry -> (K) ((StoredUserEntryAccessor) entry).minecraftdiscordlink$getUser())
                .filter(user -> user != null)
                .toList();
        expired.forEach(list::remove);
    }

    /**
     * Switches the maintenance mode and logs it.
     *
     * @param maintenance the maintenance mode
     * @param on          whether to switch it on
     * @param persistent  whether it stays on after a restart, only used when switching it on
     * @param scope       the moderator and the optional reason
     * @return the result
     */
    public Reply maintenance(Maintenance maintenance, boolean on, boolean persistent, Scope scope) {
        Reply reply = on ? maintenance.enable(persistent, scope) : maintenance.disable();
        if (reply.success()) {
            record(on ? ModerationAction.MAINTENANCE_ON : ModerationAction.MAINTENANCE_OFF, "", Optional.empty(),
                    scope.moderator(), Optional.empty(), scope.reason());
        }
        return reply;
    }

    // ---- Hooks ----

    /**
     * Called by a hook when an entry is added to a vanilla list: logs bans, IP bans and whitelist additions and
     * starts the ban sync.
     *
     * @param list     the list
     * @param entry    the new entry
     * @param replaces whether the entry replaces one of the same user, e.g. an updated ban
     */
    public void onAdded(StoredUserList<?, ?> list, StoredUserEntry<?> entry, boolean replaces) {
        Object user = ((StoredUserEntryAccessor) entry).minecraftdiscordlink$getUser();
        Optional<Scope> scope = ModerationContext.current();
        if (list instanceof UserBanList && entry instanceof UserBanListEntry ban
                && user instanceof GameProfile profile) {
            record(replaces ? ModerationAction.BAN_UPDATED : ModerationAction.BAN, profile.getName(),
                    Optional.of(profile.getId()), moderator(scope, ban),
                    Optional.ofNullable(ban.getExpires()).map(Date::toInstant), reason(ban.getReason()),
                    scope.map(Scope::network).orElse(ModerationEntry.Network.LOCAL));
            if (scope.map(Scope::fromSync).orElse(false)) {
                return;
            }
            boolean deleteMessages = scope.map(Scope::deleteMessages).orElse(false);
            if (!replaces) {
                discord.get().ifPresent(bot -> bot.onMinecraftBan(profile.getId(), ban.getReason(),
                        deleteMessages));
            }
        } else if (list instanceof IpBanList && entry instanceof BanListEntry<?> ban && user instanceof String ip) {
            record(ModerationAction.IP_BAN, ip, Optional.empty(), moderator(scope, ban),
                    Optional.ofNullable(ban.getExpires()).map(Date::toInstant), reason(ban.getReason()));
        } else if (list instanceof UserWhiteList && user instanceof GameProfile profile) {
            record(ModerationAction.WHITELIST_ADD, profile.getName(), Optional.of(profile.getId()),
                    moderator(scope), Optional.empty(), scope.flatMap(Scope::reason));
        }
    }

    /**
     * Called by a hook before an entry is removed from a vanilla list: logs unbans, expired bans and whitelist
     * removals and starts the ban sync.
     *
     * @param list  the list
     * @param entry the entry being removed
     */
    public void onRemoved(StoredUserList<?, ?> list, StoredUserEntry<?> entry) {
        Object user = ((StoredUserEntryAccessor) entry).minecraftdiscordlink$getUser();
        Optional<Scope> scope = ModerationContext.current();
        boolean expired = entry instanceof BanListEntry<?> ban && ban.getExpires() != null
                && ban.getExpires().before(new Date());
        if (list instanceof UserBanList && user instanceof GameProfile profile) {
            if (expired) {
                // Every server removes an expired ban on all servers itself; only the one that made it reports it
                record(ModerationAction.BAN_EXPIRED, profile.getName(), Optional.of(profile.getId()),
                        Constants.MOD_NAME, Optional.empty(), Optional.of(EXPIRED_REASON),
                        entry instanceof BanListEntry<?> ban ? network(ban) : ModerationEntry.Network.LOCAL);
            } else {
                record(ModerationAction.UNBAN, profile.getName(), Optional.of(profile.getId()), moderator(scope),
                        Optional.empty(), scope.flatMap(Scope::reason),
                        scope.map(Scope::network).orElse(ModerationEntry.Network.LOCAL));
            }
            if (scope.map(Scope::fromSync).orElse(false)) {
                return;
            }
            discord.get().ifPresent(bot -> bot.onMinecraftUnban(profile.getId()));
        } else if (list instanceof IpBanList && user instanceof String ip) {
            record(expired ? ModerationAction.BAN_EXPIRED : ModerationAction.IP_UNBAN, ip, Optional.empty(),
                    expired ? Constants.MOD_NAME : moderator(scope), Optional.empty(), expired
                            ? Optional.of(EXPIRED_REASON) : scope.flatMap(Scope::reason));
        } else if (list instanceof UserWhiteList && user instanceof GameProfile profile) {
            record(ModerationAction.WHITELIST_REMOVE, profile.getName(), Optional.of(profile.getId()),
                    moderator(scope), Optional.empty(), scope.flatMap(Scope::reason));
        }
    }

    /**
     * Called by a hook when the vanilla whitelist is switched on or off.
     *
     * @param on whether it is switched on
     */
    public void onWhitelistSwitched(boolean on) {
        Optional<Scope> scope = ModerationContext.current();
        record(on ? ModerationAction.WHITELIST_ON : ModerationAction.WHITELIST_OFF, "", Optional.empty(),
                moderator(scope), Optional.empty(), scope.flatMap(Scope::reason));
    }

    /**
     * Called by a hook when the vanilla {@code /kick} command kicks a player.
     *
     * @param moderator who ran the command
     * @param player    the kicked player
     * @param reason    the reason
     */
    public void onVanillaKick(String moderator, ServerPlayer player, String reason) {
        record(ModerationAction.KICK, player.getGameProfile().getName(), Optional.of(player.getUUID()), moderator,
                Optional.empty(), reason(reason));
    }

    /**
     * Logs that the ban sync could not change a Discord account, so moderators can do it by hand.
     *
     * @param player the player's name
     * @param uuid   the player's UUID
     * @param detail what failed and what to do
     */
    public void recordSyncFailure(String player, UUID uuid, String detail) {
        record(ModerationAction.SYNC_FAILED, player, Optional.of(uuid), Constants.MOD_NAME, Optional.empty(),
                Optional.of(detail));
    }

    /**
     * Accepts a whitelist application: adds the player to the vanilla whitelist and logs the decision. Linking the
     * accounts is done before by the caller. Must be called on the server thread.
     *
     * @param profile   the applicant's Minecraft player
     * @param moderator the staff member, e.g. {@code Discord @anedhel}
     * @return the result
     */
    public Reply acceptApplication(GameProfile profile, String moderator) {
        PlayerList players = server.getPlayerList();
        if (!players.getWhiteList().isWhiteListed(profile)) {
            whitelistAdd(profile, Scope.of(moderator, "Whitelist application accepted"));
        }
        record(ModerationAction.APPLICATION_ACCEPTED, profile.getName(), Optional.of(profile.getId()), moderator,
                Optional.empty(), Optional.empty());
        return Reply.success("Accepted the application of " + profile.getName() + ".");
    }

    /**
     * Logs that a whitelist application was denied.
     *
     * @param profile   the applicant's Minecraft player
     * @param moderator the staff member, e.g. {@code Discord @anedhel}
     * @param reason    the reason given to the applicant
     */
    public void denyApplication(GameProfile profile, String moderator, String reason) {
        record(ModerationAction.APPLICATION_DENIED, profile.getName(), Optional.of(profile.getId()), moderator,
                Optional.empty(), Optional.of(reason));
    }

    /**
     * Logs an action on the whole server, e.g. a planned restart.
     *
     * @param action    the kind of action, one without target
     * @param moderator who did it
     * @param until     when a planned restart happens
     * @param reason    the reason
     */
    public void recordServerAction(ModerationAction action, String moderator, Optional<Instant> until,
                                   Optional<String> reason) {
        record(action, "", Optional.empty(), moderator, until, reason);
    }

    // ---- Warnings and cases ----

    /**
     * Warns a player and gives the punishment of the strictest warning rule that applies. The player sees the
     * warning if online.
     *
     * @param profile the player
     * @param reason  the reason
     * @param scope   the moderator and whether the warning applies to all servers
     * @return the result, with the punishment if one was given
     */
    public Reply warn(GameProfile profile, String reason, Scope scope) {
        return warn(profile, reason, scope, Optional.empty(), 0);
    }

    /**
     * Applies a warning on all servers received from another server. The warning rules are not applied: the server
     * the warning was made on gives the punishment, on all servers.
     *
     * @param profile  the player
     * @param reason   the reason
     * @param scope    the moderator, with the server it was made on
     * @param origin   the server the warning was made on
     * @param originId the number of the warning there
     */
    public void receiveWarning(GameProfile profile, String reason, Scope scope, String origin, long originId) {
        if (warnings.received(origin, originId).isEmpty()) {
            warn(profile, reason, scope, Optional.of(origin), originId);
        }
    }

    private Reply warn(GameProfile profile, String reason, Scope scope, Optional<String> origin, long originId) {
        if (scope.network() == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        ModerationEntry entry = record(ModerationAction.WARN, profile.getName(), Optional.of(profile.getId()),
                scope.moderator(), Optional.empty(), Optional.of(reason), scope.network());
        WarningStore.Warning warning = new WarningStore.Warning(entry.id(), profile.getId(), profile.getName(),
                entry.time(), scope.moderator(), reason, scope.network(), false, Optional.empty(), origin, originId);
        warnings.add(warning);
        int active = activeWarnings(profile.getId()).size();
        ServerPlayer online = server.getPlayerList().getPlayer(profile.getId());
        if (online != null) {
            online.sendSystemMessage(Messages.minecraft(ModConfig.Messages::warned,
                    Map.of("reason", reason, "count", String.valueOf(active))));
        }
        announce(scope, Component.literal("Warned " + profile.getName() + ": " + reason));
        String punishment = scope.network() == ModerationEntry.Network.RECEIVED ? "" : punish(profile, warning);
        return Reply.success("Warned " + profile.getName() + " (#" + entry.id() + ", " + active + " active): "
                + reason + (scope.allServers() ? " (on all servers)" : "") + punishment);
    }

    /**
     * Lifts a warning: it no longer counts, but stays in the history. A warning on all servers made on this server
     * is lifted on all servers.
     *
     * @param id     the number of the warning
     * @param reason the reason
     * @param scope  the moderator
     * @return the result
     */
    public Reply unwarn(long id, String reason, Scope scope) {
        Optional<WarningStore.Warning> warning = warnings.get(id);
        if (warning.isEmpty()) {
            return Reply.error("#" + id + " is no warning.");
        }
        if (warning.get().lifted()) {
            return Reply.error("The warning #" + id + " is already lifted.");
        }
        ModerationEntry.Network network = networkOf(warning.get(), scope);
        if (network == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        warnings.replace(warning.get().asLifted());
        record(ModerationAction.UNWARN, warning.get().name(), Optional.of(warning.get().player()),
                scope.moderator(), Optional.empty(), Optional.of(reason), network, id);
        return Reply.success("Lifted the warning #" + id + " of " + warning.get().name() + ": " + reason
                + (network == ModerationEntry.Network.ALL_SERVERS ? " (on all servers)" : ""));
    }

    /**
     * Reactivates a lifted or expired warning: it counts again from now on, and the warning rules are applied.
     *
     * @param id     the number of the warning
     * @param reason the reason
     * @param scope  the moderator
     * @return the result, with the punishment if one was given
     */
    public Reply reactivateWarning(long id, String reason, Scope scope) {
        Optional<WarningStore.Warning> warning = warnings.get(id);
        if (warning.isEmpty()) {
            return Reply.error("#" + id + " is no warning.");
        }
        if (warning.get().status(Instant.now(), warningConfig().expireAfter()) == WarningStore.Status.ACTIVE) {
            return Reply.error("The warning #" + id + " counts already.");
        }
        ModerationEntry.Network network = networkOf(warning.get(), scope);
        if (network == ModerationEntry.Network.ALL_SERVERS && !networkReady()) {
            return Reply.error(NETWORK_UNAVAILABLE);
        }
        WarningStore.Warning reactivated = warning.get().reactivatedAt(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        warnings.replace(reactivated);
        record(ModerationAction.WARN_REACTIVATED, reactivated.name(), Optional.of(reactivated.player()),
                scope.moderator(), Optional.empty(), Optional.of(reason), network, id);
        String punishment = scope.network() == ModerationEntry.Network.RECEIVED ? ""
                : punish(new GameProfile(reactivated.player(), reactivated.name()), reactivated);
        return Reply.success("Reactivated the warning #" + id + " of " + reactivated.name() + ": " + reason
                + punishment);
    }

    /**
     * Lifts or reactivates a warning received from another server, see {@link #unwarn(long, String, Scope)}.
     *
     * @param origin     the server the warning was made on
     * @param originId   the number of the warning there
     * @param reactivate {@code true} to reactivate, {@code false} to lift
     * @param reason     the reason
     * @param scope      the moderator, with the server it was made on
     */
    public void receiveWarningChange(String origin, long originId, boolean reactivate, String reason, Scope scope) {
        warnings.received(origin, originId).ifPresent(warning -> {
            if (reactivate) {
                reactivateWarning(warning.id(), reason, scope);
            } else {
                unwarn(warning.id(), reason, scope);
            }
        });
    }

    /**
     * Changes the reason of a moderation log entry, e.g. of a warning. A ban or mute that is still active keeps the
     * reason it was given with.
     *
     * @param id     the number of the entry
     * @param reason the new reason
     * @param scope  the moderator
     * @return the result
     */
    public Reply changeReason(long id, String reason, Scope scope) {
        Optional<ModerationEntry> entry = log.history().get(id);
        if (entry.isEmpty()) {
            return Reply.error("There is no entry #" + id + ".");
        }
        log.history().replace(entry.get().withReason(Optional.of(reason)));
        warnings.get(id).ifPresent(warning -> warnings.replace(warning.withReason(reason)));
        record(ModerationAction.CASE_UPDATED, entry.get().target(), entry.get().player(), scope.moderator(),
                Optional.empty(), Optional.of(reason), ModerationEntry.Network.LOCAL, id);
        return Reply.success("Changed the reason of #" + id + " to: " + reason);
    }

    /**
     * Returns a moderation log entry.
     *
     * @param id the number of the entry
     * @return the entry, empty if there is none
     */
    public Optional<ModerationEntry> entry(long id) {
        return log.history().get(id);
    }

    /**
     * Returns the warning of a moderation log entry.
     *
     * @param id the number of the entry
     * @return the warning, empty if the entry is no warning
     */
    public Optional<WarningStore.Warning> warning(long id) {
        return warnings.get(id);
    }

    /**
     * Lists the warnings of a player, newest first, lifted and expired ones included.
     *
     * @param player the player's UUID
     * @return the warnings
     */
    public List<WarningStore.Warning> warnings(UUID player) {
        return warnings.of(player);
    }

    /**
     * Returns the state of a warning now.
     *
     * @param warning the warning
     * @return active, expired or lifted
     */
    public WarningStore.Status status(WarningStore.Warning warning) {
        return warning.status(Instant.now(), warningConfig().expireAfter());
    }

    /**
     * Lists the warnings of a player that count.
     *
     * @param player the player's UUID
     * @return the active warnings
     */
    private List<WarningStore.Warning> activeWarnings(UUID player) {
        return warnings.of(player).stream().filter(warning -> status(warning) == WarningStore.Status.ACTIVE).toList();
    }

    /**
     * Gives the punishment of the strictest warning rule that applies after a warning.
     *
     * @param profile the warned player
     * @param warning the new or reactivated warning
     * @return the punishment for the answer, e.g. {@code  → Muted for 1d}, empty if none
     */
    private String punish(GameProfile profile, WarningStore.Warning warning) {
        Instant now = Instant.now();
        List<Instant> active = activeWarnings(profile.getId()).stream().map(WarningStore.Warning::countsFrom)
                .toList();
        Optional<WarningRules.Match> match = WarningRules.evaluate(active, now, warningConfig().rules());
        if (match.isEmpty()) {
            return "";
        }
        ModConfig.WarningRule rule = match.get().rule();
        String reason = match.get().count() + " warnings"
                + rule.within().map(within -> " within " + Durations.formatCompact(within)).orElse("")
                + " (latest #" + warning.id() + ": " + warning.reason() + ")";
        Scope scope = new Scope(Constants.MOD_NAME, Optional.of(reason), false, false,
                warning.network() == ModerationEntry.Network.ALL_SERVERS && networkReady()
                        ? ModerationEntry.Network.ALL_SERVERS : ModerationEntry.Network.LOCAL);
        Reply result = switch (rule.action()) {
            case KICK -> kick(profile.getName(), reason, scope);
            case MUTE -> mute(profile, reason, rule.duration().orElse(MAX_MUTE), scope);
            case BAN -> ban(profile, reason, rule.duration(), scope);
        };
        return result.success() ? " → " + result.message()
                : " → no " + rule.action().name().toLowerCase(Locale.ROOT) + ": " + result.message();
    }

    /**
     * Determines whether a change of a warning applies to all servers: changes of a warning on all servers made on
     * this server do.
     *
     * @param warning the warning
     * @param scope   the scope of the change
     * @return the network of the change
     */
    private static ModerationEntry.Network networkOf(WarningStore.Warning warning, Scope scope) {
        if (scope.network() == ModerationEntry.Network.RECEIVED) {
            return ModerationEntry.Network.RECEIVED;
        }
        return warning.network() == ModerationEntry.Network.ALL_SERVERS ? ModerationEntry.Network.ALL_SERVERS
                : ModerationEntry.Network.LOCAL;
    }

    private static ModConfig.Warnings warningConfig() {
        return ConfigManager.get().moderation().warnings();
    }

    // ---- Helpers ----

    /**
     * Writes an entry to the moderation log.
     *
     * @param action    the kind of action
     * @param target    the player name, IP address or role
     * @param player    the target player's UUID
     * @param moderator who did it
     * @param until     the end of a temporary ban
     * @param reason    the reason
     */
    private void record(ModerationAction action, String target, Optional<UUID> player, String moderator,
                        Optional<Instant> until, Optional<String> reason) {
        record(action, target, player, moderator, until, reason, ModerationEntry.Network.LOCAL);
    }

    /**
     * Writes an entry to the moderation log.
     *
     * @param action    the kind of action
     * @param target    the player name, IP address or role
     * @param player    the target player's UUID
     * @param moderator who did it
     * @param until     the end of a temporary ban
     * @param reason    the reason
     * @param network   whether the action applies to all servers
     */
    private ModerationEntry record(ModerationAction action, String target, Optional<UUID> player, String moderator,
                                   Optional<Instant> until, Optional<String> reason,
                                   ModerationEntry.Network network) {
        return record(action, target, player, moderator, until, reason, network, 0);
    }

    /**
     * Writes an entry referring to another entry to the moderation log.
     *
     * @param action    the kind of action
     * @param target    the player name, IP address or role
     * @param player    the target player's UUID
     * @param moderator who did it
     * @param until     the end of a temporary ban
     * @param reason    the reason
     * @param network   whether the action applies to all servers
     * @param ref       the number of the referenced entry, 0 if none
     * @return the numbered entry
     */
    private ModerationEntry record(ModerationAction action, String target, Optional<UUID> player, String moderator,
                                   Optional<Instant> until, Optional<String> reason,
                                   ModerationEntry.Network network, long ref) {
        Optional<ModerationEntry.LinkedAccount> linked = player.flatMap(uuid -> {
            OptionalLong discordId = linking.links().discordId(uuid);
            return discordId.isEmpty() ? Optional.empty() : Optional.of(new ModerationEntry.LinkedAccount(
                    discordId.getAsLong(), discord.get().flatMap(bot -> bot.username(discordId.getAsLong()))));
        });
        return log.record(new ModerationEntry(Instant.now().truncatedTo(ChronoUnit.SECONDS), action, target, player,
                moderator, until, reason, network, linked).withRef(ref));
    }

    /**
     * Determines whether a stored ban applies to all servers, from its source.
     *
     * @param ban the ban
     * @return {@code LOCAL}, {@code ALL_SERVERS} for a ban made here or {@code RECEIVED} for one from another server
     */
    private static ModerationEntry.Network network(BanListEntry<?> ban) {
        if (!ban.getSource().endsWith(ALL_SERVERS_SUFFIX)) {
            return ModerationEntry.Network.LOCAL;
        }
        return ban.getSource().contains(VIA) ? ModerationEntry.Network.RECEIVED : ModerationEntry.Network.ALL_SERVERS;
    }

    /** Joins the moderator and the server a ban on all servers was made on. */
    public static final String VIA = " via ";

    /**
     * Checks whether bans on all servers can be sent to the other servers.
     *
     * @return whether the Discord side is ready for them
     */
    private boolean networkReady() {
        return discord.get().map(DiscordModeration::networkReady).orElse(false);
    }

    /**
     * Shows an action of a Discord moderator to the operators in Minecraft, like vanilla shows commands of other
     * operators: {@code [@anedhel: Banned Steve: Griefing]}. Actions from Minecraft commands are shown by the
     * commands themselves.
     *
     * @param scope   the moderator
     * @param message the vanilla message of the action
     */
    private void announce(Scope scope, Component message) {
        if (!scope.moderator().startsWith(DISCORD_PREFIX)
                || !server.getGameRules().getBoolean(GameRules.RULE_SENDCOMMANDFEEDBACK)) {
            return;
        }
        Component line = Component.translatable("chat.type.admin",
                        scope.moderator().substring(DISCORD_PREFIX.length()), message)
                .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (server.getPlayerList().isOp(player.getGameProfile())) {
                player.sendSystemMessage(line);
            }
        }
    }

    /**
     * Returns the moderator of the running action.
     *
     * @param scope the active scope
     * @return the moderator, or "unknown" outside of commands
     */
    private static String moderator(Optional<Scope> scope) {
        return scope.map(Scope::moderator).orElse(UNKNOWN);
    }

    /**
     * Returns the moderator of a ban: the moderator of the running command, otherwise the source stored in the ban
     * (e.g. for bans by other mods). Commands from the Discord console channel are stored as {@code Server}, but
     * logged with the Discord user.
     *
     * @param scope the active scope
     * @param ban   the ban entry
     * @return the moderator
     */
    private static String moderator(Optional<Scope> scope, BanListEntry<?> ban) {
        return scope.map(Scope::moderator).orElse(ban.getSource());
    }

    /**
     * Converts a reason of a vanilla entry for the log. The vanilla default reason ({@code Banned by an operator.})
     * counts as given, as it cannot be told apart from a typed one.
     *
     * @param reason the reason
     * @return the reason, empty if blank
     */
    private static Optional<String> reason(String reason) {
        return Optional.ofNullable(reason).map(String::strip).filter(text -> !text.isEmpty());
    }

    /**
     * A ban for the ban list.
     *
     * @param player the player's name
     * @param source who banned the player
     * @param until  when the ban ends, empty if permanent
     * @param reason the reason
     */
    public record Ban(String player, String source, Optional<Instant> until, String reason) {
    }
}
