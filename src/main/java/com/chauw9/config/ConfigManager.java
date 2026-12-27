package com.chauw9.config;

import com.chauw9.core.AntiSpoofPlugin;
import com.chauw9.core.ViolationType;
import com.chauw9.data.CheckMode;
import com.chauw9.data.ClientPlatform;
import com.chauw9.data.ProbeKeyType;
import com.chauw9.data.ProbeMode;
import com.chauw9.data.SurgeGuardAction;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Loads, caches, formats, and reloads all AntiSpoof configuration files:
 * config.yml, discord.yml, key.yml, message.yml, brand-channel.yml.
 */
public final class ConfigManager {
    public static final String[] CONFIG_FILES = {
        "config.yml",
        "discord.yml",
        "key.yml",
        "message.yml",
        "brand-channel.yml"
    };
    private static final Pattern PREFIX_TOKEN = Pattern.compile("%(prefix(?:_[0-9]+)?)%");
    public static final String DEFAULT_PREFIX = "<gradient:#00E8FF:#F500EE><b>[AntiSpoof]<reset>";
    public static final String DEFAULT_ALERTS_ENABLED = "%prefix_2% <green>Alerts enabled.<gray> You'll now receive AntiSpoof notifications.";
    public static final String DEFAULT_ALERTS_DISABLED = "%prefix_2% <yellow>Alerts disabled.<gray> Use <white>/%command% alerts</white> to turn them back on.";
    public static final String DEFAULT_ALERTS_PERSIST_ON = "%prefix_2% <green>Staff alert preferences will now persist across sessions and restarts.";
    public static final String DEFAULT_ALERTS_PERSIST_OFF = "%prefix_2% <yellow>Staff alert preferences will reset each time staff join.";

    private final AntiSpoofPlugin plugin;
    private FileConfiguration config;
    private FileConfiguration discordConfig;
    private FileConfiguration keyConfig;
    private FileConfiguration messageConfig;
    private FileConfiguration brandsConfig;

    private final Map<String, String> prefixes = new LinkedHashMap<>();
    private final Map<String, Integer> violationWeights = new LinkedHashMap<>(ViolationType.DEFAULT_WEIGHTS);
    private final Map<String, BrandRuleConfig> brandRules = new LinkedHashMap<>();
    private final Map<String, ModProbeRule> modProbeRules = new LinkedHashMap<>();
    private final Set<String> blockedChannels = new LinkedHashSet<>();
    private final Set<String> whitelistedChannels = new LinkedHashSet<>();
    private final Set<String> vanillaAllowedChannels = new LinkedHashSet<>();
    private final Set<String> blockedVirtualHosts = new LinkedHashSet<>();
    private final Map<ClientPlatform, Set<String>> blockedClientMods = new LinkedHashMap<>();

    // Core flags & timings
    private boolean debug;
    private int delayInSeconds;
    private boolean lpxSignPatch;
    private boolean packetEventsReEncode;
    private boolean weirdServerSoftware;
    private boolean logsEnabled;
    private boolean logsAlways;
    private boolean alertsConsistent;
    private CheckMode checkMode = CheckMode.SAFE;

    // Individual checks
    private PunishmentRule noBrandRule;
    private PunishmentRule vanillaSpoofRule;
    private PunishmentRule nonVanillaRule;
    private PunishmentRule unknownBrandRule;
    private PunishmentRule blockedChannelRule;
    private PunishmentRule channelWhitelistRule;
    private PunishmentRule geyserSpoofRule;
    private PunishmentRule blockedVirtualHostRule;

    // Translatable / Anvil / Sign probes
    private boolean translatableEnabled;
    private ProbeMode defaultProbeMode = ProbeMode.SIGN;
    private int maxLineLength = 10_000;
    private long probeTimeoutTicks = 100L;
    private int probeMaxRetries = 2;
    private long probeMaxReadyWaitTicks = 600L;
    private boolean kickOnProbeTimeout = true;
    private String probeTimeoutKickMessage = "&cKiểm tra client bị hết thời gian chờ (timeout). Vui lòng vào lại!";
    private boolean anvilProbeEnabled;

    // Limbo verification spawn (disabled when limboWorld is empty or world not loaded)
    private String limboWorld = "";
    private double limboX;
    private double limboY;
    private double limboZ;
    private float limboYaw;
    private float limboPitch;

