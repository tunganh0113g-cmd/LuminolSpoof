package com.chauw9.core;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.chauw9.api.ApiLifecycle;
import com.chauw9.api.events.AntiSpoofPrePunishmentEvent;
import com.chauw9.api.events.PunishmentTier;
import com.chauw9.command.AntiSpoofCommand;
import com.chauw9.config.ConfigManager;
import com.chauw9.config.PunishmentRule;
import com.chauw9.data.LogReaderParser;
import com.chauw9.data.LogType;
import com.chauw9.data.OsInfo;
import com.chauw9.data.PlayerLogManager;
import com.chauw9.data.PlayerProfile;
import com.chauw9.data.PlayerStorageManager;
import com.chauw9.gui.GuiListener;
import com.chauw9.hook.AntiSpoofPlaceholderExpansion;
import com.chauw9.hook.ClientApiHookManager;
import com.chauw9.hook.DiscordWebhookNotifier;
import com.chauw9.hook.PlaceholderFormatter;
import com.chauw9.packet.BrandChannelListener;
import com.chauw9.probe.SurgeGuardManager;
import com.chauw9.probe.TranslationProbeManager;
import com.chauw9.util.SchedulerUtil;
import com.chauw9.util.TextUtil;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import org.bukkit.BanList;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Pure-Java Paper/Folia 1.20.x AntiSpoof plugin main class (reconstructed from IIllllIIIIIlIll).
 * All DRM, license beacons, anti-debug scanners, Unsafe tamper hooks, and JNIC/VMP shells are removed.
 */
public final class AntiSpoofPlugin extends JavaPlugin {
    private static volatile AntiSpoofPlugin instance;

    private final EventBus eventBus = new EventBus();
    private final Map<UUID, PlayerProfile> playerProfiles = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerBrands = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerVersions = new ConcurrentHashMap<>();
    private final Map<UUID, String> playerLocales = new ConcurrentHashMap<>();
    private final Map<UUID, OsInfo> playerOsCache = new ConcurrentHashMap<>();
    private final Map<UUID, Long> bypassUntilMillis = new ConcurrentHashMap<>();
    private final Set<UUID> alertsDisabledStaff = ConcurrentHashMap.newKeySet();
    private final List<PacketListenerCommon> registeredPacketListeners = new ArrayList<>();

    private ConfigManager configManager;
    private PlayerLogManager playerLogManager;
    private LogReaderParser logReaderParser;
    private PlayerStorageManager playerStorageManager;
    private SurgeGuardManager surgeGuardManager;
    private TranslationProbeManager translationProbeManager;
    private BrandChannelListener brandChannelListener;
    private ClientApiHookManager clientApiHookManager;
    private DiscordWebhookNotifier discordWebhookNotifier;

    public static AntiSpoofPlugin getInstance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;
        long startMs = System.currentTimeMillis();

        // 1. Config & Storage
        this.configManager = new ConfigManager(this);
        this.playerLogManager = new PlayerLogManager(this);
        this.logReaderParser = new LogReaderParser(this);
        this.playerStorageManager = new PlayerStorageManager(this);
        this.surgeGuardManager = new SurgeGuardManager(configManager);

        // 2. Translation key & brand-channel managers
        this.translationProbeManager = new TranslationProbeManager(this);
        this.brandChannelListener = new BrandChannelListener(this);
        this.clientApiHookManager = new ClientApiHookManager(this);
        this.discordWebhookNotifier = new DiscordWebhookNotifier(this);
        this.discordWebhookNotifier.start();

        // 3. Register Bukkit Listeners
        PluginManager pm = getServer().getPluginManager();
        pm.registerEvents(brandChannelListener, this);
        pm.registerEvents(translationProbeManager, this);
        pm.registerEvents(new GuiListener(), this);
        clientApiHookManager.registerHooks();

        // 6. Register PacketEvents Listeners
        registerPacketEventsListeners();

        // 7. Register /antispoof command
        PluginCommand cmd = getCommand("antispoof");
        if (cmd != null) {
            AntiSpoofCommand executor = new AntiSpoofCommand(this);
            cmd.setExecutor(executor);
            cmd.setTabCompleter(executor);
        }

