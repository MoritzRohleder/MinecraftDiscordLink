package de.moritzrohleder.minecraftdiscordlink.discord;

import de.moritzrohleder.minecraftdiscordlink.Constants;
import de.moritzrohleder.minecraftdiscordlink.applications.ApplicationStore;
import de.moritzrohleder.minecraftdiscordlink.reports.ReportStore;
import de.moritzrohleder.minecraftdiscordlink.config.ConfigManager;
import de.moritzrohleder.minecraftdiscordlink.config.ModConfig;
import de.moritzrohleder.minecraftdiscordlink.console.ConsoleCapture;
import de.moritzrohleder.minecraftdiscordlink.data.StateStore;
import de.moritzrohleder.minecraftdiscordlink.linking.Linking;
import de.moritzrohleder.minecraftdiscordlink.maintenance.Maintenance;
import de.moritzrohleder.minecraftdiscordlink.moderation.DiscordModeration;
import de.moritzrohleder.minecraftdiscordlink.moderation.Moderation;
import de.moritzrohleder.minecraftdiscordlink.monitoring.ReportTracker;
import de.moritzrohleder.minecraftdiscordlink.notifications.NotificationEvent;
import de.moritzrohleder.minecraftdiscordlink.notifications.SubscriptionStore;
import de.moritzrohleder.minecraftdiscordlink.stats.PlayerStats;
import de.moritzrohleder.minecraftdiscordlink.text.DiscordText;
import de.moritzrohleder.minecraftdiscordlink.text.Messages;
import net.dv8tion.jda.api.EmbedBuilder;
import com.neovisionaries.ws.client.WebSocketFactory;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.channel.middleman.StandardGuildMessageChannel;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.exceptions.InvalidTokenException;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.CloseCode;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.internal.utils.JDALogger;
import net.minecraft.server.MinecraftServer;

import java.awt.Color;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Connection of the mod to Discord.
 * <p>
 * The bot connects in the background, so the server starts independently of Discord. Once both the bot is ready
 * and the server has started, the "Server started" message is sent and the status updates begin, no matter which
 * of the two happens first.
 * <p>
 * All Discord work runs on a single daemon thread owned by this class. The bot token is taken from the config at
 * construction and does not change until the next server start; the channels follow config reloads.
 */
public final class DiscordBot {

    /**
     * Gateway intents needed by the mod. Message Content and Server Members are privileged intents; Guild
     * Expressions provides the custom emojis, Guild Moderation the bans for the ban sync.
     */
    private static final EnumSet<GatewayIntent> INTENTS = EnumSet.of(
            GatewayIntent.GUILD_MESSAGES,
            GatewayIntent.MESSAGE_CONTENT,
            GatewayIntent.GUILD_MEMBERS,
            GatewayIntent.GUILD_EXPRESSIONS,
            GatewayIntent.DIRECT_MESSAGES,
            GatewayIntent.GUILD_MODERATION);

    /** Maximum time the server waits on shutdown for the "Server stopped" message and the disconnect. */
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
    /** Time of the shutdown kept for disconnecting from Discord. */
    private static final Duration DISCONNECT_RESERVE = Duration.ofMillis(500);


    private final String token;
    /** The chat channel; changed by a reload. */
    private volatile OptionalLong chatChannelId;
    /** The console channel; changed by a reload. */
    private volatile OptionalLong consoleChannelId;
    private final MinecraftServer server;
    private final Instant startTime;
    private final PlayerStats stats;
    private final Linking linking;
    private final StateStore state;
    private final Moderation moderation;
    private final Maintenance maintenance;
    private final ReportTracker report;
    private final SubscriptionStore subscriptions;
    private final ApplicationStore applicationStore;
    private final ReportStore reportStore;
    private final ScheduledExecutorService executor;

