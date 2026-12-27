package com.chauw9.api;

import com.chauw9.api.events.AntiSpoofViolationEvent;
import com.chauw9.api.events.IdentityAnomalyEvent;
import com.chauw9.config.ConfigManager;
import com.chauw9.core.AntiSpoofPlugin;
import com.chauw9.core.EventBus;
import com.chauw9.core.EventSubscription;
import com.chauw9.core.IdentityAnomalyInternalEvent;
import com.chauw9.core.ViolationReportedEvent;
import com.chauw9.data.OsInfo;
import com.chauw9.data.PlayerProfile;
import com.chauw9.data.ProbeStatus;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

public final class AntiSpoofAPI {
    private static volatile AntiSpoofAPI INSTANCE;
    private static final long SNAPSHOT_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(2L);

    private final AtomicReference<AntiSpoofPlugin> pluginRef = new AtomicReference<>();
    private final List<EventSubscription> registrations = new CopyOnWriteArrayList<>();
    private final Map<UUID, CachedSnapshot> snapshotCache = new ConcurrentHashMap<>();

    private record CachedSnapshot(PlayerSnapshot snapshot, long expiresAt) {
    }

    private AntiSpoofAPI() {
    }

    public static AntiSpoofAPI get() {
        AntiSpoofAPI api = INSTANCE;
        if (api == null) {
            throw new IllegalStateException("AntiSpoofAPI has not been initialized or is not accessible.");
        }
        return api;
    }

    static void initialize(AntiSpoofPlugin plugin, EventBus eventBus) {
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(eventBus, "eventBus");
        AntiSpoofAPI api = new AntiSpoofAPI();
        api.pluginRef.set(plugin);
        api.snapshotCache.clear();
        api.registrations.add(eventBus.subscribe(ViolationReportedEvent.class, api::onViolationReported));
        api.registrations.add(eventBus.subscribe(IdentityAnomalyInternalEvent.class, api::onIdentityAnomalyDetected));
        INSTANCE = api;
    }

    static void reset() {
        AntiSpoofAPI api = INSTANCE;
        if (api != null) {
            api.pluginRef.set(null);
            api.snapshotCache.clear();
            for (EventSubscription sub : new ArrayList<>(api.registrations)) {
                sub.close();
            }
            api.registrations.clear();
        }
        INSTANCE = null;
    }

    public int getApiVersion() {
        return 4;
    }

