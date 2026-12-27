package com.chauw9.packet;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.util.KnownPack;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientPluginMessage;
import com.github.retrooper.packetevents.wrapper.configuration.client.WrapperConfigClientSelectKnownPacks;
import com.github.retrooper.packetevents.wrapper.handshaking.client.WrapperHandshakingClientHandshake;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPluginMessage;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientSettings;
import com.chauw9.config.BrandRuleConfig;
import com.chauw9.config.ConfigManager;
import com.chauw9.core.AntiSpoofPlugin;
import com.chauw9.core.ViolationType;
import com.chauw9.data.PlayerProfile;
import com.chauw9.util.SchedulerUtil;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Intercepts Handshake virtual host, Configuration & Play plugin messages (minecraft:brand,
 * minecraft:register, minecraft:unregister, mod API channels), and client locale settings
 * (reconstructed from llIIlIIIIlIllll + llIlIIIlIIIIlIl).
 */
public final class BrandChannelListener extends PacketListenerAbstract implements Listener {
    private final AntiSpoofPlugin plugin;
    private final Map<String, String> pendingVirtualHostByName = new ConcurrentHashMap<>();
    private final Map<UUID, List<String>> configPacketTrace = new ConcurrentHashMap<>();
    private final Set<UUID> pendingVerification = ConcurrentHashMap.newKeySet();
    private final Map<UUID, PendingJoin> pendingReady = new ConcurrentHashMap<>();
    private final Map<UUID, Location> returnLocations = new ConcurrentHashMap<>();

    private static final class PendingJoin {
        final boolean modernClient;
        final AtomicBoolean started = new AtomicBoolean();
        volatile boolean limboReady = true;
        volatile boolean readySignalReceived;
        ScheduledTask fallbackTask;
        ScheduledTask settleTask;

        PendingJoin(boolean modernClient) {
            this.modernClient = modernClient;
        }

        void cancelTasks() {
            SchedulerUtil.cancelQuietly(fallbackTask);
            SchedulerUtil.cancelQuietly(settleTask);
        }
    }

    public BrandChannelListener(AntiSpoofPlugin plugin) {
        super(PacketListenerPriority.NORMAL);
        this.plugin = plugin;
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Handshaking.Client.HANDSHAKE) {
            WrapperHandshakingClientHandshake hs = new WrapperHandshakingClientHandshake(event);
            String host = hs.getServerAddress();
            int port = hs.getServerPort();
            String combined = (host == null ? "" : host) + ":" + port;
            if (event.getUser() != null && event.getUser().getName() != null) {
                pendingVirtualHostByName.put(event.getUser().getName().toLowerCase(Locale.ROOT), combined);
            }
            return;
        }

        UUID uuid = event.getUser() != null ? event.getUser().getUUID() : null;
        if (uuid == null) {
            return;
        }