    /** The bot, set as soon as it is built. */
    private volatile JDA jda;
    /** The chat bridge, set once the bot is ready if the chat channel is available. */
    private volatile ChatBridge chatBridge;
    /** The console channel, set once the bot is ready if the console channel is available. */
    private volatile ConsoleChannel consoleChannel;
    /** The topic updater, set once the bot is ready and the server has started if the chat channel has a topic. */
    private volatile TopicUpdater topicUpdater;
    /** The Discord side of the linking, set once the bot is ready if one of the channels is available. */
    private volatile AccountLinking accountLinking;
    /** The slash commands, set once the bot is ready if one of the channels is available. */
    private volatile SlashCommands slashCommands;
    /** The notifications of subscribers, set once the bot is ready. */
    private volatile Notifications notifications;
    /** The monitoring channel, set once both the bot is ready and the server has started. */
    private volatile MonitoringChannel monitoring;
    /** The Discord server of the slash commands, roles and ban sync; set once, changes need a restart. */
    private volatile long featureGuildId;
    /** Bans on all servers, set once the bot is ready. */
    private volatile NetworkBans networkBans;
    /** The ban sync, set once the bot is ready if one of the channels is available. */
    private volatile BanSync banSync;
    /** The whitelist applications, set up with the guild features. */
    private volatile Applications applications;
    /** The reports, set up with the guild features. */
    private volatile Reports reports;
    /** Whether the bot is connected and ready. */
    private boolean ready;
    /** Whether the server has finished starting. */
    private boolean serverStarted;

    /**
     * Creates the bot without connecting yet, see {@link #connect()}.
     *
     * @param token         the bot token
     * @param config        the config at server start, for the first channel IDs
     * @param server        the starting server
     * @param startTime     when the server was started, for {@code {uptime}}
     * @param stats         the player statistics, for the unique player placeholders
     * @param linking       the account linking
     * @param state         the stored state of the mod
     * @param moderation    the moderation, for the moderation commands and the moderation channel
     * @param maintenance   the maintenance mode, for the topic and the bot status
     * @param report        the numbers of the daily report
     * @param subscriptions the subscriptions of the notifications
     * @param applications  the stored whitelist applications
     * @param reports       the stored reports
     */
    public DiscordBot(String token, ModConfig config, MinecraftServer server, Instant startTime, PlayerStats stats,
                      Linking linking, StateStore state, Moderation moderation, Maintenance maintenance,
                      ReportTracker report, SubscriptionStore subscriptions, ApplicationStore applications,
                      ReportStore reports) {
        this.token = token;
        this.chatChannelId = config.chat().channelId();
        this.consoleChannelId = config.console().channelId();
        this.server = server;
        this.startTime = startTime;
        this.stats = stats;
        this.linking = linking;
        this.state = state;
        this.moderation = moderation;
        this.maintenance = maintenance;
        this.report = report;
        this.subscriptions = subscriptions;
        this.applicationStore = applications;
        this.reportStore = reports;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, Constants.MOD_NAME + " Discord");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Connects to Discord in the background. Connection errors are logged; the mod stays inactive then.
     */
    public void connect() {
        executor.execute(() -> {
            try {
                // JDA cannot always detect SLF4J under the module system of Forge; Minecraft always provides it
                JDALogger.setFallbackLoggerEnabled(false);
                jda = JDABuilder.createLight(token, INTENTS)
                        // All members are cached to resolve mentions and roles by name
                        .setMemberCachePolicy(MemberCachePolicy.ALL)
                        .setChunkingFilter(ChunkingFilter.ALL)
                        .enableCache(CacheFlag.EMOJI)
                        .addEventListeners(new ShutdownReasonLogger())
                        .setWebsocketFactory(webSocketFactory())
                        .build();
                jda.awaitReady();
                setUpFeatures();
                onReady();
            } catch (InvalidTokenException e) {
                Constants.LOG.error("Discord rejected the bot token. Check 'discord.token' in the config.");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                Constants.LOG.error("Could not connect to Discord: {}", e.getMessage());
            }
        });
    }

    /**
     * Creates the factory for the gateway connection. HTTP requests of JDA use the JVM's proxy settings
     * automatically, the WebSocket library does not; so an HTTPS proxy configured with the system properties
     * {@code https.proxyHost} and {@code https.proxyPort} is applied to it as well.
     *
     * @return the WebSocket factory
     */
    private static WebSocketFactory webSocketFactory() {
        WebSocketFactory factory = new WebSocketFactory();
        String proxyHost = System.getProperty("https.proxyHost");
        if (proxyHost != null && !proxyHost.isBlank()) {
            factory.getProxySettings().setHost(proxyHost).setPort(Integer.getInteger("https.proxyPort", 443));
        }
        return factory;
    }