        // 8. Register PlaceholderAPI expansion if installed
        if (pm.getPlugin("PlaceholderAPI") != null) {
            try {
                new AntiSpoofPlaceholderExpansion(this).register();
                getLogger().info("Registered PlaceholderAPI expansion (%antispoof_*%).");
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "Failed to register PlaceholderAPI expansion", t);
            }
        }

        // 9. Initialize Public API
        ApiLifecycle.initialize(this, eventBus);

        getLogger().info("AntiSpoof " + getPluginMeta().getVersion() + " enabled in "
            + (System.currentTimeMillis() - startMs) + "ms (pure-Java build).");
    }

    private void registerPacketEventsListeners() {
        try {
            var em = PacketEvents.getAPI().getEventManager();
            registeredPacketListeners.add(em.registerListener(brandChannelListener));
            registeredPacketListeners.add(em.registerListener(translationProbeManager));
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Failed to register PacketEvents listeners — is PacketEvents installed?", t);
        }
    }

    @Override
    public void onDisable() {
        ApiLifecycle.reset();
        eventBus.clear();

        try {
            var em = PacketEvents.getAPI().getEventManager();
            for (PacketListenerCommon l : registeredPacketListeners) {
                if (l != null) {
                    em.unregisterListener(l);
                }
            }
            registeredPacketListeners.clear();
        } catch (Throwable ignored) {
        }

        if (discordWebhookNotifier != null) discordWebhookNotifier.shutdown();
        if (brandChannelListener != null) brandChannelListener.releaseAll();
        if (translationProbeManager != null) translationProbeManager.shutdown();
        if (playerStorageManager != null) playerStorageManager.saveAll();

        playerProfiles.clear();
        playerBrands.clear();
        playerVersions.clear();
        playerLocales.clear();
        playerOsCache.clear();
        instance = null;
        getLogger().info("AntiSpoof disabled cleanly.");
    }

    public PlayerProfile getOrCreateProfile(UUID uuid) {
        return playerProfiles.computeIfAbsent(uuid, PlayerProfile::new);
    }

    public void flagPlayer(Player player, String violationType, String reason) {
        if (player == null || violationType == null || reason == null) {
            return;
        }
        UUID uuid = player.getUniqueId();
        if (isBypassed(uuid) || player.hasPermission("antispoof.bypass")) {
            return;
        }

        PlayerProfile profile = getOrCreateProfile(uuid);
        profile.addViolation(violationType + ": " + reason);
        int weight = configManager.getViolationWeight(violationType);
        long newThreat = profile.addThreatLevel(weight);
        String brand = getPlayerBrand(player);

        playerLogManager.log(player, LogType.FLAG, "[" + violationType + "] " + reason + " (threat=" + newThreat + ")");
        notifyStaff(player, violationType, reason);
        PunishmentRule rule = ruleForViolation(violationType);
        if (discordWebhookNotifier != null && configManager.isDiscordEnabled() && (rule == null || rule.isDiscordAlert())) {
            discordWebhookNotifier.sendAlert(player, violationType, reason, newThreat);
        }
        eventBus.publish(new ViolationReportedEvent(player, violationType, reason, brand));

        // Execute configured punishments if rule enables punishment
        if (rule != null && rule.isPunish() && !rule.getCommands().isEmpty()) {
            executePunishment(player, violationType, reason, brand, null, rule.getCommands(), newThreat);
        }
    }

    public void reportExternalViolation(Player player, String sourcePlugin, String reason) {
        flagPlayer(player, ViolationType.EXTERNAL_REPORT, "[" + sourcePlugin + "] " + reason);
    }

    public void executePunishment(
        Player player,
        String violationType,
        String reason,
        String brand,
        String violatedChannel,
        List<String> commands,
        long threatLevel
    ) {
        if (player == null || commands == null || commands.isEmpty()) {
            return;
        }
        if (isBypassed(player.getUniqueId()) || player.hasPermission("antispoof.bypass")) {
            return;
        }
        PunishmentTier tier = new PunishmentTier(violationType, commands, reason, brand, violatedChannel);
        AntiSpoofPrePunishmentEvent preEvent = new AntiSpoofPrePunishmentEvent(player, tier, threatLevel);
        Bukkit.getPluginManager().callEvent(preEvent);
        if (preEvent.isCancelled()) {
            return;
        }
        PlayerProfile profile = getOrCreateProfile(player.getUniqueId());
        profile.setAlreadyPunished(true);
        SchedulerUtil.runGlobal(this, () -> {
            for (String rawCmd : commands) {
                String formatted = PlaceholderFormatter.formatTemplate(this, player, rawCmd)
                    .replace("%reason%", reason)
                    .replace("%type%", violationType)
                    .replace("%mod%", violatedChannel != null ? violatedChannel : "")
                    .replace("%channel%", violatedChannel != null ? violatedChannel : "");
                if (!tryHandleBuiltinBanIp(player, formatted)) {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), formatted);
                }
                getLogger().info("[Punish] " + formatted);
                playerLogManager.log(player, LogType.PUNISH, "Ran command: " + formatted);
            }
        });
    }

    // Fallback when no punishment plugin (e.g. LiteBans) provides /banip <target> <duration> [reason]
    @SuppressWarnings({"deprecation", "unchecked"})
    private boolean tryHandleBuiltinBanIp(Player player, String command) {
        if (!command.toLowerCase(java.util.Locale.ROOT).startsWith("banip ")
            || Bukkit.getCommandMap().getCommand("banip") != null) {
            return false;
        }
        String[] parts = command.trim().split("\\s+", 4);
        if (parts.length < 3 || player.getAddress() == null || player.getAddress().getAddress() == null) {
            return false;
        }
        long durationMs = parseDurationMillis(parts[2]);
        if (durationMs <= 0L) {
            return false;
        }
        String banReason = parts.length >= 4 ? parts[3] : "Illegal hack client detected";
        String ip = player.getAddress().getAddress().getHostAddress();
        Date expires = new Date(System.currentTimeMillis() + durationMs);
        Bukkit.getBanList(BanList.Type.IP).addBan(ip, banReason, expires, "AntiSpoof");
        SchedulerUtil.runEntity(this, player, () -> {
            if (player.isOnline()) {
                player.kick(TextUtil.toComponent("&cYou are temporarily IP-banned for &f" + parts[2] + "&c.\n&7Reason: &f" + banReason));
            }
        });
        return true;
    }

    static long parseDurationMillis(String token) {
        if (token == null || token.length() < 2) {
            return -1L;
        }
        char unit = Character.toLowerCase(token.charAt(token.length() - 1));
        long num;
        try {
            num = Long.parseLong(token.substring(0, token.length() - 1));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
        if (num <= 0L) {
            return -1L;
        }
        return switch (unit) {
            case 's' -> num * 1000L;
            case 'm' -> num * 60_000L;
            case 'h' -> num * 3_600_000L;
            case 'd' -> num * 86_400_000L;
            default -> -1L;
        };
    }

    private void notifyStaff(Player flagged, String violationType, String reason) {
        String template = configManager.getMessageConfig().getString(
            "alerts.flag-format",
            configManager.getRawConfig().getString("alerts.flag-format", "%prefix% &e%player% flagged! &c%reason%")
        );
        String rendered = PlaceholderFormatter.formatTemplate(this, flagged, template)
            .replace("%reason%", reason)
            .replace("%type%", violationType);
        var component = TextUtil.toComponent(rendered);
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if ((staff.hasPermission("antispoof.alerts") || staff.hasPermission("antispoof.admin"))
                && isStaffAlertsEnabled(staff.getUniqueId())) {
                staff.sendMessage(component);
            }
        }
        getLogger().info("[Flag] " + flagged.getName() + " [" + violationType + "] " + reason);
    }

    private PunishmentRule ruleForViolation(String violationType) {
        return switch (violationType) {
            case ViolationType.NO_BRAND -> configManager.getNoBrandRule();
            case ViolationType.VANILLA_WITH_CHANNELS -> configManager.getVanillaSpoofRule();
            case ViolationType.NON_VANILLA_WITH_CHANNELS -> configManager.getNonVanillaRule();
            case ViolationType.UNKNOWN_BRAND -> configManager.getUnknownBrandRule();
            case ViolationType.BLOCKED_CHANNEL -> configManager.getBlockedChannelRule();
            case ViolationType.CHANNEL_WHITELIST -> configManager.getChannelWhitelistRule();
            case ViolationType.GEYSER_SPOOF -> configManager.getGeyserSpoofRule();
            case ViolationType.BLOCKED_VIRTUAL_HOST -> configManager.getBlockedVirtualHostRule();
            default -> null;
        };
    }

    public boolean isStaffAlertsEnabled(UUID staffId) {
        if (configManager.isAlertsConsistent() && playerStorageManager != null) {
            Boolean saved = playerStorageManager.getStaffAlertPreference(staffId);
            if (saved != null) {
                return saved;
            }
        }
        return !alertsDisabledStaff.contains(staffId);
    }

    public boolean toggleStaffAlerts(UUID staffId) {
        boolean next = !isStaffAlertsEnabled(staffId);
        if (next) {
            alertsDisabledStaff.remove(staffId);
        } else {
            alertsDisabledStaff.add(staffId);
        }
        if (configManager.isAlertsConsistent() && playerStorageManager != null) {
            playerStorageManager.setStaffAlertPreference(staffId, next);
        }
        return next;
    }

    public void setBypassed(UUID uuid, boolean bypassed, long durationMillis) {
        if (!bypassed) {
            bypassUntilMillis.remove(uuid);
            return;
        }
        long until = durationMillis <= 0L ? Long.MAX_VALUE : System.currentTimeMillis() + durationMillis;
        bypassUntilMillis.put(uuid, until);
    }

    public boolean isBypassed(UUID uuid) {
        Long until = bypassUntilMillis.get(uuid);
        if (until == null) {
            return false;
        }
        if (System.currentTimeMillis() > until) {
            bypassUntilMillis.remove(uuid);
            return false;
        }
        return true;
    }

    public Optional<Long> getThreatLevel(UUID uuid) {
        PlayerProfile profile = playerProfiles.get(uuid);
        return profile == null ? Optional.empty() : Optional.of(profile.getThreatLevel());
    }

    public void resetThreatLevel(Player moderator, UUID target, String reason) {
        PlayerProfile profile = playerProfiles.get(target);
        if (profile != null) {
            profile.setThreatLevel(0L);
        }
        playerLogManager.log(target, LogType.ADMIN,
            String.format("[API] %s reset the threat level to 0 (reason: %s)", moderator.getName(), reason));
    }

    public void modifyThreatLevel(Player moderator, UUID target, int delta, String reason) {
        PlayerProfile profile = getOrCreateProfile(target);
        long updated = profile.addThreatLevel(delta);
        String verb = delta >= 0 ? "increased" : "decreased";
        playerLogManager.log(target, LogType.ADMIN,
            String.format("[API] %s %s the threat level by %d (new level: %d) (reason: %s)",
                moderator.getName(), verb, Math.abs(delta), updated, reason));
    }

    public CompletableFuture<Integer> getHistoricalViolationCount(UUID uuid) {
        return logReaderParser.getHistoricalViolationCount(uuid);
    }

    public String getPlayerBrand(Player player) {
        if (player == null) return null;
        String stored = playerBrands.get(player.getUniqueId());
        return stored != null ? stored : player.getClientBrandName();
    }

    public String getPlayerVersion(Player player) {
        return player == null ? null : playerVersions.get(player.getUniqueId());
    }

    public String getPlayerLocale(Player player) {
        return player == null ? null : getPlayerLocale(player.getUniqueId());
    }

    public String getPlayerLocale(UUID uuid) {
        return uuid == null ? null : playerLocales.get(uuid);
    }

    public List<String> getFlagReasons(Player player) {
        if (player == null) return List.of();
        PlayerProfile p = playerProfiles.get(player.getUniqueId());
        return p == null ? List.of() : List.copyOf(p.getViolations());
    }

    public boolean isBedrock(Player player) {
        return clientApiHookManager != null && clientApiHookManager.isBedrockPlayer(player);
    }

    public OsInfo getOsInfo(UUID uuid) {
        return uuid == null ? null : playerOsCache.get(uuid);
    }

    public void cacheOsInfo(UUID uuid, OsInfo info) {
        if (uuid != null && info != null) {
            playerOsCache.put(uuid, info);
        }
    }

    public EventBus getEventBus() { return eventBus; }
    public ConfigManager getConfigManager() { return configManager; }
    public PlayerLogManager getPlayerLogManager() { return playerLogManager; }
    public LogReaderParser getLogReaderParser() { return logReaderParser; }
    public PlayerStorageManager getPlayerStorageManager() { return playerStorageManager; }
    public SurgeGuardManager getSurgeGuardManager() { return surgeGuardManager; }
    public TranslationProbeManager getTranslationProbeManager() { return translationProbeManager; }
    public DiscordWebhookNotifier getDiscordWebhookNotifier() { return discordWebhookNotifier; }
    public BrandChannelListener getBrandChannelListener() { return brandChannelListener; }
    public ClientApiHookManager getClientApiHookManager() { return clientApiHookManager; }

    public Map<UUID, PlayerProfile> getPlayerProfiles() { return playerProfiles; }
    public Map<UUID, String> getPlayerBrands() { return playerBrands; }
    public Map<UUID, String> getPlayerVersions() { return playerVersions; }
    public Map<UUID, String> getPlayerLocales() { return playerLocales; }
}
