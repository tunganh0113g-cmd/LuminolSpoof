package com.chauw9.probe;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.nbt.NBT;
import com.github.retrooper.packetevents.protocol.nbt.NBTByte;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.nbt.NBTInt;
import com.github.retrooper.packetevents.protocol.nbt.NBTList;
import com.github.retrooper.packetevents.protocol.nbt.NBTString;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.world.blockentity.BlockEntityTypes;
import com.github.retrooper.packetevents.protocol.world.states.WrappedBlockState;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientNameItem;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientUpdateSign;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockChange;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBlockEntityData;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCloseWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenSignEditor;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerOpenWindow;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;
import com.chauw9.config.ModProbeRule;
import com.chauw9.core.AntiSpoofPlugin;
import com.chauw9.core.ViolationType;
import com.chauw9.data.LogType;
import com.chauw9.data.PlayerProfile;
import com.chauw9.data.ProbeKeyType;
import com.chauw9.data.ProbeStatus;
import com.chauw9.util.SchedulerUtil;
import com.chauw9.util.TextUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * AntiSpoof Sign & Anvil translation/keybind probing engine.
 * Uses virtual PacketEvents probes with Canary + Nonce + Double-Probe verification
 * and group-packed empty-fallback narrowing for fast detection.
 */
public final class TranslationProbeManager extends PacketListenerAbstract implements Listener {
    public static final String MARKER_START = "\u27E6"; // ⟦
    public static final String MARKER_END = "\u27E7";   // ⟧
    public static final String ANVIL_SEP = "\t";
    public static final String[] BASELINE_VANILLA_KEYS = {
        "gui.stats",
        "selectServer.refresh",
        "itemGroup.combat",
        "narrator.screen.title"
    };
    private static final int SIGN_DATA_LINES = 3; // Line 0 reserved for canary
    private static final int MAX_SIGN_GROUP_SIZE = 40;
    private static final int MAX_SIGN_GROUP_CHARS = 320; // Stays under 384-char ServerboundSignUpdatePacket limit even on raw-key echo
    private static final int MAX_ANVIL_GROUP_SIZE = 160;
    private static final int ANVIL_MAX_EDIT_LEN = 50;
    private static final int ANVIL_MENU_TYPE_ID = 8;
    private static final String SINGLE_FALLBACK = "^~";
    private static final char[] LOWER_ALNUM = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private final AntiSpoofPlugin plugin;
    private final Map<UUID, ActiveSignSession> activeSignSessions = new ConcurrentHashMap<>();
    private final Map<UUID, ActiveAnvilSession> activeAnvilSessions = new ConcurrentHashMap<>();
    private final AtomicInteger anvilWindowIdGen = new AtomicInteger(90);

    private static final class ActiveSignSession {
        final Vector3i fakePos;
        final List<ProbeEntry> allEntries;
        final Deque<List<ProbeEntry>> queue = new ArrayDeque<>();
        final Set<String> matchedKeys = new LinkedHashSet<>();
        final Set<String> translated = new LinkedHashSet<>();
        final Set<String> missing = new LinkedHashSet<>();
        final CommandSender requester;
        final boolean manual;
        final boolean runAnvilAfter;
        final AtomicInteger batchSeq = new AtomicInteger();

        boolean fallbackBroken;
        List<List<ProbeEntry>> currentGroups = List.of();
        int currentBatchId;
        int currentBatchRetries;
        String currentNonce;
        String currentVanillaKey;
        String currentCanaryKey;
        boolean awaiting;
        ScheduledTask closeTask;
        ScheduledTask timeoutTask;

        ActiveSignSession(
            Vector3i fakePos,
            List<ProbeEntry> allEntries,
            CommandSender requester,
            boolean manual,
            boolean runAnvilAfter
        ) {
            this.fakePos = fakePos;
            this.allEntries = allEntries;
            this.requester = requester;
            this.manual = manual;
            this.runAnvilAfter = runAnvilAfter;
        }
    }

    private static final class ActiveAnvilSession {
        final int windowId;
        final Deque<List<ProbeEntry>> queue = new ArrayDeque<>();
        final Set<String> matchedKeys;
        final CommandSender requester;
        final boolean manual;
        final boolean includeBaseline;
        final AtomicInteger batchSeq = new AtomicInteger();

        boolean windowOpen;
        boolean fallbackBroken;
        boolean awaitingBaseline;
        List<ProbeEntry> currentGroup = List.of();
        ProbeEntry baselineEntry;
        int currentBatchId;
        int currentBatchRetries;
        String currentNonce;
        boolean awaiting;
        ScheduledTask closeTask;
        ScheduledTask timeoutTask;

        ActiveAnvilSession(
            int windowId,
            Set<String> matchedKeys,
            CommandSender requester,
            boolean manual,
            boolean includeBaseline
        ) {
            this.windowId = windowId;
            this.matchedKeys = matchedKeys;
            this.requester = requester;
            this.manual = manual;
            this.includeBaseline = includeBaseline;
        }
    }

    private record ProbeEntry(String label, String key, ProbeKeyType type, ModProbeRule rule) {
    }

    public TranslationProbeManager(AntiSpoofPlugin plugin) {
        super(PacketListenerPriority.NORMAL);
        this.plugin = plugin;
    }