    /**
     * Called by the mod when the server has finished starting.
     */
    public synchronized void onServerStarted() {
        serverStarted = true;
        if (ready) {
            start();
        }
    }

    /**
     * Sets up the features once the bot is connected: checks the channels and starts the chat bridge, the console
     * channel, the account linking and the slash commands. Runs on the bot thread without holding the lock, as it
     * waits for Discord.
     */
    private void setUpFeatures() {
        Constants.LOG.info("Connected to Discord as {}", jda.getSelfUser().getName());
        checkChannel(chatChannelId, "chat channel", "chat bridge");
        checkChannel(consoleChannelId, "console channel", "console channel");
        setUpChat();
        setUpConsole();
        notifications = new Notifications(jda, subscriptions, linking.links());
        networkBans = new NetworkBans(jda, server, moderation, state);
        jda.addEventListener(networkBans);
        ModerationChannel moderationChannel = new ModerationChannel(jda);
        moderation.log().setListener(moderationChannel::send);
        setUpGuildFeatures();
    }

    /**
     * Sets up the chat bridge for the current chat channel, if it is available.
     */
    private void setUpChat() {
        chatChannel().ifPresent(channel -> {
            ChatBridge bridge = new ChatBridge(jda, channel, server, linking);
            bridge.setUpWebhook();
            jda.addEventListener(bridge);
            chatBridge = bridge;
        });
    }

    /**
     * Sets up the console channel for the current console channel ID, if it is available.
     */
    private void setUpConsole() {
        channel(consoleChannelId).ifPresent(channel -> {
            ConsoleChannel console = new ConsoleChannel(channel, server, executor);
            jda.addEventListener(console);
            console.start();
            consoleChannel = console;
        });
    }

    /**
     * Sets up the features that need the Discord server: account linking, slash commands and ban sync. The Discord
     * server is the one of the chat or console channel; without both these features stay inactive until a reload
     * configures a channel.
     */
    private void setUpGuildFeatures() {
        if (accountLinking != null) {
            return;
        }
        guild().ifPresent(guild -> {
            AccountLinking accounts = new AccountLinking(jda, guild, server, linking, state, executor);
            SlashCommands commands = new SlashCommands(guild, linking, server, startTime, stats, moderation,
                    subscriptions);
            BanSync sync = new BanSync(guild, server, linking.links(), executor, moderation);
            jda.addEventListener(accounts, commands, sync);
            sync.start();
            banSync = sync;
            commands.register();
            slashCommands = commands;
            accountLinking = accounts;
            featureGuildId = guild.getIdLong();
            accounts.apply();
            Applications apps = new Applications(jda, server, linking, moderation, applicationStore, accounts,
                    executor);
            jda.addEventListener(apps);
            applications = apps;
            apps.apply();
            Reports playerReports = new Reports(jda, server, linking, moderation, reportStore, executor);
            jda.addEventListener(playerReports);
            commands.setReports(playerReports);
            reports = playerReports;
        });
    }

    /**
     * Returns the Discord server of the mod: the server of the chat channel, otherwise of the console channel.
     *
     * @return the Discord server, empty if neither channel is available
     */
    private Optional<Guild> guild() {
        return chatChannel().or(() -> channel(consoleChannelId)).map(GuildMessageChannel::getGuild);
    }

    /**
     * Called on the bot thread once the bot is connected and its features are set up.
     */
    private synchronized void onReady() {
        ready = true;
        if (serverStarted) {
            start();
        }
    }