    // Surge guard
    private boolean surgeGuardEnabled;
    private int surgeGuardJoinsPerWindow = 15;
    private int surgeGuardWindowSeconds = 5;
    private SurgeGuardAction surgeGuardAction = SurgeGuardAction.DELAY;

    // Client-specific spoof checks
    private boolean lunarEnabled;
    private boolean lunarSpoofCheck;
    private boolean featherEnabled;
    private boolean featherSpoofCheck;
    private boolean badlionEnabled;
    private boolean badlionSpoofCheck;
    private boolean labymodEnabled;
    private boolean labymodSpoofCheck;

    // Discord webhook (user-configured only — disabled by default unless admin sets webhook URL)
    private boolean discordEnabled;
    private String discordWebhookUrl = "";

    public ConfigManager(AntiSpoofPlugin plugin) {
        this.plugin = plugin;
        ensureDefaultFiles();
        reload();
    }

    public void ensureDefaultFiles() {
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists()) {
            dataFolder.mkdirs();
        }
        for (String name : CONFIG_FILES) {
            File file = new File(dataFolder, name);
            if (!file.exists()) {
                plugin.saveResource(name, false);
            }
        }
    }

    public void reload() {
        ensureDefaultFiles();
        plugin.reloadConfig();
        this.config = plugin.getConfig();
        this.discordConfig = loadYaml("discord.yml");
        this.keyConfig = loadYaml("key.yml");
        this.messageConfig = loadYaml("message.yml");
        this.brandsConfig = loadYaml("brand-channel.yml");

        loadPrefixes();
        loadCoreSettings();
        loadViolationWeights();
        loadCheckRules();
        loadBrandAndChannelRules();
        loadModProbeRules();
        loadClientRules();
    }

    private FileConfiguration loadYaml(String name) {
        return YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), name));
    }

    private void loadPrefixes() {
        prefixes.clear();
        FileConfiguration src = messageConfig.contains("prefix") ? messageConfig : config;
        prefixes.put("prefix", src.getString("prefix", DEFAULT_PREFIX));
        prefixes.put("prefix_2", src.getString("prefix_2", prefixes.get("prefix")));
        for (String key : src.getKeys(false)) {
            if (key.startsWith("prefix_")) {
                prefixes.put(key, src.getString(key, prefixes.get("prefix")));
            }
        }
    }

    private void loadCoreSettings() {
        debug = config.getBoolean("debug", false);
        delayInSeconds = Math.max(0, config.getInt("delay-in-seconds", 2));
        lpxSignPatch = config.getBoolean("lpx-sign-patch", false);
        packetEventsReEncode = config.getBoolean("packet-events.re-encode-by-default", false);
        weirdServerSoftware = config.getBoolean("weird-server-software", false);
        logsEnabled = config.getBoolean("logs.enabled", true);
        logsAlways = config.getBoolean("logs.always", false);
        alertsConsistent = messageConfig.contains("alerts.consistent")
            ? messageConfig.getBoolean("alerts.consistent", true)
            : config.getBoolean("alerts.consistent", true);
        checkMode = CheckMode.parse(config.getString("check-mode", "SAFE"), CheckMode.SAFE);

        FileConfiguration kSrc = keyConfig.contains("translatable-keys") ? keyConfig : config;
        translatableEnabled = kSrc.getBoolean("translatable-keys.enabled", true);
        defaultProbeMode = ProbeMode.parse(kSrc.getString("translatable-keys.mode", "SIGN"), ProbeMode.SIGN);
        maxLineLength = Math.max(256, kSrc.getInt("translatable-keys.check.max-line-length", 10_000));
        probeTimeoutTicks = Math.max(20L, kSrc.getLong("translatable-keys.timeout-ticks", 100L));
        probeMaxRetries = Math.max(0, kSrc.getInt("translatable-keys.max-retries", 2));
        probeMaxReadyWaitTicks = Math.max(40L, kSrc.getLong("translatable-keys.max-ready-wait-ticks", 600L));
        kickOnProbeTimeout = kSrc.getBoolean("translatable-keys.kick-on-timeout", true);
        probeTimeoutKickMessage = kSrc.getString(
            "translatable-keys.timeout-kick-message",
            "&cKiểm tra client bị hết thời gian chờ (timeout). Vui lòng vào lại!"
        );
        anvilProbeEnabled = config.getBoolean("anvil-probe.enabled", true);

        limboWorld = config.getString("limbo.world", "").trim();
        limboX = config.getDouble("limbo.x", 0.0);
        limboY = config.getDouble("limbo.y", 0.0);
        limboZ = config.getDouble("limbo.z", 0.0);
        limboYaw = (float) config.getDouble("limbo.yaw", 0.0);
        limboPitch = (float) config.getDouble("limbo.pitch", 0.0);

        surgeGuardEnabled = config.getBoolean("surge-guard.enabled", true);
        surgeGuardJoinsPerWindow = Math.max(3, config.getInt("surge-guard.joins-per-window", 15));
        surgeGuardWindowSeconds = Math.max(1, config.getInt("surge-guard.window-seconds", 5));
        try {
            surgeGuardAction = SurgeGuardAction.valueOf(config.getString("surge-guard.action", "DELAY").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            surgeGuardAction = SurgeGuardAction.DELAY;
        }

        lunarEnabled = config.getBoolean("lunar.enabled", true);
        lunarSpoofCheck = config.getBoolean("lunar.spoof-check.enabled", true);
        featherEnabled = config.getBoolean("feather.enabled", true);
        featherSpoofCheck = config.getBoolean("feather.spoof-check.enabled", true);
        badlionEnabled = config.getBoolean("badlion.enabled", true);
        badlionSpoofCheck = config.getBoolean("badlion.spoof-check.enabled", true);
        labymodEnabled = config.getBoolean("labymod.enabled", true);
        labymodSpoofCheck = config.getBoolean("labymod.spoof-check.enabled", true);

        FileConfiguration dSrc = discordConfig.contains("discord") ? discordConfig : config;
        discordEnabled = dSrc.getBoolean("discord.enabled", false);
        discordWebhookUrl = dSrc.getString("discord.webhook-url", "").trim();
    }

    private void loadViolationWeights() {
        violationWeights.clear();
        violationWeights.putAll(ViolationType.DEFAULT_WEIGHTS);
        ConfigurationSection sec = config.getConfigurationSection("threat-weights");
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                violationWeights.put(key.toUpperCase(Locale.ROOT), sec.getInt(key, 10));
            }
        }
    }

    private void loadCheckRules() {
        noBrandRule = readRule("no-brand-check", "%prefix% &e%player% flagged! &cNo client brand detected", "%player% flagged! No client brand detected");
        vanillaSpoofRule = readRule("vanillaspoof-check", "%prefix% &e%player% flagged! &cVanilla brand with extra channels (%channels%)", "%player% flagged! Vanilla spoof (%channels%)");
        nonVanillaRule = readRule("non-vanilla-check", "%prefix% &e%player% flagged! &cNon-vanilla client (%brand%)", "%player% flagged! Non-vanilla client (%brand%)");
        unknownBrandRule = readRule("unknown-brand-check", "%prefix% &e%player% flagged! &cUnknown client brand (%brand%)", "%player% flagged! Unknown brand (%brand%)");
        blockedChannelRule = readRule("blocked-channels", "%prefix% &e%player% flagged! &cBlocked channel: %channel%", "%player% flagged! Blocked channel: %channel%");
        channelWhitelistRule = readRule("channel-whitelist", "%prefix% &e%player% flagged! &cNon-whitelisted channel: %channel%", "%player% flagged! Non-whitelisted channel: %channel%");
        geyserSpoofRule = readRule("geyser-spoof-check", "%prefix% &e%player% flagged! &cGeyser/Bedrock spoof detected", "%player% flagged! Geyser spoof");
        blockedVirtualHostRule = readRule("blocked-virtual-hosts", "%prefix% &e%player% flagged! &cBlocked virtual host: %host%", "%player% flagged! Blocked virtual host: %host%");

        blockedVirtualHosts.clear();
        for (String h : config.getStringList("blocked-virtual-hosts.hosts")) {
            if (h != null && !h.isBlank()) {
                blockedVirtualHosts.add(h.trim().toLowerCase(Locale.ROOT));
            }
        }
    }

    private PunishmentRule readRule(String path, String defAlert, String defDiscord) {
        String msgKey = path.replace('.', '-');
        String alertMsg = config.contains(path + ".alert-message")
            ? config.getString(path + ".alert-message", defAlert)
            : messageConfig.getString("messages." + msgKey + ".alert-message", defAlert);
        String discordMsg = config.contains(path + ".discord-message")
            ? config.getString(path + ".discord-message", defDiscord)
            : messageConfig.getString("messages." + msgKey + ".discord-message", defDiscord);
        return new PunishmentRule(
            config.getBoolean(path + ".enabled", true),
            config.getBoolean(path + ".discord-alert", true),
            config.getBoolean(path + ".punish", false),
            alertMsg,
            discordMsg,
            config.getStringList(path + ".punishments")
        );
    }

    private void loadBrandAndChannelRules() {
        brandRules.clear();
        blockedChannels.clear();
        whitelistedChannels.clear();
        vanillaAllowedChannels.clear();

        for (String ch : brandsConfig.getStringList("vanilla-allowed-channels")) {
            if (ch != null && !ch.isBlank()) {
                vanillaAllowedChannels.add(ch.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String ch : config.getStringList("vanillaspoof-check.channel-whitelist")) {
            if (ch != null && !ch.isBlank()) {
                vanillaAllowedChannels.add(ch.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String ch : brandsConfig.getStringList("blocked-channels")) {
            if (ch != null && !ch.isBlank()) {
                blockedChannels.add(ch.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String ch : config.getStringList("blocked-channels.channels")) {
            if (ch != null && !ch.isBlank()) {
                blockedChannels.add(ch.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String ch : brandsConfig.getStringList("whitelisted-channels")) {
            if (ch != null && !ch.isBlank()) {
                whitelistedChannels.add(ch.trim().toLowerCase(Locale.ROOT));
            }
        }
        for (String ch : config.getStringList("channel-whitelist.channels")) {
            if (ch != null && !ch.isBlank()) {
                whitelistedChannels.add(ch.trim().toLowerCase(Locale.ROOT));
            }
        }

        ConfigurationSection brandsSec = brandsConfig.getConfigurationSection("client-brands.brands");
        if (brandsSec == null) {
            brandsSec = config.getConfigurationSection("client-brands.brands");
        }
        if (brandsSec != null) {
            for (String id : brandsSec.getKeys(false)) {
                ConfigurationSection b = brandsSec.getConfigurationSection(id);
                if (b == null) {
                    continue;
                }
                List<String> matchers = b.getStringList("matchers");
                if (matchers.isEmpty()) {
                    matchers = List.of(id);
                }
                brandRules.put(id.toLowerCase(Locale.ROOT), new BrandRuleConfig(
                    id,
                    b.getBoolean("enabled", true),
                    matchers,
                    b.getStringList("required-channels"),
                    b.getStringList("allowed-channels"),
                    b.getStringList("blocked-channels"),
                    b.getBoolean("notify-staff", true),
                    b.getBoolean("discord-alert", true),
                    b.getBoolean("punish", false),
                    b.getString("alert-message", "%prefix% &e%player% flagged! &cBrand rule matched: " + id),
                    b.getString("discord-message", "%player% flagged! Brand: " + id),
                    b.getStringList("punishments"),
                    b.getBoolean("allowed", true)
                ));
            }
        }
    }

    private void loadModProbeRules() {
        modProbeRules.clear();
        ConfigurationSection modsSec = keyConfig.getConfigurationSection("translatable-keys.mods");
        if (modsSec == null) {
            modsSec = config.getConfigurationSection("translatable-keys.mods");
        }
        if (modsSec == null) {
            return;
        }
        for (String label : modsSec.getKeys(false)) {
            ConfigurationSection m = modsSec.getConfigurationSection(label);
            if (m == null) {
                continue;
            }
            ProbeKeyType keyType = ProbeKeyType.TRANSLATE;
            try {
                keyType = ProbeKeyType.valueOf(m.getString("type", "TRANSLATE").trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
            }
            ProbeMode mode = ProbeMode.parse(m.getString("mode", defaultProbeMode.name()), defaultProbeMode);
            modProbeRules.put(label, new ModProbeRule(
                label,
                m.getBoolean("enabled", true),
                m.getBoolean("notify-staff", true),
                m.getBoolean("discord-alert", true),
                m.getBoolean("punish", false),
                m.getBoolean("log-only", false),
                m.getString("alert-message", "%prefix% &e%player% flagged! &cDetected mod: " + label),
                m.getString("discord-message", "%player% detected using mod: " + label),
                m.getStringList("keys"),
                m.getStringList("punishments"),
                keyType,
                mode,
                m.getBoolean("require-all", false)
            ));
        }
    }

    private void loadClientRules() {
        blockedClientMods.clear();
        for (ClientPlatform platform : ClientPlatform.values()) {
            String key = platform.name().toLowerCase(Locale.ROOT);
            Set<String> blocked = new LinkedHashSet<>();
            for (String mod : config.getStringList(key + ".blocked-mods")) {
                if (mod != null && !mod.isBlank()) {
                    blocked.add(mod.trim().toLowerCase(Locale.ROOT));
                }
            }
            for (String mod : config.getStringList(key + ".disabled-addons")) {
                if (mod != null && !mod.isBlank()) {
                    blocked.add(mod.trim().toLowerCase(Locale.ROOT));
                }
            }
            blockedClientMods.put(platform, Collections.unmodifiableSet(blocked));
        }
    }

    public String expandPrefixes(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        Matcher matcher = PREFIX_TOKEN.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String key = matcher.group(1);
            String replacement = prefixes.getOrDefault(key, prefixes.getOrDefault("prefix", DEFAULT_PREFIX));
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public int mergeMissingDefaults(String resourceName) {
        File target = new File(plugin.getDataFolder(), resourceName);
        try (InputStream in = plugin.getResource(resourceName)) {
            if (in == null) {
                return 0;
            }
            YamlConfiguration defYaml = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
            YamlConfiguration curYaml = target.exists() ? YamlConfiguration.loadConfiguration(target) : new YamlConfiguration();
            int added = 0;
            for (String key : defYaml.getKeys(true)) {
                if (!defYaml.isConfigurationSection(key) && !curYaml.contains(key)) {
                    curYaml.set(key, defYaml.get(key));
                    added++;
                }
            }
            if (added > 0) {
                curYaml.save(target);
            }
            return added;
        } catch (IOException e) {
            return 0;
        }
    }

    public boolean resetFileToDefault(String resourceName) {
        File target = new File(plugin.getDataFolder(), resourceName);
        if (target.exists() && !target.delete()) {
            return false;
        }
        plugin.saveResource(resourceName, true);
        reload();
        return true;
    }

    public File resolveConfigFile(String path) {
        if (path == null) return getConfigFile();
        if (path.startsWith("discord.")) return getDiscordConfigFile();
        if (path.startsWith("translatable-keys.")) return getKeyConfigFile();
        if (path.startsWith("prefix") || path.startsWith("alerts.") || path.startsWith("messages.")) return getMessageConfigFile();
        if (path.startsWith("client-brands.") || path.equals("blocked-channels") || path.equals("whitelisted-channels") || path.equals("vanilla-allowed-channels")) {
            return getBrandsConfigFile();
        }
        return getConfigFile();
    }

    public File getConfigFile() { return new File(plugin.getDataFolder(), "config.yml"); }
    public File getDiscordConfigFile() { return new File(plugin.getDataFolder(), "discord.yml"); }
    public File getKeyConfigFile() { return new File(plugin.getDataFolder(), "key.yml"); }
    public File getMessageConfigFile() { return new File(plugin.getDataFolder(), "message.yml"); }
    public File getBrandsConfigFile() { return new File(plugin.getDataFolder(), "brand-channel.yml"); }
    public FileConfiguration getRawConfig() { return config; }
    public FileConfiguration getDiscordConfig() { return discordConfig; }
    public FileConfiguration getKeyConfig() { return keyConfig; }
    public FileConfiguration getMessageConfig() { return messageConfig; }
    public FileConfiguration getBrandsConfig() { return brandsConfig; }
    public String getPrefix() { return prefixes.getOrDefault("prefix", DEFAULT_PREFIX); }
    public Set<String> getKnownViolationTypes() { return Collections.unmodifiableSet(violationWeights.keySet()); }
    public int getViolationWeight(String type) { return violationWeights.getOrDefault(type == null ? "" : type.toUpperCase(Locale.ROOT), 10); }
    public Map<String, BrandRuleConfig> getBrandRules() { return Collections.unmodifiableMap(brandRules); }
    public Map<String, ModProbeRule> getModProbeRules() { return Collections.unmodifiableMap(modProbeRules); }
    public Set<String> getBlockedChannels() { return Collections.unmodifiableSet(blockedChannels); }
    public Set<String> getWhitelistedChannels() { return Collections.unmodifiableSet(whitelistedChannels); }
    public Set<String> getVanillaAllowedChannels() { return Collections.unmodifiableSet(vanillaAllowedChannels); }
    public Set<String> getBlockedVirtualHosts() { return Collections.unmodifiableSet(blockedVirtualHosts); }
    public Set<String> getBlockedClientMods(ClientPlatform platform) { return blockedClientMods.getOrDefault(platform, Set.of()); }

    public boolean isDebug() { return debug; }
    public int getDelayInSeconds() { return delayInSeconds; }
    public boolean isLpxSignPatch() { return lpxSignPatch; }
    public boolean isPacketEventsReEncode() { return packetEventsReEncode; }
    public boolean isWeirdServerSoftware() { return weirdServerSoftware; }
    public boolean isLogsEnabled() { return logsEnabled; }
    public boolean isLogsAlways() { return logsAlways; }
    public boolean isAlertsConsistent() { return alertsConsistent; }
    public CheckMode getCheckMode() { return checkMode; }

    public PunishmentRule getNoBrandRule() { return noBrandRule; }
    public PunishmentRule getVanillaSpoofRule() { return vanillaSpoofRule; }
    public PunishmentRule getNonVanillaRule() { return nonVanillaRule; }
    public PunishmentRule getUnknownBrandRule() { return unknownBrandRule; }
    public PunishmentRule getBlockedChannelRule() { return blockedChannelRule; }
    public PunishmentRule getChannelWhitelistRule() { return channelWhitelistRule; }
    public PunishmentRule getGeyserSpoofRule() { return geyserSpoofRule; }
    public PunishmentRule getBlockedVirtualHostRule() { return blockedVirtualHostRule; }

    public boolean isTranslatableEnabled() { return translatableEnabled; }
    public ProbeMode getDefaultProbeMode() { return defaultProbeMode; }
    public int getMaxLineLength() { return maxLineLength; }
    public long getProbeTimeoutTicks() { return probeTimeoutTicks; }
    public int getProbeMaxRetries() { return probeMaxRetries; }
    public long getProbeMaxReadyWaitTicks() { return probeMaxReadyWaitTicks; }
    public boolean isKickOnProbeTimeout() { return kickOnProbeTimeout; }
    public String getProbeTimeoutKickMessage() { return probeTimeoutKickMessage; }
    public boolean isAnvilProbeEnabled() { return anvilProbeEnabled; }

    public Location getLimboLocation() {
        if (limboWorld == null || limboWorld.isBlank()) {
            return null;
        }
        World world = Bukkit.getWorld(limboWorld);
        if (world == null) {
            return null;
        }
        return new Location(world, limboX, limboY, limboZ, limboYaw, limboPitch);
    }

    public String getLimboWorldName() { return limboWorld; }

    public void setLimboLocation(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return;
        }
        this.limboWorld = loc.getWorld().getName();
        this.limboX = loc.getX();
        this.limboY = loc.getY();
        this.limboZ = loc.getZ();
        this.limboYaw = loc.getYaw();
        this.limboPitch = loc.getPitch();
        config.set("limbo.world", limboWorld);
        config.set("limbo.x", limboX);
        config.set("limbo.y", limboY);
        config.set("limbo.z", limboZ);
        config.set("limbo.yaw", (double) limboYaw);
        config.set("limbo.pitch", (double) limboPitch);
        plugin.saveConfig();
    }

    public void clearLimboLocation() {
        this.limboWorld = "";
        config.set("limbo.world", "");
        plugin.saveConfig();
    }

    public boolean isSurgeGuardEnabled() { return surgeGuardEnabled; }
    public int getSurgeGuardJoinsPerWindow() { return surgeGuardJoinsPerWindow; }
    public int getSurgeGuardWindowSeconds() { return surgeGuardWindowSeconds; }
    public SurgeGuardAction getSurgeGuardAction() { return surgeGuardAction; }

    public boolean isLunarEnabled() { return lunarEnabled; }
    public boolean isLunarSpoofCheck() { return lunarSpoofCheck; }
    public boolean isFeatherEnabled() { return featherEnabled; }
    public boolean isFeatherSpoofCheck() { return featherSpoofCheck; }
    public boolean isBadlionEnabled() { return badlionEnabled; }
    public boolean isBadlionSpoofCheck() { return badlionSpoofCheck; }
    public boolean isLabyModEnabled() { return labymodEnabled; }
    public boolean isLabyModSpoofCheck() { return labymodSpoofCheck; }

    public boolean isDiscordEnabled() { return discordEnabled && !discordWebhookUrl.isEmpty(); }
    public String getDiscordWebhookUrl() { return discordWebhookUrl; }
}