        if (type == PacketType.Configuration.Client.PLUGIN_MESSAGE) {
            WrapperConfigClientPluginMessage msg = new WrapperConfigClientPluginMessage(event);
            recordConfigPacket(uuid, "PLUGIN_MSG(" + msg.getChannelName() + ",len=" + (msg.getData() == null ? 0 : msg.getData().length) + ")");
            handlePluginMessage(uuid, msg.getChannelName(), msg.getData());
        } else if (type == PacketType.Configuration.Client.CLIENT_SETTINGS) {
            recordConfigPacket(uuid, "CLIENT_SETTINGS");
        } else if (type == PacketType.Configuration.Client.SELECT_KNOWN_PACKS) {
            WrapperConfigClientSelectKnownPacks kp = new WrapperConfigClientSelectKnownPacks(event);
            List<String> packs = new ArrayList<>();
            if (kp.getKnownPacks() != null) {
                for (KnownPack p : kp.getKnownPacks()) {
                    packs.add(p.getNamespace() + ":" + p.getId() + "@" + p.getVersion());
                }
            }
            recordConfigPacket(uuid, "KNOWN_PACKS" + packs);
        } else if (type == PacketType.Configuration.Client.CONFIGURATION_END_ACK) {
            recordConfigPacket(uuid, "CONFIG_END_ACK");
            List<String> trace = configPacketTrace.get(uuid);
            if (trace != null && plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[ConfigTrace] " + event.getUser().getName() + " seq=" + trace);
            }
        } else if (type == PacketType.Play.Client.PLUGIN_MESSAGE) {
            WrapperPlayClientPluginMessage msg = new WrapperPlayClientPluginMessage(event);
            handlePluginMessage(uuid, msg.getChannelName(), msg.getData());
        } else if (type == PacketType.Play.Client.CLIENT_SETTINGS) {
            WrapperPlayClientSettings settings = new WrapperPlayClientSettings(event);
            if (settings.getLocale() != null && !settings.getLocale().isBlank()) {
                plugin.getPlayerLocales().put(uuid, settings.getLocale());
            }
        } else if (type == PacketType.Play.Client.PLAYER_LOADED) {
            handleClientReadySignal(uuid, true);
        } else if (type == PacketType.Play.Client.TELEPORT_CONFIRM) {
            handleClientReadySignal(uuid, false);
        }
    }

    private void recordConfigPacket(UUID uuid, String label) {
        configPacketTrace.computeIfAbsent(uuid, k -> java.util.Collections.synchronizedList(new ArrayList<>())).add(label);
    }

    private void handlePluginMessage(UUID uuid, String channel, byte[] data) {
        if (channel == null || channel.isBlank()) {
            return;
        }
        String normChannel = channel.toLowerCase(Locale.ROOT);
        PlayerProfile profile = plugin.getOrCreateProfile(uuid);

        if ("minecraft:brand".equals(normChannel) || "mc|brand".equals(normChannel)) {
            String brand = decodeVarIntString(data);
            if (!brand.isBlank()) {
                plugin.getPlayerBrands().put(uuid, brand);
            }
            profile.addChannel(normChannel, false);
            return;
        }

        if ("minecraft:register".equals(normChannel) || "register".equals(normChannel)) {
            profile.setInitialChannelsRegistered(true);
            String payload = new String(data == null ? new byte[0] : data, StandardCharsets.UTF_8);
            for (String ch : payload.split("\0")) {
                if (!ch.isBlank()) {
                    String lower = ch.trim().toLowerCase(Locale.ROOT);
                    boolean filtered = !plugin.getConfigManager().getVanillaAllowedChannels().contains(lower);
                    profile.addChannel(lower, filtered);
                }
            }
            return;
        }

        boolean filtered = !plugin.getConfigManager().getVanillaAllowedChannels().contains(normChannel);
        profile.addChannel(normChannel, filtered);

        // Forward client-specific channels (Badlion, Lunar Apollo, Feather, LabyMod) to ClientApiHookManager
        if (plugin.getClientApiHookManager() != null) {
            plugin.getClientApiHookManager().handleChannelPayload(uuid, normChannel, data);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLogin(PlayerLoginEvent event) {
        String host = event.getHostname();
        if (host != null && !host.isBlank()) {
            PlayerProfile profile = plugin.getOrCreateProfile(event.getPlayer().getUniqueId());
            profile.setVirtualHost(host);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        PlayerProfile profile = plugin.getOrCreateProfile(uuid);

        plugin.getSurgeGuardManager().recordJoin();
        if (profile.getVirtualHost() == null) {
            String fromHs = pendingVirtualHostByName.remove(player.getName().toLowerCase(Locale.ROOT));
            if (fromHs != null) {
                profile.setVirtualHost(fromHs);
            }
        }
        if (player.getClientBrandName() != null && !player.getClientBrandName().isBlank()) {
            plugin.getPlayerBrands().putIfAbsent(uuid, player.getClientBrandName());
        }
        plugin.getPlayerVersions().put(uuid, detectProtocolVersionLabel(player));
        if (player.locale() != null) {
            plugin.getPlayerLocales().putIfAbsent(uuid, player.locale().toString());
        }

        boolean shouldGate = !plugin.isBypassed(uuid)
            && !player.hasPermission("antispoof.bypass")
            && !plugin.isBedrock(player)
            && plugin.getConfigManager().isTranslatableEnabled()
            && !plugin.getSurgeGuardManager().isSurgeActive();

        if (!shouldGate) {
            long delayTicks = Math.max(20L, plugin.getConfigManager().getDelayInSeconds() * 20L);
            SchedulerUtil.runEntityDelayed(plugin, player, () -> {
                if (!player.isOnline() || plugin.isBypassed(uuid)) {
                    return;
                }
                evaluatePlayerChecks(player);
            }, delayTicks);
            return;
        }

        PendingJoin prev = pendingReady.remove(uuid);
        if (prev != null) {
            prev.cancelTasks();
        }
        boolean modernClient = isModernPlayerLoadedClient(player);
        PendingJoin pending = new PendingJoin(modernClient);
        pendingVerification.add(uuid);
        pendingReady.put(uuid, pending);

        Location limbo = plugin.getConfigManager().getLimboLocation();
        if (limbo != null) {
            Location back = player.getLocation().clone();
            boolean crossWorld = back.getWorld() != limbo.getWorld();
            returnLocations.put(uuid, back);
            pending.limboReady = false;
            plugin.getLogger().info("[JoinCheck] Sending " + player.getName() + " to limbo ("
                + limbo.getWorld().getName() + " " + limbo.getBlockX() + "," + limbo.getBlockY() + "," + limbo.getBlockZ() + ")");
            player.teleportAsync(limbo).thenAccept(ok -> {
                if (pendingReady.get(uuid) != pending || pending.started.get()) {
                    return;
                }
                if (ok && crossWorld) {
                    pending.readySignalReceived = false;
                    pending.limboReady = true;
                    return;
                }
                if (!ok) {
                    returnLocations.remove(uuid);
                    plugin.getLogger().warning("[JoinCheck] Failed to teleport " + player.getName() + " to limbo, verifying in place.");
                }
                pending.limboReady = true;
                if (pending.readySignalReceived) {
                    scheduleOrTriggerReady(pending, uuid);
                }
            });
        }

        long maxWaitTicks = plugin.getConfigManager().getProbeMaxReadyWaitTicks();
        plugin.getLogger().info("[JoinCheck] Holding " + player.getName()
            + " until terrain load completes (limbo=" + (limbo != null)
            + ", playerLoaded=" + modernClient + ", maxWait=" + maxWaitTicks + "t)");
        pending.fallbackTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> triggerJoinChecks(uuid), maxWaitTicks);
    }

    private void handleClientReadySignal(UUID uuid, boolean isPlayerLoaded) {
        PendingJoin pending = pendingReady.get(uuid);
        if (pending == null || pending.started.get()) {
            return;
        }
        if (isPlayerLoaded) {
            if (!pending.limboReady) {
                pending.readySignalReceived = true;
                return;
            }
            triggerJoinChecks(uuid);
            return;
        }
        if (!pending.modernClient) {
            if (!pending.limboReady) {
                pending.readySignalReceived = true;
                return;
            }
            scheduleOrTriggerReady(pending, uuid);
        }
    }

    private void scheduleOrTriggerReady(PendingJoin pending, UUID uuid) {
        if (pending.modernClient) {
            triggerJoinChecks(uuid);
            return;
        }
        if (pending.settleTask == null) {
            Player player = plugin.getServer().getPlayer(uuid);
            if (player != null) {
                pending.settleTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> triggerJoinChecks(uuid), 20L);
            }
        }
    }

    private void triggerJoinChecks(UUID uuid) {
        PendingJoin pending = pendingReady.remove(uuid);
        if (pending == null || !pending.started.compareAndSet(false, true)) {
            return;
        }
        pending.cancelTasks();
        Player player = plugin.getServer().getPlayer(uuid);
        if (player == null || !player.isOnline()) {
            releaseVerification(uuid, "offline");
            return;
        }
        SchedulerUtil.runEntity(plugin, player, () -> {
            if (!player.isOnline()) {
                releaseVerification(uuid, "offline");
                return;
            }
            if (plugin.isBypassed(uuid) || player.hasPermission("antispoof.bypass")) {
                releaseVerification(uuid, "bypass");
                return;
            }
            evaluatePlayerChecks(player);
            if (plugin.getOrCreateProfile(uuid).isAlreadyPunished()) {
                releaseVerification(uuid, "punished-by-brand-check");
                return;
            }
            if (plugin.getSurgeGuardManager().isSurgeActive() || plugin.getTranslationProbeManager() == null) {
                releaseVerification(uuid, "skipped");
                return;
            }
            plugin.getTranslationProbeManager().runAllModProbes(player, null);
            if (!plugin.getTranslationProbeManager().isProbing(uuid)) {
                releaseVerification(uuid, "no-probe-started");
            }
        });
    }

    public boolean isPendingVerification(UUID uuid) {
        return uuid != null && pendingVerification.contains(uuid);
    }

    public void releaseVerification(UUID uuid, String reason) {
        if (uuid == null) {
            return;
        }
        PendingJoin pending = pendingReady.remove(uuid);
        if (pending != null) {
            pending.cancelTasks();
        }
        Location back = returnLocations.remove(uuid);
        boolean wasPending = pendingVerification.remove(uuid);
        if (wasPending || back != null) {
            Player player = plugin.getServer().getPlayer(uuid);
            if (back != null && back.getWorld() != null && player != null && player.isOnline()) {
                boolean immediate = "quit".equals(reason)
                    || "shutdown".equals(reason)
                    || "timeout-kick".equals(reason)
                    || "punished-by-brand-check".equals(reason)
                    || plugin.getOrCreateProfile(uuid).isAlreadyPunished();
                if (immediate) {
                    try {
                        player.teleport(back);
                    } catch (Throwable ignored) {
                    }
                } else {
                    player.teleportAsync(back);
                }
            }
            String name = player != null ? player.getName() : uuid.toString();
            if ("clean".equals(reason)) {
                plugin.getLogger().info("[JoinCheck] Released " + name + " into world"
                    + (back != null ? " (returned from limbo, CLEAN)" : " (CLEAN)"));
            } else if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().info("[JoinCheck] Released " + name + " (" + reason + ")");
            }
        }
    }

    public void releaseAll() {
        for (UUID u : new ArrayList<>(pendingVerification)) {
            releaseVerification(u, "shutdown");
        }
        for (UUID u : new ArrayList<>(returnLocations.keySet())) {
            releaseVerification(u, "shutdown");
        }
    }

    private boolean isModernPlayerLoadedClient(Player player) {
        try {
            var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user != null && user.getClientVersion() != null) {
                return !user.getClientVersion().isOlderThan(ClientVersion.V_1_21_4);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public void evaluatePlayerChecks(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        ConfigManager cfg = plugin.getConfigManager();
        PlayerProfile profile = plugin.getOrCreateProfile(uuid);

        String brand = plugin.getPlayerBrand(player);
        Set<String> channels = profile.getChannels();
        boolean bedrock = plugin.isBedrock(player);

        // 1. Virtual host check
        if (cfg.getBlockedVirtualHostRule().isEnabled() && profile.getVirtualHost() != null) {
            String hostLower = profile.getVirtualHost().toLowerCase(Locale.ROOT);
            for (String blocked : cfg.getBlockedVirtualHosts()) {
                if (hostLower.contains(blocked)) {
                    plugin.flagPlayer(player, ViolationType.BLOCKED_VIRTUAL_HOST, "Connected via blocked virtual host: " + profile.getVirtualHost());
                    break;
                }
            }
        }

        // 2. Geyser spoof check
        if (cfg.getGeyserSpoofRule().isEnabled() && brand != null && brand.toLowerCase(Locale.ROOT).contains("geyser") && !bedrock) {
            plugin.flagPlayer(player, ViolationType.GEYSER_SPOOF, "Claimed Geyser brand without Floodgate/Bedrock session");
        }

        // 3. No brand check
        if (cfg.getNoBrandRule().isEnabled() && (brand == null || brand.isBlank()) && !bedrock) {
            plugin.flagPlayer(player, ViolationType.NO_BRAND, "No client brand received after join delay");
        }

        // 4. Vanilla spoof check (claims vanilla but registers non-vanilla channels)
        if (cfg.getVanillaSpoofRule().isEnabled() && brand != null && "vanilla".equalsIgnoreCase(brand.trim())) {
            List<String> extra = new ArrayList<>();
            for (String ch : channels) {
                if (!cfg.getVanillaAllowedChannels().contains(ch.toLowerCase(Locale.ROOT))) {
                    extra.add(ch);
                }
            }
            if (!extra.isEmpty()) {
                plugin.flagPlayer(player, ViolationType.VANILLA_WITH_CHANNELS, "Vanilla brand with extra channels: " + String.join(", ", extra));
            }
        }

        // 5. Blocked channels check
        if (cfg.getBlockedChannelRule().isEnabled()) {
            for (String ch : channels) {
                if (cfg.getBlockedChannels().contains(ch.toLowerCase(Locale.ROOT))) {
                    plugin.flagPlayer(player, ViolationType.BLOCKED_CHANNEL, "Blocked plugin channel registered: " + ch);
                }
            }
        }

        // 6. Channel whitelist check
        if (cfg.getChannelWhitelistRule().isEnabled() && !cfg.getWhitelistedChannels().isEmpty()) {
            for (String ch : channels) {
                if (!cfg.getWhitelistedChannels().contains(ch.toLowerCase(Locale.ROOT))) {
                    plugin.flagPlayer(player, ViolationType.CHANNEL_WHITELIST, "Non-whitelisted plugin channel: " + ch);
                }
            }
        }

        // 7. Brand rule matching (required channels, blocked channels, allowed/unknown brand)
        if (brand != null && !brand.isBlank()) {
            String lowerBrand = brand.toLowerCase(Locale.ROOT);
            BrandRuleConfig matched = null;
            for (BrandRuleConfig rule : cfg.getBrandRules().values()) {
                if (!rule.isEnabled()) continue;
                for (String m : rule.getBrandMatchers()) {
                    if (lowerBrand.contains(m.toLowerCase(Locale.ROOT))) {
                        matched = rule;
                        break;
                    }
                }
                if (matched != null) break;
            }
            if (matched == null) {
                if (cfg.getUnknownBrandRule().isEnabled()) {
                    plugin.flagPlayer(player, ViolationType.UNKNOWN_BRAND, "Unknown client brand: " + brand);
                }
            } else {
                if (!matched.isAllowed()) {
                    plugin.flagPlayer(player, ViolationType.CLIENT_BRAND, "Disallowed client brand: " + brand);
                }
                for (String req : matched.getRequiredChannels()) {
                    if (!channels.contains(req.toLowerCase(Locale.ROOT))) {
                        plugin.flagPlayer(player, ViolationType.MISSING_REQUIRED_CHANNELS,
                            "Brand '" + matched.getId() + "' missing required channel: " + req);
                    }
                }
                for (String blk : matched.getBlockedChannels()) {
                    if (channels.contains(blk.toLowerCase(Locale.ROOT))) {
                        plugin.flagPlayer(player, ViolationType.BLOCKED_CHANNEL,
                            "Brand '" + matched.getId() + "' registered forbidden channel: " + blk);
                    }
                }
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        configPacketTrace.remove(uuid);
        releaseVerification(uuid, "quit");
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!isPendingVerification(event.getPlayer().getUniqueId())) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        if (from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ()) {
            event.setTo(new Location(from.getWorld(), from.getX(), from.getY(), from.getZ(), to.getYaw(), to.getPitch()));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (isPendingVerification(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (isPendingVerification(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (isPendingVerification(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (isPendingVerification(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player p && isPendingVerification(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player p && isPendingVerification(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player p && isPendingVerification(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onAttack(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player p && isPendingVerification(p.getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (isPendingVerification(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (isPendingVerification(event.getPlayer().getUniqueId())) event.setCancelled(true);
    }

    private String detectProtocolVersionLabel(Player player) {
        try {
            var user = com.github.retrooper.packetevents.PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user != null && user.getClientVersion() != null) {
                return user.getClientVersion().getReleaseName();
            }
        } catch (Throwable ignored) {
        }
        return String.valueOf(player.getProtocolVersion());
    }

    private static String decodeVarIntString(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        int idx = 0;
        int len = 0;
        int shift = 0;
        while (idx < data.length && idx < 5) {
            byte b = data[idx++];
            len |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        if (len > 0 && idx + len <= data.length) {
            return new String(data, idx, len, StandardCharsets.UTF_8).trim();
        }
        return new String(data, StandardCharsets.UTF_8).trim();
    }
}