    /**
     * Starts the features that need both a ready bot and a started server: the start message, the bot status and
     * the channel topic.
     */
    private void start() {
        if (ConfigManager.get().chat().enabled() && ConfigManager.get().chat().events().serverStart()) {
            chatChannel().ifPresent(channel -> channel.sendMessageEmbeds(
                    embed(Messages.discord(ModConfig.Messages::serverStart, Map.of()), EmbedColors.GREEN))
                    .queue(null, this::logSendError));
        }
        notifications.onEvent(NotificationEvent.SERVER_START,
                Messages.discord(ModConfig.Messages::notifyServerStart, Notifications.serverValues()),
                EmbedColors.GREEN);
        maintenance.addListener(change -> {
            Map<String, String> values = new HashMap<>(Notifications.serverValues());
            change.ifPresent(status -> values.put("reason", status.reason().map(DiscordText::escape)
                    .orElse("no reason given")));
            notifications.onEvent(NotificationEvent.MAINTENANCE, Messages.discord(change.isPresent()
                    ? ModConfig.Messages::notifyMaintenanceOn : ModConfig.Messages::notifyMaintenanceOff, values),
                    EmbedColors.BLURPLE);
        });
        NetworkBans network = networkBans;
        if (network != null) {
            try {
                executor.execute(network::catchUp);
            } catch (RejectedExecutionException ignored) {
                // The bot is shutting down
            }
        }
        MonitoringChannel monitor = new MonitoringChannel(jda, server, startTime, stats, state, report, executor);
        monitor.start();
        PermissionWarnings.connect(monitor::sendWarning);
        maintenance.addListener(change -> monitor.updateStatusNow());
        monitoring = monitor;
        StatusUpdater status = new StatusUpdater(jda, server, startTime, stats, executor);
        status.start();
        maintenance.addListener(change -> status.updateNow());
        setUpTopic();
    }

    /**
     * Starts the topic updates for the current chat channel, or moves them to it after a reload.
     */
    private void setUpTopic() {
        Optional<GuildMessageChannel> chat = chatChannel();
        if (chat.isEmpty()) {
            return;
        }
        if (!(chat.get() instanceof StandardGuildMessageChannel topicChannel)) {
            Constants.LOG.error("The chat channel has no topic. The topic updates stay inactive.");
            return;
        }
        TopicUpdater existing = topicUpdater;
        if (existing != null) {
            existing.setChannel(topicChannel);
            existing.updateNow();
            return;
        }
        TopicUpdater topic = new TopicUpdater(topicChannel, server, startTime, stats, executor);
        topic.start();
        maintenance.addListener(change -> topic.updateNow());
        topicUpdater = topic;
    }

    /**
     * Applies changed chat and console channel IDs after a reload: the chat bridge, the topic and the console
     * channel move to the new channels. Runs on the bot's executor.
     */
    private void applyChannels() {
        OptionalLong chat = ConfigManager.get().chat().channelId();
        if (!chat.equals(chatChannelId)) {
            chatChannelId = chat;
            checkChannel(chatChannelId, "chat channel", "chat bridge");
            ChatBridge old = chatBridge;
            if (old != null) {
                old.deactivate();
                jda.removeEventListener(old);
                chatBridge = null;
            }
            setUpChat();
            synchronized (this) {
                if (ready && serverStarted) {
                    setUpTopic();
                }
            }
        } else if (chatBridge != null) {
            // chat.webhook may have changed
            chatBridge.setUpWebhook();
        }
        OptionalLong console = ConfigManager.get().console().channelId();
        if (!console.equals(consoleChannelId)) {
            consoleChannelId = console;
            checkChannel(consoleChannelId, "console channel", "console channel");
            ConsoleChannel old = consoleChannel;
            if (old != null) {
                old.stop();
                jda.removeEventListener(old);
                consoleChannel = null;
            }
            if (console.isPresent()) {
                ConsoleCapture.install();
            }
            setUpConsole();
        }
        setUpGuildFeatures();
        Applications apps = applications;
        if (apps != null) {
            apps.apply();
        }
        guild().filter(guild -> featureGuildId != 0 && guild.getIdLong() != featureGuildId).ifPresent(guild ->
                Constants.LOG.warn("The chat or console channel is now on another Discord server ({}). Slash "
                        + "commands, roles, the whitelist roles and the ban sync stay on the previous Discord server "
                        + "until the server restarts.", guild.getName()));
    }

    /**
     * Returns the chat bridge.
     *
     * @return the chat bridge, empty while the bot is not ready or if the chat channel is not available
     */
    public Optional<ChatBridge> chatBridge() {
        return Optional.ofNullable(chatBridge);
    }