    public Optional<String> getClientBrand(Player player) {
        return player == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerBrand(player));
    }

    public Optional<String> getClientBrand(UUID uniqueId) {
        return uniqueId == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerBrands().get(uniqueId));
    }

    public Optional<String> getPlayerVersion(Player player) {
        return player == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerVersion(player));
    }

    public Optional<String> getPlayerVersion(UUID uniqueId) {
        return uniqueId == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerVersions().get(uniqueId));
    }

    public Optional<String> getLocale(Player player) {
        return player == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerLocale(player));
    }

    public Optional<String> getLocale(UUID uniqueId) {
        return uniqueId == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerLocale(uniqueId));
    }

    public Optional<List<String>> getFlagReasons(Player player) {
        if (player == null) {
            return Optional.empty();
        }
        List<String> reasons = requirePlugin().getFlagReasons(player);
        return reasons != null && !reasons.isEmpty() ? Optional.of(List.copyOf(reasons)) : Optional.empty();
    }

    public Optional<String> getFingerprint(UUID uniqueId) {
        return Optional.empty();
    }

    public Optional<IdentitySnapshot> getIdentitySnapshot(Player player) {
        return Optional.empty();
    }

    public Optional<IdentitySnapshot> getIdentitySnapshot(UUID uniqueId) {
        return Optional.empty();
    }

    public Optional<PlayerSnapshot> getPlayerSnapshot(UUID uniqueId) {
        if (uniqueId == null) {
            return Optional.empty();
        }
        CachedSnapshot cached = snapshotCache.get(uniqueId);
        long now = System.nanoTime();
        if (cached != null && cached.expiresAt() >= now) {
            return Optional.of(cached.snapshot());
        }
        AntiSpoofPlugin plugin = requirePlugin();
        PlayerProfile profile = plugin.getPlayerProfiles().get(uniqueId);
        if (profile == null) {
            snapshotCache.remove(uniqueId);
            return Optional.empty();
        }
        PlayerSnapshot snap = buildSnapshot(plugin, uniqueId, profile);
        snapshotCache.put(uniqueId, new CachedSnapshot(snap, now + SNAPSHOT_CACHE_TTL_NANOS));
        return Optional.of(snap);
    }

    public Optional<PlayerSnapshot> getPlayerSnapshot(Player player) {
        return player == null ? Optional.empty() : getPlayerSnapshot(player.getUniqueId());
    }

    public Optional<ProxySnapshot> getProxySnapshot(Player player) {
        return player == null ? Optional.empty() : getProxySnapshot(player.getUniqueId());
    }

    public Optional<ProxySnapshot> getProxySnapshot(UUID uniqueId) {
        if (uniqueId == null) {
            return Optional.empty();
        }
        AntiSpoofPlugin plugin = requirePlugin();
        PlayerProfile profile = plugin.getPlayerProfiles().get(uniqueId);
        return profile == null ? Optional.empty() : Optional.ofNullable(buildProxySnapshot(plugin, profile));
    }

    public Optional<String> getProxyStatus(UUID uniqueId) {
        return getProxySnapshot(uniqueId).map(ProxySnapshot::status);
    }

    public Optional<String> getProxyStatus(Player player) {
        return player == null ? Optional.empty() : getProxyStatus(player.getUniqueId());
    }

    public Optional<List<String>> getChannels(Player player) {
        return player == null ? Optional.empty() : getChannels(player.getUniqueId());
    }

    public Optional<List<String>> getChannels(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getChannels()));
    }

    public Optional<List<String>> getAllChannels(Player player) {
        return player == null ? Optional.empty() : getAllChannels(player.getUniqueId());
    }

    public Optional<List<String>> getAllChannels(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getAllChannels()));
    }

    public Optional<List<String>> getFilteredChannels(Player player) {
        return player == null ? Optional.empty() : getFilteredChannels(player.getUniqueId());
    }

    public Optional<List<String>> getFilteredChannels(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getFilteredChannels()));
    }

    public Optional<List<String>> getDetectedMods(Player player) {
        return player == null ? Optional.empty() : getDetectedMods(player.getUniqueId());
    }

    public Optional<List<String>> getDetectedMods(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getDetectedMods()));
    }

    public Optional<List<String>> getAlertedMods(Player player) {
        return player == null ? Optional.empty() : getAlertedMods(player.getUniqueId());
    }

    public Optional<List<String>> getAlertedMods(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getAlertedMods()));
    }

    public Optional<List<String>> getAlertedKeys(Player player) {
        return player == null ? Optional.empty() : getAlertedKeys(player.getUniqueId());
    }

    public Optional<List<String>> getAlertedKeys(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getAlertedKeys()));
    }

    public Optional<List<String>> getAlertedCombinations(Player player) {
        return player == null ? Optional.empty() : getAlertedCombinations(player.getUniqueId());
    }

    public Optional<List<String>> getAlertedCombinations(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getAlertedCombinations()));
    }

    public Optional<List<String>> getViolations(Player player) {
        return player == null ? Optional.empty() : getViolations(player.getUniqueId());
    }

    public Optional<List<String>> getViolations(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getViolations()));
    }

    public Optional<List<String>> getSessionViolations(Player player) {
        return player == null ? Optional.empty() : getSessionViolations(player.getUniqueId());
    }

    public Optional<List<String>> getSessionViolations(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getSessionViolations()));
    }

    public Optional<List<String>> getLastTranslatedKeys(Player player) {
        return player == null ? Optional.empty() : getLastTranslatedKeys(player.getUniqueId());
    }

    public Optional<List<String>> getLastTranslatedKeys(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getLastTranslatedKeys()));
    }

    public Optional<List<String>> getLastMissingKeys(Player player) {
        return player == null ? Optional.empty() : getLastMissingKeys(player.getUniqueId());
    }

    public Optional<List<String>> getLastMissingKeys(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> copyStrings(p.getLastMissingKeys()));
    }

    public Optional<ProbeStatus> getProbeStatus(Player player) {
        return player == null ? Optional.empty() : getProbeStatus(player.getUniqueId());
    }

    public Optional<ProbeStatus> getProbeStatus(UUID uniqueId) {
        return getProfile(uniqueId).map(PlayerProfile::getProbeStatus);
    }

    public Optional<Boolean> isAlreadyPunished(Player player) {
        return player == null ? Optional.empty() : isAlreadyPunished(player.getUniqueId());
    }

    public Optional<Boolean> isAlreadyPunished(UUID uniqueId) {
        return getProfile(uniqueId).map(PlayerProfile::isAlreadyPunished);
    }

    public Optional<Boolean> isInitialChannelsRegistered(Player player) {
        return player == null ? Optional.empty() : isInitialChannelsRegistered(player.getUniqueId());
    }

    public Optional<Boolean> isInitialChannelsRegistered(UUID uniqueId) {
        return getProfile(uniqueId).map(PlayerProfile::isInitialChannelsRegistered);
    }

    public Optional<Instant> getJoinTime(Player player) {
        return player == null ? Optional.empty() : getJoinTime(player.getUniqueId());
    }

    public Optional<Instant> getJoinTime(UUID uniqueId) {
        return getProfile(uniqueId).map(p -> Instant.ofEpochMilli(p.getJoinTimeMillis()));
    }

    public boolean isBedrock(Player player) {
        return player != null && requirePlugin().isBedrock(player);
    }

    public Optional<Boolean> isBedrock(UUID uniqueId) {
        if (uniqueId == null) {
            return Optional.empty();
        }
        AntiSpoofPlugin plugin = requirePlugin();
        Player player = plugin.getServer().getPlayer(uniqueId);
        return player == null ? Optional.empty() : Optional.of(plugin.isBedrock(player));
    }

    public Optional<String> getOperatingSystem(UUID uniqueId) {
        return Optional.empty();
    }

    public Optional<String> getOperatingSystem(Player player) {
        return Optional.empty();
    }

    public Optional<OsInfo> getOperatingSystemInfo(UUID uniqueId) {
        return Optional.empty();
    }

    public Optional<OsInfo> getOperatingSystemInfo(Player player) {
        return Optional.empty();
    }

    public void addViolation(Player player, String sourcePlugin, String reason) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(sourcePlugin, "sourcePlugin");
        Objects.requireNonNull(reason, "reason");
        String src = sanitize(sourcePlugin);
        String rsn = sanitize(reason);
        if (src.isEmpty() || rsn.isEmpty()) {
            throw new IllegalArgumentException("sourcePlugin and reason must not be blank");
        }
        requirePlugin().reportExternalViolation(player, src, rsn);
    }

    public void setBypassed(Player player, boolean bypassed, long durationMillis) {
        Objects.requireNonNull(player, "player");
        requirePlugin().setBypassed(player.getUniqueId(), bypassed, durationMillis);
    }

    public CompletableFuture<Integer> getHistoricalViolationCount(UUID uniqueId) {
        return uniqueId == null ? CompletableFuture.completedFuture(0) : requirePlugin().getHistoricalViolationCount(uniqueId);
    }

    public Set<String> getKnownViolationTypes() {
        ConfigManager cfg = requirePlugin().getConfigManager();
        return cfg == null ? Set.of() : cfg.getKnownViolationTypes();
    }

    public boolean isBypassed(UUID uniqueId) {
        return uniqueId != null && requirePlugin().isBypassed(uniqueId);
    }

    public Optional<Long> getThreatLevel(UUID uniqueId) {
        return uniqueId == null ? Optional.empty() : requirePlugin().getThreatLevel(uniqueId);
    }

    public void resetThreatLevel(Player moderator, UUID target, String reason) {
        Objects.requireNonNull(moderator, "moderator");
        Objects.requireNonNull(target, "target");
        String rsn = sanitize(reason);
        if (rsn.isEmpty()) {
            throw new IllegalArgumentException("reason must not be blank");
        }
        requirePlugin().resetThreatLevel(moderator, target, rsn);
    }

    public void modifyThreatLevel(Player moderator, UUID target, int delta, String reason) {
        Objects.requireNonNull(moderator, "moderator");
        Objects.requireNonNull(target, "target");
        String rsn = sanitize(reason);
        if (rsn.isEmpty()) {
            throw new IllegalArgumentException("reason must not be blank");
        }
        requirePlugin().modifyThreatLevel(moderator, target, delta, rsn);
    }

    private void onViolationReported(ViolationReportedEvent event) {
        Optional<PlayerSnapshot> snap = getPlayerSnapshot(event.getPlayer().getUniqueId());
        Bukkit.getPluginManager().callEvent(new AntiSpoofViolationEvent(
            event.getPlayer(),
            event.getViolationType(),
            event.getReason(),
            event.getBrand(),
            snap.orElse(null)
        ));
    }

    private void onIdentityAnomalyDetected(IdentityAnomalyInternalEvent event) {
        Bukkit.getPluginManager().callEvent(new IdentityAnomalyEvent(
            event.getPlayer(),
            event.getType(),
            event.getDescription(),
            event.getContext()
        ));
    }

    private PlayerSnapshot buildSnapshot(AntiSpoofPlugin plugin, UUID uniqueId, PlayerProfile profile) {
        List<String> channels = List.copyOf(new ArrayList<>(profile.getChannels()));
        List<String> detectedMods = List.copyOf(new ArrayList<>(profile.getDetectedMods()));
        List<String> violations = List.copyOf(new ArrayList<>(profile.getViolations()));
        List<String> filteredChannels = List.copyOf(new ArrayList<>(profile.getFilteredChannels()));

        Player online = plugin.getServer().getPlayer(uniqueId);
        OfflinePlayer offline = online != null ? online : plugin.getServer().getOfflinePlayer(uniqueId);
        String name = offline != null ? offline.getName() : null;

        String brand = plugin.getPlayerBrands().get(uniqueId);
        String version = plugin.getPlayerVersions().get(uniqueId);
        String locale = plugin.getPlayerLocales().get(uniqueId);
        OsInfo osInfo = plugin.getOsInfo(uniqueId);
        String osName = osInfo != null ? osInfo.getOsName() : null;

        ProxySnapshot proxy = buildProxySnapshot(plugin, profile);
        return new PlayerSnapshot(
            uniqueId,
            name,
            brand,
            version,
            locale,
            osName,
            channels,
            filteredChannels,
            detectedMods,
            violations,
            proxy,
            profile.isAlreadyPunished(),
            Instant.ofEpochMilli(profile.getJoinTimeMillis())
        );
    }

    private ProxySnapshot buildProxySnapshot(AntiSpoofPlugin plugin, PlayerProfile profile) {
        return null;
    }

    private Optional<PlayerProfile> getProfile(UUID uniqueId) {
        return uniqueId == null ? Optional.empty() : Optional.ofNullable(requirePlugin().getPlayerProfiles().get(uniqueId));
    }

    private static List<String> copyStrings(Iterable<String> src) {
        if (src == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String s : src) {
            if (s != null) {
                out.add(s);
            }
        }
        return List.copyOf(out);
    }

    private AntiSpoofPlugin requirePlugin() {
        AntiSpoofPlugin plugin = pluginRef.get();
        if (plugin == null) {
            throw new IllegalStateException("AntiSpoofAPI has not been initialized yet");
        }
        return plugin;
    }

    private static String sanitize(String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        if (trimmed.length() > 256) {
            trimmed = trimmed.substring(0, 256);
        }
        return trimmed.replaceAll("[\\r\\n]+", " ");
    }
}