    public static String generateCanaryKey() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        char[] buf = new char[8];
        for (int i = 0; i < 8; i++) {
            buf[i] = LOWER_ALNUM[r.nextInt(LOWER_ALNUM.length)];
        }
        return "key.antispoof." + new String(buf);
    }

    public static String generateNonce() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        char[] buf = new char[8];
        for (int i = 0; i < 8; i++) {
            buf[i] = HEX_CHARS[r.nextInt(HEX_CHARS.length)];
        }
        return new String(buf);
    }

    public static String randomVanillaBaselineKey() {
        return BASELINE_VANILLA_KEYS[ThreadLocalRandom.current().nextInt(BASELINE_VANILLA_KEYS.length)];
    }

    public void runAllModProbes(Player player, CommandSender requester) {
        if (player == null || !player.isOnline() || plugin.isBedrock(player)) {
            return;
        }
        if (!plugin.getConfigManager().isTranslatableEnabled()) {
            return;
        }
        List<ProbeEntry> modEntries = new ArrayList<>();
        for (ModProbeRule rule : plugin.getConfigManager().getModProbeRules().values()) {
            if (!rule.isEnabled() || rule.getKeys().isEmpty()) {
                continue;
            }
            for (String key : rule.getKeys()) {
                modEntries.add(new ProbeEntry(rule.getLabel(), key, rule.getKeyType(), rule));
            }
        }
        if (modEntries.isEmpty()) {
            return;
        }

        boolean runAnvil = plugin.getConfigManager().isAnvilProbeEnabled();
        plugin.getLogger().info("[TranslationProbe] Starting probe for " + player.getName() + " (" + modEntries.size() + " keys, anvil=" + runAnvil + ")");
        startSignSession(player, modEntries, requester, requester != null, true, runAnvil);
    }

    public void sendSingleKeyProbe(Player player, String key, ProbeKeyType type, CommandSender requester) {
        if (player == null || !player.isOnline()) {
            return;
        }
        ProbeEntry entry = new ProbeEntry("manual", key, type, null);
        startSignSession(player, List.of(entry), requester, true, false, plugin.getConfigManager().isAnvilProbeEnabled());
    }

    public void verifyModLabel(Player player, String label, CommandSender requester) {
        ModProbeRule rule = plugin.getConfigManager().getModProbeRules().get(label);
        if (rule == null) {
            if (requester != null) {
                requester.sendMessage(TextUtil.toComponent("&cUnknown mod probe label: &f" + label));
            }
            return;
        }
        List<ProbeEntry> entries = new ArrayList<>();
        for (String key : rule.getKeys()) {
            entries.add(new ProbeEntry(rule.getLabel(), key, rule.getKeyType(), rule));
        }
        startSignSession(player, entries, requester, true, false, false);
    }

    public void stopProbes(UUID uniqueId) {
        ActiveSignSession sign = activeSignSessions.remove(uniqueId);
        if (sign != null) {
            SchedulerUtil.cancelQuietly(sign.closeTask);
            SchedulerUtil.cancelQuietly(sign.timeoutTask);
            sign.awaiting = false;
        }
        ActiveAnvilSession anvil = activeAnvilSessions.remove(uniqueId);
        if (anvil != null) {
            SchedulerUtil.cancelQuietly(anvil.closeTask);
            SchedulerUtil.cancelQuietly(anvil.timeoutTask);
            anvil.awaiting = false;
        }
        if (plugin.getBrandChannelListener() != null) {
            plugin.getBrandChannelListener().releaseVerification(uniqueId, "stopped");
        }
    }

    private void startSignSession(
        Player player,
        List<ProbeEntry> entries,
        CommandSender requester,
        boolean manual,
        boolean allowGrouping,
        boolean runAnvilAfter
    ) {
        UUID uuid = player.getUniqueId();
        ActiveSignSession prev = activeSignSessions.remove(uuid);
        if (prev != null) {
            SchedulerUtil.cancelQuietly(prev.closeTask);
            SchedulerUtil.cancelQuietly(prev.timeoutTask);
            restoreFakeBlock(player, prev.fakePos);
        }

        PlayerProfile profile = plugin.getOrCreateProfile(uuid);
        profile.setProbeStatus(ProbeStatus.RUNNING);

        Location loc = player.getLocation();
        int fakeY = Math.max(loc.getWorld().getMinHeight(), loc.getBlockY() - 4);
        Vector3i fakePos = new Vector3i(loc.getBlockX(), fakeY, loc.getBlockZ());

        ActiveSignSession session = new ActiveSignSession(fakePos, entries, requester, manual, runAnvilAfter);
        List<ProbeEntry> translates = new ArrayList<>();
        for (ProbeEntry e : entries) {
            if (!allowGrouping || e.type() == ProbeKeyType.KEYBIND) {
                session.queue.addLast(List.of(e));
            } else {
                translates.add(e);
            }
        }
        if (!translates.isEmpty()) {
            for (List<ProbeEntry> chunk : chunkSignEntries(translates)) {
                session.queue.addLast(chunk);
            }
        }

        activeSignSessions.put(uuid, session);
        dispatchNextSignBatch(player, session);
    }

    private void dispatchNextSignBatch(Player player, ActiveSignSession session) {
        dispatchSignBatch(player, session, null);
    }

    private void dispatchSignBatch(Player player, ActiveSignSession session, List<List<ProbeEntry>> retryGroups) {
        UUID uuid = player.getUniqueId();
        if (activeSignSessions.get(uuid) != session) {
            return;
        }
        if (!player.isOnline()) {
            stopProbes(uuid);
            return;
        }

        List<List<ProbeEntry>> batch;
        if (retryGroups != null) {
            batch = retryGroups;
        } else {
            batch = new ArrayList<>(SIGN_DATA_LINES);
            while (batch.size() < SIGN_DATA_LINES) {
                List<ProbeEntry> group = pollNextGroup(session.queue, session.matchedKeys);
                if (group == null) {
                    break;
                }
                if (session.fallbackBroken && group.size() > 1) {
                    pushSingletonsFront(session.queue, group);
                    continue;
                }
                batch.add(group);
            }
            session.currentBatchRetries = 0;
        }

        if (batch.isEmpty()) {
            finishSignSession(player, session);
            return;
        }

        int batchId = session.batchSeq.incrementAndGet();
        session.currentBatchId = batchId;
        session.currentGroups = batch;
        session.currentNonce = generateNonce();
        session.currentVanillaKey = randomVanillaBaselineKey();
        session.currentCanaryKey = generateCanaryKey();
        session.awaiting = true;

        try {
            var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user == null) {
                activeSignSessions.remove(uuid);
                if (!session.manual && plugin.getBrandChannelListener() != null) {
                    plugin.getBrandChannelListener().releaseVerification(uuid, "no-user");
                }
                return;
            }
            WrappedBlockState signState = WrappedBlockState.getDefaultState(StateTypes.OAK_SIGN);
            user.sendPacket(new WrapperPlayServerBlockChange(session.fakePos, signState.getGlobalId()));

            NBTCompound root = buildSignBatchNbt(session);
            user.sendPacket(new WrapperPlayServerBlockEntityData(session.fakePos, BlockEntityTypes.SIGN, root));
            user.sendPacket(new WrapperPlayServerOpenSignEditor(session.fakePos, true));

            session.closeTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> {
                if (activeSignSessions.get(uuid) != session || session.currentBatchId != batchId || !session.awaiting || !player.isOnline()) {
                    return;
                }
                var u = PacketEvents.getAPI().getPlayerManager().getUser(player);
                if (u != null) {
                    u.sendPacket(new WrapperPlayServerCloseWindow(0));
                }
            }, 1L);
        } catch (Throwable t) {
            activeSignSessions.remove(uuid);
            restoreFakeBlock(player, session.fakePos);
            if (!session.manual && plugin.getBrandChannelListener() != null) {
                plugin.getBrandChannelListener().releaseVerification(uuid, "dispatch-error");
            }
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().warning("[TranslationProbe] Failed to dispatch sign probe to " + player.getName() + ": " + t.getMessage());
            }
            return;
        }

        long timeoutTicks = plugin.getConfigManager().getProbeTimeoutTicks();
        session.timeoutTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> {
            if (activeSignSessions.get(uuid) != session || session.currentBatchId != batchId || !session.awaiting) {
                return;
            }
            SchedulerUtil.cancelQuietly(session.closeTask);
            if (!player.isOnline()) {
                stopProbes(uuid);
                return;
            }
            int maxRetries = plugin.getConfigManager().getProbeMaxRetries();
            if (!session.manual && session.currentBatchRetries < maxRetries) {
                session.currentBatchRetries++;
                session.awaiting = false;
                plugin.getLogger().info("[TranslationProbe] Sign probe timed out for " + player.getName()
                    + ", retrying (" + session.currentBatchRetries + "/" + maxRetries + ")...");
                session.timeoutTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> {
                    if (activeSignSessions.get(uuid) == session) {
                        dispatchSignBatch(player, session, batch);
                    }
                }, 20L);
                return;
            }
            activeSignSessions.remove(uuid);
            restoreFakeBlock(player, session.fakePos);
            PlayerProfile profile = plugin.getOrCreateProfile(uuid);
            profile.setProbeStatus(ProbeStatus.FAILED);
            if (!session.manual) {
                String msg = "Translation sign probe timed out (no UpdateSign response after " + (session.currentBatchRetries + 1) + " attempts)";
                plugin.flagPlayer(player, ViolationType.TRANSLATE_TIMEOUT_ANY, msg);
                if (handleProbeTimeoutKick(player, msg)) {
                    return;
                }
            } else if (session.requester != null) {
                session.requester.sendMessage(TextUtil.toComponent("&eSign probe timed out for &f" + player.getName()));
            }
            if (session.runAnvilAfter && player.isOnline()) {
                startAnvilSession(player, session.allEntries, session.matchedKeys, session.requester, session.manual, true);
            } else if (!session.manual && plugin.getBrandChannelListener() != null) {
                plugin.getBrandChannelListener().releaseVerification(uuid, "timeout-continue");
            }
        }, timeoutTicks);
    }

    private void finishSignSession(Player player, ActiveSignSession session) {
        UUID uuid = player.getUniqueId();
        if (activeSignSessions.remove(uuid) != session) {
            return;
        }
        SchedulerUtil.cancelQuietly(session.closeTask);
        SchedulerUtil.cancelQuietly(session.timeoutTask);
        restoreFakeBlock(player, session.fakePos);

        PlayerProfile profile = plugin.getOrCreateProfile(uuid);
        profile.setLastProbeKeys(session.translated, session.missing);
        profile.setProbeStatus(ProbeStatus.CLEAN);
        plugin.getLogger().info("[TranslationProbe] Finished sign probe for " + player.getName()
            + " (translated=" + session.translated.size() + ", missing=" + session.missing.size() + ")");

        if (session.runAnvilAfter && player.isOnline()) {
            startAnvilSession(player, session.allEntries, session.matchedKeys, session.requester, session.manual, true);
        } else if (!session.manual && plugin.getBrandChannelListener() != null) {
            plugin.getBrandChannelListener().releaseVerification(uuid, "clean");
        }
    }

    private NBTCompound buildSignBatchNbt(ActiveSignSession session) {
        String escNonce = escapeJson(session.currentNonce);
        String escVanilla = escapeJson(session.currentVanillaKey);
        String escCanary = escapeJson(session.currentCanaryKey);
        String[] lineJsons = new String[4];

        // Line 0: exact OpenAntiSpoof Canary line
        lineJsons[0] = "{\"translate\":\"" + escCanary + "\","
            + "\"fallback\":\"" + MARKER_START + "%2$s|%1$s" + MARKER_END + "\","
            + "\"with\":[{\"text\":\"" + escNonce + "\"},{\"translate\":\"" + escVanilla + "\"}]}";

        // Lines 1..3: group-packed keys OR single-key Double-Probe / Keybind
        for (int i = 0; i < SIGN_DATA_LINES; i++) {
            String json;
            if (i < session.currentGroups.size()) {
                List<ProbeEntry> group = session.currentGroups.get(i);
                if (group.size() == 1) {
                    ProbeEntry e = group.get(0);
                    String escKey = escapeJson(e.key());
                    if (e.type() == ProbeKeyType.KEYBIND) {
                        json = "{\"keybind\":\"" + escKey + "\"}";
                    } else if (session.fallbackBroken) {
                        json = "{\"translate\":\"" + escKey + "\"}";
                    } else {
                        // Double-probe with nonce/vanilla first to protect against right-edge truncation
                        json = "{\"translate\":\"" + escKey + "\","
                            + "\"fallback\":\"" + MARKER_START + "%1$s|%2$s|%3$s" + MARKER_END + "\","
                            + "\"with\":[{\"text\":\"" + escNonce + "\"},{\"translate\":\"" + escVanilla + "\"},{\"translate\":\"" + escKey + "\"}]}";
                    }
                } else {
                    StringBuilder sb = new StringBuilder();
                    sb.append("{\"text\":\"").append(MARKER_START).append(escNonce).append("|\"").append(",\"extra\":[");
                    for (int k = 0; k < group.size(); k++) {
                        if (k > 0) sb.append(',');
                        sb.append("{\"translate\":\"").append(escapeJson(group.get(k).key())).append("\",\"fallback\":\"\"}");
                    }
                    sb.append(",{\"text\":\"").append(MARKER_END).append("\"}]}");
                    json = sb.toString();
                }
            } else {
                json = "{\"text\":\"\"}";
            }
            lineJsons[i + 1] = json;
        }

        return buildSignNbt(session.fakePos, lineJsons);
    }

    public static NBTCompound buildSignNbt(Vector3i pos, String[] lineJsons) {
        // MC 1.21.5+ changed sign front_text.messages from JSON strings to inline NBT text components
        boolean useCompound = PacketEvents.getAPI().getServerManager().getVersion().isNewerThan(ServerVersion.V_1_21_4);
        return buildSignNbt(pos, lineJsons, useCompound);
    }

    static NBTCompound buildSignNbt(Vector3i pos, String[] lineJsons, boolean useCompound) {
        NBTCompound root = new NBTCompound();
        root.setTag("id", new NBTString("minecraft:sign"));
        root.setTag("x", new NBTInt(pos.getX()));
        root.setTag("y", new NBTInt(pos.getY()));
        root.setTag("z", new NBTInt(pos.getZ()));
        root.setTag("is_waxed", new NBTByte((byte) 0));

        NBTCompound frontText = new NBTCompound();
        frontText.setTag("has_glowing_text", new NBTByte((byte) 0));
        frontText.setTag("color", new NBTString("black"));

        if (useCompound) {
            NBTList<NBTCompound> messages = NBTList.createCompoundList();
            for (int i = 0; i < 4; i++) {
                String json = (lineJsons != null && i < lineJsons.length && lineJsons[i] != null)
                    ? lineJsons[i]
                    : "{\"text\":\"\"}";
                messages.addTag(parseComponentCompound(json));
            }
            frontText.setTag("messages", messages);
        } else {
            NBTList<NBTString> messages = NBTList.createStringList();
            for (int i = 0; i < 4; i++) {
                String json = (lineJsons != null && i < lineJsons.length && lineJsons[i] != null)
                    ? lineJsons[i]
                    : "{\"text\":\"\"}";
                messages.addTag(new NBTString(json));
                root.setTag("Text" + (i + 1), new NBTString(json));
            }
            frontText.setTag("messages", messages);
        }

        root.setTag("front_text", frontText);
        return root;
    }

    static NBTCompound parseComponentCompound(String json) {
        JsonElement el = JsonParser.parseString(json);
        if (el instanceof JsonObject) {
            return (NBTCompound) jsonToNbt(el);
        }
        NBTCompound wrapper = new NBTCompound();
        wrapper.setTag("text", new NBTString(el.getAsString()));
        return wrapper;
    }

    private static NBT jsonToNbt(JsonElement el) {
        if (el instanceof JsonObject obj) {
            NBTCompound c = new NBTCompound();
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                c.setTag(e.getKey(), jsonToNbt(e.getValue()));
            }
            return c;
        }
        if (el instanceof JsonArray arr) {
            NBTList<NBTCompound> list = NBTList.createCompoundList();
            for (JsonElement item : arr) {
                if (item instanceof JsonObject) {
                    list.addTag((NBTCompound) jsonToNbt(item));
                } else {
                    NBTCompound t = new NBTCompound();
                    t.setTag("text", new NBTString(item.getAsString()));
                    list.addTag(t);
                }
            }
            return list;
        }
        return new NBTString(el.getAsString());
    }

    private void startAnvilSession(
        Player player,
        List<ProbeEntry> entries,
        Set<String> alreadyMatched,
        CommandSender requester,
        boolean manual,
        boolean includeBaseline
    ) {
        UUID uuid = player.getUniqueId();
        ActiveAnvilSession prev = activeAnvilSessions.remove(uuid);
        if (prev != null) {
            SchedulerUtil.cancelQuietly(prev.closeTask);
            SchedulerUtil.cancelQuietly(prev.timeoutTask);
        }

        int winId = (anvilWindowIdGen.incrementAndGet() % 30) + 90;
        Set<String> matchedCopy = new LinkedHashSet<>(alreadyMatched);
        ActiveAnvilSession session = new ActiveAnvilSession(winId, matchedCopy, requester, manual, includeBaseline);

        // Group-pack remaining unmatched TRANSLATE keys to also catch Sign-only spoofers fast.
        List<ProbeEntry> remaining = new ArrayList<>();
        for (ProbeEntry e : entries) {
            if (!matchedCopy.contains(e.key()) && e.type() == ProbeKeyType.TRANSLATE) {
                remaining.add(e);
            }
        }
        for (List<ProbeEntry> chunk : chunkEntries(remaining, MAX_ANVIL_GROUP_SIZE)) {
            session.queue.addLast(chunk);
        }

        activeAnvilSessions.put(uuid, session);
        dispatchNextAnvilBatch(player, session);
    }

    private void dispatchNextAnvilBatch(Player player, ActiveAnvilSession session) {
        dispatchAnvilBatch(player, session, null, false);
    }

    private void dispatchAnvilBatch(Player player, ActiveAnvilSession session, List<ProbeEntry> retryGroup, boolean retryBaseline) {
        UUID uuid = player.getUniqueId();
        if (activeAnvilSessions.get(uuid) != session) {
            return;
        }
        if (!player.isOnline()) {
            stopProbes(uuid);
            return;
        }

        List<ProbeEntry> group;
        boolean isBaseline;
        if (retryGroup != null) {
            group = retryGroup;
            isBaseline = retryBaseline;
        } else {
            group = pollNextGroup(session.queue, session.matchedKeys);
            if (group != null && session.fallbackBroken && group.size() > 1) {
                pushSingletonsFront(session.queue, group);
                group = pollNextGroup(session.queue, session.matchedKeys);
            }
            isBaseline = false;
            if (group == null) {
                if (session.includeBaseline && session.baselineEntry == null) {
                    isBaseline = true;
                    String baseKey = randomVanillaBaselineKey();
                    session.baselineEntry = new ProbeEntry("__baseline__", baseKey, ProbeKeyType.TRANSLATE, null);
                    group = List.of(session.baselineEntry);
                } else {
                    closeAnvilSession(player, session, "clean");
                    return;
                }
            }
            session.currentBatchRetries = 0;
        }

        int batchId = session.batchSeq.incrementAndGet();
        session.currentBatchId = batchId;
        session.currentGroup = group;
        session.awaitingBaseline = isBaseline;
        session.currentNonce = generateNonce();
        session.awaiting = true;

        try {
            var user = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (user == null) {
                activeAnvilSessions.remove(uuid);
                if (!session.manual && plugin.getBrandChannelListener() != null) {
                    plugin.getBrandChannelListener().releaseVerification(uuid, "no-user");
                }
                return;
            }

            Component nameComp = buildAnvilName(group, session.currentNonce, session.fallbackBroken, isBaseline);
            ItemStack probeItem = ItemStack.builder()
                .type(ItemTypes.PAPER)
                .amount(1)
                .component(ComponentTypes.CUSTOM_NAME, nameComp)
                .build();

            if (!session.windowOpen) {
                user.sendPacket(new WrapperPlayServerOpenWindow(session.windowId, ANVIL_MENU_TYPE_ID, Component.empty()));
                session.windowOpen = true;
            }
            user.sendPacket(new WrapperPlayServerSetSlot(session.windowId, 0, 0, probeItem));
        } catch (Throwable t) {
            closeAnvilSession(player, session, "anvil-error");
            if (plugin.getConfigManager().isDebug()) {
                plugin.getLogger().warning("[AnvilProbe] Failed to dispatch anvil probe to " + player.getName() + ": " + t.getMessage());
            }
            return;
        }

        final List<ProbeEntry> sentGroup = group;
        final boolean sentBaseline = isBaseline;
        long timeoutTicks = plugin.getConfigManager().getProbeTimeoutTicks();
        session.timeoutTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> {
            if (activeAnvilSessions.get(uuid) != session || session.currentBatchId != batchId || !session.awaiting) {
                return;
            }
            if (!player.isOnline()) {
                stopProbes(uuid);
                return;
            }
            int maxRetries = plugin.getConfigManager().getProbeMaxRetries();
            if (!session.manual && session.currentBatchRetries < maxRetries) {
                session.currentBatchRetries++;
                session.awaiting = false;
                plugin.getLogger().info("[AnvilProbe] Anvil probe timed out for " + player.getName()
                    + ", retrying (" + session.currentBatchRetries + "/" + maxRetries + ")...");
                session.timeoutTask = SchedulerUtil.runEntityDelayed(plugin, player, () -> {
                    if (activeAnvilSessions.get(uuid) == session) {
                        dispatchAnvilBatch(player, session, sentGroup, sentBaseline);
                    }
                }, 20L);
                return;
            }
            activeAnvilSessions.remove(uuid);
            var u = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (u != null && session.windowOpen) {
                u.sendPacket(new WrapperPlayServerCloseWindow(session.windowId));
            }
            if (!session.manual) {
                String msg = "Anvil translation probe timed out (no NameItem response after " + (session.currentBatchRetries + 1) + " attempts)";
                plugin.flagPlayer(player, ViolationType.ANVIL_TIMEOUT_ANY, msg);
                if (!handleProbeTimeoutKick(player, msg) && plugin.getBrandChannelListener() != null) {
                    plugin.getBrandChannelListener().releaseVerification(uuid, "timeout-continue");
                }
            } else if (session.requester != null) {
                session.requester.sendMessage(TextUtil.toComponent("&eAnvil probe timed out for &f" + player.getName()));
            }
        }, timeoutTicks);
    }

    private boolean handleProbeTimeoutKick(Player player, String reason) {
        if (!plugin.getConfigManager().isKickOnProbeTimeout() || player.hasPermission("antispoof.bypass")) {
            return false;
        }
        UUID uuid = player.getUniqueId();
        String kickMsg = plugin.getConfigManager().getProbeTimeoutKickMessage();
        plugin.getLogger().info("[TranslationProbe] Kicking " + player.getName() + " due to probe timeout: " + reason);
        if (plugin.getBrandChannelListener() != null) {
            plugin.getBrandChannelListener().releaseVerification(uuid, "timeout-kick");
        }
        SchedulerUtil.runEntity(plugin, player, () -> {
            if (player.isOnline()) {
                player.kick(TextUtil.toComponent(kickMsg));
            }
        });
        return true;
    }

    private Component buildAnvilName(List<ProbeEntry> group, String nonce, boolean fallbackBroken, boolean isBaseline) {
        if (isBaseline || (group.size() == 1 && fallbackBroken)) {
            ProbeEntry e = group.get(0);
            Component keyComp = e.type() == ProbeKeyType.KEYBIND ? Component.keybind(e.key()) : Component.translatable(e.key());
            return Component.empty().append(keyComp).append(Component.text(ANVIL_SEP + nonce));
        }
        if (group.size() == 1) {
            ProbeEntry e = group.get(0);
            return Component.empty()
                .append(Component.translatable(e.key(), SINGLE_FALLBACK))
                .append(Component.text(ANVIL_SEP + nonce));
        }
        TextComponent.Builder b = Component.text();
        for (ProbeEntry e : group) {
            b.append(Component.translatable(e.key(), ""));
        }
        b.append(Component.text(ANVIL_SEP + nonce));
        return b.build();
    }

    private void closeAnvilSession(Player player, ActiveAnvilSession session, String releaseReason) {
        UUID uuid = player.getUniqueId();
        if (activeAnvilSessions.remove(uuid) != session) {
            return;
        }
        SchedulerUtil.cancelQuietly(session.closeTask);
        SchedulerUtil.cancelQuietly(session.timeoutTask);
        if (session.windowOpen && player.isOnline()) {
            var u = PacketEvents.getAPI().getPlayerManager().getUser(player);
            if (u != null) {
                u.sendPacket(new WrapperPlayServerCloseWindow(session.windowId));
            }
        }
        session.windowOpen = false;
        if (!session.manual && releaseReason != null && plugin.getBrandChannelListener() != null) {
            plugin.getBrandChannelListener().releaseVerification(uuid, releaseReason);
        }
    }

    private void restoreFakeBlock(Player player, Vector3i pos) {
        if (player == null || !player.isOnline()) {
            return;
        }
        try {
            var block = player.getWorld().getBlockAt(pos.getX(), pos.getY(), pos.getZ());
            player.sendBlockChange(block.getLocation(), block.getBlockData());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getPacketType() == PacketType.Play.Client.UPDATE_SIGN) {
            handleSignResponse(event);
        } else if (event.getPacketType() == PacketType.Play.Client.NAME_ITEM) {
            handleAnvilResponse(event);
        }
    }

    private void handleSignResponse(PacketReceiveEvent event) {
        UUID uuid = event.getUser().getUUID();
        if (uuid == null) {
            return;
        }
        ActiveSignSession session = activeSignSessions.get(uuid);
        if (session == null || !session.awaiting) {
            return;
        }
        WrapperPlayClientUpdateSign wrapper = new WrapperPlayClientUpdateSign(event);
        if (!session.fakePos.equals(wrapper.getBlockPosition())) {
            return;
        }
        event.setCancelled(true);
        session.awaiting = false;
        SchedulerUtil.cancelQuietly(session.closeTask);
        SchedulerUtil.cancelQuietly(session.timeoutTask);

        String[] lines = wrapper.getTextLines();
        Player player = plugin.getServer().getPlayer(uuid);
        if (player == null) {
            activeSignSessions.remove(uuid);
            return;
        }
        SchedulerUtil.runEntity(plugin, player, () -> {
            if (activeSignSessions.get(uuid) != session) {
                return;
            }
            evaluateSignBatch(player, session, lines);
            if (activeSignSessions.get(uuid) != session) {
                return;
            }
            dispatchNextSignBatch(player, session);
        });
    }

    private void evaluateSignBatch(Player player, ActiveSignSession session, String[] lines) {
        PlayerProfile profile = plugin.getOrCreateProfile(player.getUniqueId());
        int maxLen = plugin.getConfigManager().getMaxLineLength();
        String canaryRaw = lines.length > 0 && lines[0] != null ? lines[0] : "";
        if (canaryRaw.length() > maxLen) canaryRaw = canaryRaw.substring(0, maxLen);

        String expectedVanillaTranslation = null;
        String canaryInner = extractBetweenMarkers(canaryRaw);
        String[] canaryParts = canaryInner != null ? canaryInner.split("\\|", -1) : new String[0];
        boolean validCanary = canaryInner != null
            && canaryParts.length == 2
            && session.currentNonce.equals(canaryParts[1])
            && !canaryParts[0].isEmpty()
            && !canaryParts[0].equals(session.currentVanillaKey);
        if (validCanary) {
            expectedVanillaTranslation = canaryParts[0];
        } else {
            plugin.flagPlayer(player, ViolationType.TRANSLATE_TIMEOUT_ALL,
                "Translation fallback/canary spoof detected (canary=" + session.currentCanaryKey + ", raw=\"" + canaryRaw + "\")");
        }

        for (int i = 0; i < session.currentGroups.size() && (i + 1) < lines.length; i++) {
            if (activeSignSessions.get(player.getUniqueId()) != session) {
                return;
            }
            List<ProbeEntry> group = session.currentGroups.get(i);
            String raw = lines[i + 1] == null ? "" : lines[i + 1];
            if (raw.length() > maxLen) raw = raw.substring(0, maxLen);

            if (group.size() == 1) {
                ProbeEntry entry = group.get(0);
                if (entry.type() == ProbeKeyType.KEYBIND) {
                    boolean resolved = !raw.isEmpty() && !raw.equals(entry.key());
                    if (session.manual && session.requester != null) {
                        session.requester.sendMessage(TextUtil.toComponent(
                            "&b[KeybindProbe] &f" + player.getName() + " &7key=&f" + entry.key()
                                + " &7raw=&f" + raw + " &7resolved=" + (resolved ? "&aYES" : "&cNO")
                        ));
                    }
                    if (resolved) {
                        session.translated.add(entry.key());
                        session.matchedKeys.add(entry.key());
                        recordDetectedMod(player, profile, entry, session.manual);
                    } else {
                        session.missing.add(entry.key());
                    }
                    continue;
                }

                if (session.fallbackBroken) {
                    boolean resolved = !raw.isEmpty() && !raw.equals(entry.key());
                    if (resolved) {
                        session.translated.add(entry.key());
                        session.matchedKeys.add(entry.key());
                        recordDetectedMod(player, profile, entry, session.manual);
                    } else {
                        session.missing.add(entry.key());
                    }
                    continue;
                }

                // Double-probe: clean vanilla MUST return ⟦<nonce>|<translatedVanilla>|<key>⟧
                String inner = extractBetweenMarkers(raw);
                String[] parts = inner != null ? inner.split("\\|", -1) : new String[0];
                boolean validVanillaFallback = inner != null
                    && parts.length == 3
                    && session.currentNonce.equals(parts[0])
                    && !parts[1].isEmpty()
                    && !parts[1].equals(session.currentVanillaKey)
                    && (expectedVanillaTranslation == null || expectedVanillaTranslation.equals(parts[1]));

                boolean modTranslatedInWith = validVanillaFallback && !parts[2].equals(entry.key());
                boolean modTranslatedTopLevel = inner == null && !raw.isEmpty() && !raw.equals(entry.key());
                boolean spoofedFallback = (inner == null && (raw.isEmpty() || raw.equals(entry.key())))
                    || (inner != null && !validVanillaFallback);

                if (session.manual && session.requester != null) {
                    String verdict = spoofedFallback ? "&cSPOOFED_FALLBACK"
                        : (modTranslatedTopLevel || modTranslatedInWith) ? "&eMOD_DETECTED" : "&aCLEAN";
                    session.requester.sendMessage(TextUtil.toComponent(
                        "&b[SignProbe] &f" + player.getName() + " &7key=&f" + entry.key()
                            + " &7raw=&f" + raw + " &7verdict=" + verdict
                    ));
                }

                if (spoofedFallback) {
                    plugin.flagPlayer(player, ViolationType.TRANSLATE_TIMEOUT_ALL,
                        "Translation fallback manipulation detected for " + entry.key() + " (raw=\"" + raw + "\")");
                } else if (modTranslatedTopLevel || modTranslatedInWith) {
                    session.translated.add(entry.key());
                    session.matchedKeys.add(entry.key());
                    recordDetectedMod(player, profile, entry, session.manual);
                } else {
                    session.missing.add(entry.key());
                }
                continue;
            }

            // Group line (size > 1): clean vanilla MUST return ⟦<nonce>|⟧
            String inner = extractBetweenMarkers(raw);
            String prefix = session.currentNonce + "|";
            if (inner == null || !inner.startsWith(prefix)) {
                if (looksLikeRawKeyEcho(raw, group)) {
                    session.fallbackBroken = true;
                    pushSingletonsFront(session.queue, group);
                } else {
                    plugin.flagPlayer(player, ViolationType.TRANSLATE_TIMEOUT_ALL,
                        "Translation group marker/nonce spoof detected (raw=\"" + raw + "\")");
                    pushSubGroupsFront(session.queue, splitGroups(group, SIGN_DATA_LINES));
                }
                continue;
            }
            String payload = inner.substring(prefix.length());
            if (payload.isEmpty()) {
                for (ProbeEntry e : group) {
                    session.missing.add(e.key());
                }
            } else if (looksLikeRawKeyEcho(payload, group)) {
                session.fallbackBroken = true;
                pushSingletonsFront(session.queue, group);
            } else {
                pushSubGroupsFront(session.queue, splitGroups(group, SIGN_DATA_LINES));
            }
        }
    }

    private void handleAnvilResponse(PacketReceiveEvent event) {
        UUID uuid = event.getUser().getUUID();
        if (uuid == null) {
            return;
        }
        ActiveAnvilSession session = activeAnvilSessions.get(uuid);
        if (session == null || !session.awaiting) {
            return;
        }
        event.setCancelled(true);
        session.awaiting = false;
        SchedulerUtil.cancelQuietly(session.closeTask);
        SchedulerUtil.cancelQuietly(session.timeoutTask);

        WrapperPlayClientNameItem wrapper = new WrapperPlayClientNameItem(event);
        String raw = wrapper.getItemName() == null ? "" : wrapper.getItemName();

        Player player = plugin.getServer().getPlayer(uuid);
        if (player == null) {
            activeAnvilSessions.remove(uuid);
            return;
        }
        SchedulerUtil.runEntity(plugin, player, () -> {
            if (activeAnvilSessions.get(uuid) != session) {
                return;
            }
            evaluateAnvilBatch(player, session, raw);
            if (activeAnvilSessions.get(uuid) != session) {
                return;
            }
            dispatchNextAnvilBatch(player, session);
        });
    }

    private void evaluateAnvilBatch(Player player, ActiveAnvilSession session, String raw) {
        int sepIdx = raw.lastIndexOf(ANVIL_SEP);
        boolean truncated = raw.length() >= ANVIL_MAX_EDIT_LEN;
        boolean nonceOk = sepIdx != -1 && session.currentNonce.equals(raw.substring(sepIdx + 1));
        String body = sepIdx != -1 ? raw.substring(0, sepIdx) : raw;

        if (session.awaitingBaseline) {
            boolean resolved = nonceOk && !body.isEmpty() && !body.equals(session.baselineEntry.key());
            if (!resolved) {
                plugin.flagPlayer(player, ViolationType.ANVIL_TIMEOUT_ALL,
                    "Anvil translation baseline failed/spoofed (" + session.baselineEntry.key() + ", raw=\"" + raw + "\")");
            } else if (session.manual && session.requester != null) {
                session.requester.sendMessage(TextUtil.toComponent(
                    "&b[AnvilProbe] &f" + player.getName() + " &7key=&f" + session.baselineEntry.key()
                        + " &7body=&f" + body + " &7nonceOk=true &7resolved=&aYES"
                ));
            }
            return;
        }

        if (!nonceOk && !truncated) {
            plugin.flagPlayer(player, ViolationType.ANVIL_TIMEOUT_ALL,
                "Anvil nonce missing/spoofed (raw=\"" + raw.replace("\t", "\\t") + "\")");
            return;
        }

        if (session.currentGroup.size() == 1) {
            ProbeEntry entry = session.currentGroup.get(0);
            boolean resolved = session.fallbackBroken
                ? !body.isEmpty() && !body.equals(entry.key())
                : !body.isEmpty() && !body.equals(SINGLE_FALLBACK);
            if (resolved) {
                session.matchedKeys.add(entry.key());
                PlayerProfile profile = plugin.getOrCreateProfile(player.getUniqueId());
                recordDetectedMod(player, profile, entry, session.manual);
            }
            if (session.manual && session.requester != null) {
                session.requester.sendMessage(TextUtil.toComponent(
                    "&b[AnvilProbe] &f" + player.getName() + " &7key=&f" + entry.key()
                        + " &7body=&f" + body + " &7resolved=" + (resolved ? "&aYES" : "&cNO")
                ));
            }
            return;
        }

        if (!body.isEmpty()) {
            if (looksLikeRawKeyEcho(body, session.currentGroup)) {
                session.fallbackBroken = true;
                pushSingletonsFront(session.queue, session.currentGroup);
            } else {
                pushSubGroupsFront(session.queue, splitGroups(session.currentGroup, 2));
            }
        }
    }

    private void recordDetectedMod(Player player, PlayerProfile profile, ProbeEntry entry, boolean manual) {
        if (entry.rule() == null) {
            return;
        }
        String modType = classifyModType(entry.label());
        profile.addDetectedMod(entry.label());
        profile.addAlertedKey(entry.key());
        if (!entry.rule().isLogOnly()) {
            profile.addAlertedMod(entry.label());
            String reason = "Detected mod via translation key: " + entry.label() + " (" + entry.key() + ") | Type: " + modType;
            plugin.flagPlayer(player, ViolationType.CLIENT_MOD_BLOCKED, reason);
            if (entry.rule().isPunish() && !entry.rule().getPunishments().isEmpty() && !profile.isAlreadyPunished()) {
                plugin.executePunishment(
                    player,
                    ViolationType.CLIENT_MOD_BLOCKED,
                    reason,
                    plugin.getPlayerBrand(player),
                    entry.label(),
                    entry.rule().getPunishments(),
                    profile.getThreatLevel()
                );
                if (!manual && profile.isAlreadyPunished()) {
                    stopProbes(player.getUniqueId());
                }
            }
        } else {
            plugin.getPlayerLogManager().log(player, LogType.PROBE,
                "Detected mod (log-only): " + entry.label() + " (" + entry.key() + ") | Type: " + modType);
            plugin.getLogger().info("[TranslationProbe] Detected mod (log-only) on " + player.getName()
                + ": " + entry.label() + " (" + entry.key() + ") | Type: " + modType);
        }
    }

    private static final Map<String, String> MOD_TYPES = buildModTypeMap();

    private static Map<String, String> buildModTypeMap() {
        Map<String, String> m = new java.util.HashMap<>();
        putAll(m, "Hack Client",
            "meteor", "meteor-2", "meteorist", "thunderhack", "wurst", "nicewurst", "cheatutils",
            "fire-client", "glazed-client", "hypnotic-client", "jex-client", "kenzo-hack-client",
            "mini-hacks", "my-hack-client", "paradiseclient", "wave-client", "ethanol-backdoor");
        putAll(m, "ESP/X-Ray",
            "xray", "xray-2", "madxray-hacks", "playeresp", "wallhack", "chest-finder",
            "chest-tracker", "player-highlighter", "omniscience-invisibility-revealer",
            "see-through-lava", "spawn-radar", "visiblebarriers", "full-brightness-toggle",
            "gamma-utils-fullbright");
        putAll(m, "Combat/PvP",
            "killaura", "autoattack", "simple-auto-attack", "toros-auto-attack", "autoclicker-fabric",
            "auto-armor", "auto-elytra", "auto-mace-swap", "bettermaceswap", "mace-attack-assistance",
            "macecore", "auto-sheild-breaker", "shield-breaker", "shield-status",
            "visible-shield-cooldown", "auto-use-totem", "autototemlight", "autocart", "cart-core",
            "betterhitreg", "combat-plus", "combatify", "crystal-core", "elytra-chestplate-swapping",
            "elytraswapplus", "hitrange", "reach-circle", "projectile-trajectory-preview",
            "trajectory-estimation", "spear-core", "no-delay-mod", "no-jump-delay", "speedhack",
            "slotswap", "hcscr", "dokko-s-hotbar-optimizer");
        putAll(m, "Automation/Macro",
            "baritone", "freecam", "freecam-fork", "auto-eat", "auto-tool-swap", "autoswitch",
            "autotools", "autofish", "commandkeys", "global-macros", "multi-key-bindings",
            "quickhotkeys", "invmove", "keepthatinventoryopen-move-in-gui", "easierchests",
            "inventory-control-tweaks", "inventorytabs", "tweakermore", "uiutils-classic",
            "uiutils-latest");
        putAll(m, "Schematic/Build",
            "litematica", "litematica-2", "schematic-printer", "axiom", "accurateblockplacement",
            "faster-block-placement", "precise-block-placing", "pro-placer", "smartblockplacement",
            "bridging-mod", "worldedit-cui", "world-preview", "seedfinder", "netherbedrockcracker");
        putAll(m, "Minimap/Map",
            "xaeros-minimap", "xaeros-world-map", "xaeros-map-chest-tracker-integration",
            "pixel-minimap", "voyagermap", "map-link");
        putAll(m, "Spoof/Bypass",
            "client-spoof", "rebrand", "spoofing-translation", "in-gameaccountswitcher",
            "exploitpreventer", "viafabricplus");
        putAll(m, "Camera/Replay",
            "camera-enhancements", "camera-tweaks", "camerautils", "flashback", "replay-mod",
            "shoulder-surfing-reloaded");
        putAll(m, "Performance", "sodium");
        putAll(m, "Library", "cloth-config", "fabric-api", "malilib-litematica-core");
        putAll(m, "Utility", "modmenu", "crash-assistant", "language-translator-mod", "gavinsmod");
        putAll(m, "Vanilla Check", "vanillafail");
        return Map.copyOf(m);
    }

    private static void putAll(Map<String, String> map, String type, String... labels) {
        for (String label : labels) {
            map.put(label, type);
        }
    }

    static String classifyModType(String label) {
        return label == null ? "Unknown" : MOD_TYPES.getOrDefault(label.toLowerCase(java.util.Locale.ROOT), "Unknown");
    }

    private static List<ProbeEntry> pollNextGroup(Deque<List<ProbeEntry>> queue, Set<String> matched) {
        while (!queue.isEmpty()) {
            List<ProbeEntry> group = queue.pollFirst();
            if (group.size() == 1) {
                if (!matched.contains(group.get(0).key())) {
                    return group;
                }
                continue;
            }
            List<ProbeEntry> filtered = new ArrayList<>(group.size());
            for (ProbeEntry e : group) {
                if (!matched.contains(e.key())) {
                    filtered.add(e);
                }
            }
            if (!filtered.isEmpty()) {
                return filtered;
            }
        }
        return null;
    }

    private static void pushSubGroupsFront(Deque<List<ProbeEntry>> queue, List<List<ProbeEntry>> subGroups) {
        for (int i = subGroups.size() - 1; i >= 0; i--) {
            queue.addFirst(subGroups.get(i));
        }
    }

    private static void pushSingletonsFront(Deque<List<ProbeEntry>> queue, List<ProbeEntry> group) {
        for (int i = group.size() - 1; i >= 0; i--) {
            queue.addFirst(List.of(group.get(i)));
        }
    }

    private static List<List<ProbeEntry>> chunkSignEntries(List<ProbeEntry> entries) {
        List<List<ProbeEntry>> chunks = new ArrayList<>();
        List<ProbeEntry> current = new ArrayList<>();
        int chars = 0;
        for (ProbeEntry e : entries) {
            int keyLen = e.key().length();
            if (!current.isEmpty() && (current.size() >= MAX_SIGN_GROUP_SIZE || chars + keyLen > MAX_SIGN_GROUP_CHARS)) {
                chunks.add(current);
                current = new ArrayList<>();
                chars = 0;
            }
            current.add(e);
            chars += keyLen;
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        return chunks;
    }

    private static List<List<ProbeEntry>> chunkEntries(List<ProbeEntry> entries, int maxSize) {
        List<List<ProbeEntry>> chunks = new ArrayList<>();
        for (int i = 0; i < entries.size(); i += maxSize) {
            chunks.add(new ArrayList<>(entries.subList(i, Math.min(i + maxSize, entries.size()))));
        }
        return chunks;
    }

    private static List<List<ProbeEntry>> splitGroups(List<ProbeEntry> group, int maxParts) {
        if (group.isEmpty()) return List.of();
        int parts = Math.min(maxParts, group.size());
        List<List<ProbeEntry>> result = new ArrayList<>(parts);
        int base = group.size() / parts;
        int extra = group.size() % parts;
        int idx = 0;
        for (int i = 0; i < parts; i++) {
            int size = base + (i < extra ? 1 : 0);
            result.add(new ArrayList<>(group.subList(idx, idx + size)));
            idx += size;
        }
        return result;
    }

    private static boolean looksLikeRawKeyEcho(String raw, List<ProbeEntry> group) {
        for (ProbeEntry e : group) {
            String key = e.key();
            if (key.length() >= 12 && key.indexOf('.') >= 0 && raw.contains(key.substring(0, 12))) {
                return true;
            }
        }
        return false;
    }

    private static String extractBetweenMarkers(String line) {
        if (line == null) return null;
        int s = line.indexOf(MARKER_START);
        int e = line.lastIndexOf(MARKER_END);
        if (s != -1 && e > s) {
            return line.substring(s + MARKER_START.length(), e);
        }
        return null;
    }

    private static String escapeJson(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    public boolean isProbing(UUID uuid) {
        return activeSignSessions.containsKey(uuid) || activeAnvilSessions.containsKey(uuid);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        stopProbes(event.getPlayer().getUniqueId());
    }

    public void shutdown() {
        for (UUID u : new ArrayList<>(activeSignSessions.keySet())) {
            stopProbes(u);
        }
        for (UUID u : new ArrayList<>(activeAnvilSessions.keySet())) {
            stopProbes(u);
        }
    }
}