    /**
     * Returns the Discord side of the moderation.
     *
     * @return the ban sync, empty while the bot is not ready or if no channel is available
     */
    public Optional<DiscordModeration> moderation() {
        return Optional.ofNullable(banSync);
    }

    /**
     * Returns the reports.
     *
     * @return the reports, empty while the bot is not ready or if no channel is available
     */
    public Optional<Reports> reports() {
        return Optional.ofNullable(reports);
    }

    /**
     * Returns the Discord side of the account linking.
     *
     * @return the account linking, empty while the bot is not ready or if no channel is available
     */
    public Optional<AccountLinking> accountLinking() {
        return Optional.ofNullable(accountLinking);
    }

    /**
     * Applies a reloaded config: moves the chat bridge, the topic and the console to changed channels (or sets up
     * the chat webhook again, as {@code chat.webhook} may have changed), applies the linked role and the whitelist
     * roles, registers the slash commands again and updates the status message.
     */
    public void onConfigReloaded() {
        if (isReady()) {
            try {
                executor.execute(this::applyChannels);
            } catch (RejectedExecutionException ignored) {
                // The bot is shutting down
            }
        }
        AccountLinking accounts = accountLinking;
        if (accounts != null) {
            accounts.apply();
        }
        SlashCommands commands = slashCommands;
        if (commands != null) {
            commands.register();
        }
        MonitoringChannel monitor = monitoring;
        if (monitor != null) {
            // The monitoring channel or the format may have changed
            monitor.updateStatusNow();
        }
    }

    /**
     * Waits for Discord requests until the deadline at most, leaving a little time for the disconnect.
     *
     * @param requests the requests
     * @param deadline the shutdown deadline, from {@link System#nanoTime()}
     * @throws InterruptedException if interrupted while waiting
     */
    private static void waitFor(CompletableFuture<?> requests, long deadline) throws InterruptedException {
        try {
            requests.get(Math.max(0, remaining(deadline) - DISCONNECT_RESERVE.toNanos()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException | TimeoutException e) {
            Constants.LOG.warn("Not all messages could be sent before the server stopped: {}", e.toString());
        }
    }

    /**
     * Notifies the subscribers of a player who came online.
     *
     * @param player the player's UUID
     * @param name   the player's name
     */
    public void onPlayerJoin(UUID player, String name) {
        Notifications notify = notifications;
        if (notify != null) {
            notify.onPlayerJoin(player, name);
        }
    }

    /**
     * Sends the crash notice to the monitoring channel, waiting a few seconds at most. Called before the server stops
     * after a crash.
     *
     * @param title     the title of the crash report
     * @param exception the exception that crashed the server
     */
    public void onCrash(String title, String exception) {
        MonitoringChannel monitor = monitoring;
        if (monitor != null) {
            monitor.sendCrash(title, exception, SHUTDOWN_TIMEOUT);
        }
    }

    /**
     * Sends the "Server stopped" message and disconnects. Blocks for at most {@link #SHUTDOWN_TIMEOUT}.
     */
    public void shutdown() {
        long deadline = System.nanoTime() + SHUTDOWN_TIMEOUT.toNanos();
        ChatBridge bridge = chatBridge;
        if (bridge != null) {
            // Players leaving while the server stops are not reported anymore
            bridge.deactivate();
        }
        BanSync sync = banSync;
        if (sync != null) {
            sync.reportPending();
        }
        // Stops the status updates and an unfinished connection attempt
        executor.shutdownNow();
        PermissionWarnings.reset();

        JDA bot = jda;
        if (bot == null) {
            return;
        }
        try {
            if (isReady()) {
                // The stop message and the offline status first, the notifications get the remaining time
                List<CompletableFuture<?>> first = new ArrayList<>();
                Optional<GuildMessageChannel> channel = chatChannel();
                if (ConfigManager.get().chat().enabled() && ConfigManager.get().chat().events().serverStop()
                        && channel.isPresent()) {
                    first.add(channel.get().sendMessageEmbeds(embed(Messages.discord(
                            ModConfig.Messages::serverStop, Map.of()), EmbedColors.RED)).submit());
                }
                MonitoringChannel monitor = monitoring;
                if (monitor != null) {
                    first.add(monitor.markOffline());
                }
                waitFor(CompletableFuture.allOf(first.toArray(CompletableFuture[]::new)), deadline);
                Notifications notify = notifications;
                if (notify != null) {
                    waitFor(notify.onEvent(NotificationEvent.SERVER_STOP, Messages.discord(
                            ModConfig.Messages::notifyServerStop, Notifications.serverValues()), EmbedColors.RED),
                            deadline);
                }
            }
            moderation.log().setListener(entry -> { });
            bot.shutdown();
            if (!bot.awaitShutdown(remaining(deadline), TimeUnit.NANOSECONDS)) {
                bot.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            bot.shutdownNow();
        } catch (Exception e) {
            Constants.LOG.error("Could not send the server stop message to Discord: {}", e.toString());
            bot.shutdownNow();
        }
    }

    /**
     * Explains why Discord closed the connection if the reason is a configuration problem.
     */
    private static final class ShutdownReasonLogger extends ListenerAdapter {

        @Override
        public void onShutdown(ShutdownEvent event) {
            CloseCode code = event.getCloseCode();
            if (code == CloseCode.DISALLOWED_INTENTS) {
                Constants.LOG.error("Discord refused the connection because of missing privileged intents. Enable "
                        + "'Server Members Intent' and 'Message Content Intent' for the bot in the Discord "
                        + "Developer Portal.");
            } else if (code == CloseCode.AUTHENTICATION_FAILED) {
                Constants.LOG.error("Discord rejected the bot token. Check 'discord.token' in the config.");
            }
        }
    }

    /**
     * Checks whether the bot is connected and ready.
     *
     * @return whether the bot is connected and ready
     */
    private synchronized boolean isReady() {
        return ready;
    }

    /**
     * Looks up the chat channel.
     *
     * @return the chat channel, empty if not configured or not accessible
     */
    private Optional<GuildMessageChannel> chatChannel() {
        return channel(chatChannelId);
    }

    /**
     * Looks up a channel by its configured ID.
     *
     * @param id the channel ID from the config
     * @return the channel, empty if not configured or not accessible
     */
    private Optional<GuildMessageChannel> channel(OptionalLong id) {
        if (id.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(jda.getChannelById(GuildMessageChannel.class, id.getAsLong()));
    }

    /**
     * Logs an error if a configured channel cannot be found, e.g. because the bot is not a member of its server or
     * cannot see the channel.
     *
     * @param id      the channel ID from the config
     * @param name    name of the channel for the error message
     * @param feature name of the feature that stays inactive
     */
    private void checkChannel(OptionalLong id, String name, String feature) {
        if (id.isPresent() && channel(id).isEmpty()) {
            Constants.LOG.error("The {} {} was not found or the bot cannot see it. The {} stays inactive.",
                    name, id.getAsLong(), feature);
        }
    }

    /**
     * Sends a restart countdown or cancellation to the chat channel, if the chat bridge is on. Does not block.
     *
     * @param text the text, with Discord Markdown
     */
    public void announce(String text) {
        if (!isReady() || !ConfigManager.get().chat().enabled()) {
            return;
        }
        chatChannel().ifPresent(channel -> channel.sendMessageEmbeds(embed(text, EmbedColors.BLURPLE))
                .queue(null, this::logSendError));
    }

    /**
     * Creates a simple embed.
     *
     * @param text  the embed text
     * @param color the color of the embed bar
     * @return an embed with only a description and a color
     */
    private static MessageEmbed embed(String text, Color color) {
        return new EmbedBuilder().setDescription(text).setColor(color).build();
    }

    /**
     * Logs a message that could not be sent.
     *
     * @param error error of a failed message
     */
    private void logSendError(Throwable error) {
        Constants.LOG.error("Could not send a message to Discord: {}", error.getMessage());
    }

    /**
     * Calculates the time left until a deadline.
     *
     * @param deadline deadline as returned by {@link System#nanoTime()}
     * @return nanoseconds left until the deadline, at least 0
     */
    private static long remaining(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }
}
