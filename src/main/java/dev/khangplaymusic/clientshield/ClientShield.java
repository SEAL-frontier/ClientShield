package dev.khangplaymusic.clientshield;

import io.papermc.paper.event.packet.UncheckedSignChangeEvent;
import io.papermc.paper.math.BlockPosition;
import io.papermc.paper.math.Position;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Sign;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Detects hacked clients by client brand, registered mod channels and a sign translation probe:
 * the client is shown a fake sign (for ~1 tick) whose lines are translation keys that only exist in
 * a hack client's language file. A clean client sends the raw key back; one with the hack installed
 * sends the translated text.
 */
public final class ClientShield extends JavaPlugin implements Listener {

    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private final Map<String, String> brandKeywords = new LinkedHashMap<>();
    private final Map<String, String> channelKeywords = new LinkedHashMap<>();
    /** Translation keys -> client name (sent as translatable text). */
    private final Map<String, String> probeKeys = new LinkedHashMap<>();
    /** Key-binding names -> client name (sent as keybind text: a client that registered the binding shows its key). */
    private final Map<String, String> probeKeybinds = new LinkedHashMap<>();
    /** Everything the probe sends, in order. */
    private final List<ProbeKey> probeAll = new ArrayList<>();
    private BehaviorChecks behavior;
    private String behaviorState = "off";

    /** client == null marks a vanilla control line. */
    private record ProbeKey(String key, boolean keybind, String client) {
    }

    /**
     * Vanilla control lines. Every unmodified client resolves these in any language: the jump/inventory
     * key bindings always show a key name (even "Not Bound" is translated), and the translations exist in
     * every vanilla language file. A mod that blanks or freezes sign text to hide the client (anti
     * translation-probe mods) sends them back raw or empty, which tells us the probe is being blocked.
     */
    private static final List<ProbeKey> CONTROLS = List.of(
            new ProbeKey("key.jump", true, null),
            new ProbeKey("key.inventory", false, null),
            new ProbeKey("key.sneak", true, null),
            new ProbeKey("gui.done", false, null));
    private boolean controlOn, alertNoAnswer;
    /** alert | kick | punish */
    private String blockedAction;
    private String blockedKickMessage, blockedAlert;
    private boolean probeEnabled, skipBedrock, logFile;
    private long probeDelayTicks, probeTimeoutMs;
    private String alertFormat, behaviorFormat;
    private List<String> actionCommands;
    private final java.util.TreeMap<Integer, List<String>> ladder = new java.util.TreeMap<>();
    private File offensesFile;
    private org.bukkit.configuration.file.YamlConfiguration offenses;

    /** Players already punished this session (one detection is enough). */
    private final Set<UUID> caught = ConcurrentHashMap.newKeySet();
    /** In-flight probe per player. */
    private final Map<UUID, Probe> probes = new ConcurrentHashMap<>();
    /** Last probe verdict per player, for /clientshield info. */
    private final Map<UUID, String> lastResult = new ConcurrentHashMap<>();

    private Object geyserApi;
    private Method geyserIsBedrock;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        try {
            Class<?> cls = Class.forName("org.geysermc.geyser.api.GeyserApi");
            geyserApi = cls.getMethod("api").invoke(null);
            geyserIsBedrock = cls.getMethod("isBedrockPlayer", UUID.class);
        } catch (Throwable ignored) {
            geyserApi = null;
        }
        getServer().getPluginManager().registerEvents(this, this);
        // other plugins (anti-cheats) may load after us: decide on behaviour checks once everything is up
        Bukkit.getGlobalRegionScheduler().runDelayed(this, t -> applyBehavior(), 1L);
        getLogger().info("Loaded " + brandKeywords.size() + " brand keywords, " + channelKeywords.size()
                + " channel keywords, " + probeAll.size() + " probe keys (" + probeKeybinds.size() + " keybinds).");
    }

    @Override
    public void onDisable() {
        if (behavior != null) behavior.stop();
    }

    /** Behaviour checks: on, off, or "auto" = on unless another anti-cheat is installed. */
    private void applyBehavior() {
        if (behavior != null) { behavior.stop(); behavior = null; }
        String mode = getConfig().getString("behavior.enabled", "auto").toLowerCase(Locale.ROOT);
        String other = BehaviorChecks.otherAntiCheat();
        boolean on = mode.equals("true") || (mode.equals("auto") && other == null);
        if (on) {
            behavior = new BehaviorChecks(this);
            ConfigurationSection sec = getConfig().getConfigurationSection("behavior");
            behavior.load(sec != null ? sec : getConfig().createSection("behavior"));
            behavior.start();
            behaviorState = "on";
            getLogger().info("Behaviour checks ON (Reach, KillAura, AutoClicker, Fly, Speed).");
        } else {
            behaviorState = mode.equals("false") ? "off (config)" : "off (" + other + " handles movement/combat)";
            getLogger().info("Behaviour checks " + behaviorState + ".");
        }
    }

    boolean isExempt(Player p) {
        return exempt(p);
    }

    void behaviorAlert(Player p, String check, String info, double vl) {
        String v = String.format(Locale.ROOT, "%.1f", vl);
        String raw = behaviorFormat.replace("{player}", p.getName()).replace("{check}", check)
                .replace("{info}", info).replace("{vl}", v);
        Component msg;
        try { msg = MiniMessage.miniMessage().deserialize(raw); } catch (Exception ex) { msg = Component.text(raw); }
        getLogger().info(p.getName() + " failed " + check + " (" + info + ") [VL " + v + "]");
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("clientshield.alerts")) staff.sendMessage(msg);
        }
    }

    void behaviorPunish(Player p, String check, String info) {
        p.getScheduler().run(this, t -> detect(p, "cheating (" + check + ")", "behavior", info), null);
    }

    private void loadSettings() {
        reloadConfig();
        var c = getConfig();
        readMap(c.getConfigurationSection("brand-keywords"), brandKeywords, true);
        readMap(c.getConfigurationSection("channel-keywords"), channelKeywords, true);
        readMap(c.getConfigurationSection("probe.keys"), probeKeys, false);
        readMap(c.getConfigurationSection("probe.keybinds"), probeKeybinds, false);
        probeAll.clear();
        probeKeybinds.forEach((k, v) -> probeAll.add(new ProbeKey(k, true, v)));
        probeKeys.forEach((k, v) -> probeAll.add(new ProbeKey(k, false, v)));
        behaviorFormat = c.getString("behavior.alert",
                "[ClientShield] {player} failed {check} ({info}) [VL {vl}]");
        probeEnabled = c.getBoolean("probe.enabled", true);
        probeDelayTicks = Math.max(1, Math.round(c.getDouble("probe.delay-seconds", 6) * 20));
        probeTimeoutMs = Math.round(c.getDouble("probe.timeout-seconds", 4) * 1000);
        controlOn = c.getBoolean("probe.blocked.detect", true);
        blockedAction = c.getString("probe.blocked.action", "alert").toLowerCase(Locale.ROOT);
        blockedKickMessage = c.getString("probe.blocked.kick-message",
                "<red>Please turn off mods that hide your client from the server (ExploitPreventer, OpSec, ...) to play here.</red>");
        blockedAlert = c.getString("probe.blocked.alert",
                "<dark_gray>[<gold>ClientShield</gold>]</dark_gray> <white>{player}</white> <gray>is blocking the client probe ({detail}) - action: {action}</gray>");
        alertNoAnswer = c.getBoolean("probe.blocked.alert-no-answer", true);
        skipBedrock = c.getBoolean("skip-bedrock", true);
        alertFormat = c.getString("actions.alert", "[ClientShield] {player} is using {client} ({method}: {detail})");
        actionCommands = c.getStringList("actions.commands");
        logFile = c.getBoolean("actions.log-file", true);
        ladder.clear();
        ConfigurationSection lad = c.getConfigurationSection("actions.ladder");
        if (lad != null) {
            for (String k : lad.getKeys(false)) {
                try { ladder.put(Integer.parseInt(k.trim()), lad.getStringList(k)); }
                catch (NumberFormatException ex) { getLogger().warning("actions.ladder key '" + k + "' is not a number"); }
            }
        }
        offensesFile = new File(getDataFolder(), "offenses.yml");
        offenses = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(offensesFile);
    }

    /** Commands for the n-th offense: the matching ladder step, or the last step below it. */
    private List<String> commandsFor(int offense) {
        if (ladder.isEmpty()) return actionCommands;
        Map.Entry<Integer, List<String>> step = ladder.floorEntry(offense);
        return step != null ? step.getValue() : ladder.firstEntry().getValue();
    }

    private static void readMap(ConfigurationSection s, Map<String, String> into, boolean lower) {
        into.clear();
        if (s == null) return;
        // keys may contain dots (translation keys), so read the raw children
        for (String k : s.getKeys(true)) {
            Object v = s.get(k);
            if (v instanceof ConfigurationSection) continue;
            into.put(lower ? k.toLowerCase(Locale.ROOT) : k, String.valueOf(v));
        }
    }

    private boolean isBedrock(Player p) {
        if (geyserApi == null) return false;
        try {
            return (boolean) geyserIsBedrock.invoke(geyserApi, p.getUniqueId());
        } catch (Throwable e) {
            return false;
        }
    }

    private boolean exempt(Player p) {
        return p.hasPermission("clientshield.bypass") || (skipBedrock && isBedrock(p));
    }

    // ------------------------------------------------------------------ join flow

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        caught.remove(p.getUniqueId());
        // the brand is known before join on 1.20.2+, but give it a moment either way
        p.getScheduler().runDelayed(this, t -> scan(p), null, 20L);
        if (probeEnabled && !probeAll.isEmpty()) {
            p.getScheduler().runDelayed(this, t -> startProbe(p, null), null, probeDelayTicks);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        probes.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onChannel(PlayerRegisterChannelEvent e) {
        Player p = e.getPlayer();
        if (!p.isOnline() || exempt(p)) return;
        String hit = match(e.getChannel(), channelKeywords);
        if (hit != null) detect(p, hit, "channel", e.getChannel());
    }

    /** Brand + already-registered channels. */
    private void scan(Player p) {
        if (!p.isOnline() || exempt(p)) return;
        String brand = p.getClientBrandName();
        if (brand != null) {
            String hit = match(brand, brandKeywords);
            if (hit != null) { detect(p, hit, "brand", brand); return; }
        }
        for (String ch : p.getListeningPluginChannels()) {
            String hit = match(ch, channelKeywords);
            if (hit != null) { detect(p, hit, "channel", ch); return; }
        }
    }

    private static String match(String text, Map<String, String> keywords) {
        String low = text.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> k : keywords.entrySet()) {
            if (low.contains(k.getKey())) return k.getValue();
        }
        return null;
    }

    // ------------------------------------------------------------------ sign translation probe

    private static final class Probe {
        final List<List<ProbeKey>> batches = new ArrayList<>();
        int index;
        BlockPosition pos;
        Location loc;
        BlockData realBlock;
        long deadline;
        CommandSender requester;
    }

    /** Runs on the player's own scheduler thread. */
    private void startProbe(Player p, CommandSender requester) {
        if (!p.isOnline() || p.isDead() || caught.contains(p.getUniqueId())) return;
        if (exempt(p) && requester == null) return;
        Probe probe = new Probe();
        probe.requester = requester;
        List<ProbeKey> keys = new ArrayList<>(probeAll);
        // 3 hack keys + 1 vanilla control line per sign; the control must always come back resolved
        int per = controlOn ? 3 : 4;
        for (int i = 0, n = 0; i < keys.size(); i += per, n++) {
            List<ProbeKey> b = new ArrayList<>(keys.subList(i, Math.min(keys.size(), i + per)));
            if (controlOn) b.add(CONTROLS.get(n % CONTROLS.size()));
            probe.batches.add(b);
        }
        probes.put(p.getUniqueId(), probe);
        sendBatch(p, probe);
    }

    private void sendBatch(Player p, Probe probe) {
        if (!p.isOnline()) { probes.remove(p.getUniqueId()); return; }
        List<ProbeKey> batch = probe.batches.get(probe.index);

        // a spot right above the player's head, inside the sign-editing range
        Location base = p.getLocation().getBlock().getLocation().add(0, 2, 0);
        if (base.getBlockY() >= p.getWorld().getMaxHeight() - 1) base.add(0, -3, 0);
        probe.loc = base;
        probe.realBlock = base.getBlock().getBlockData();
        probe.pos = Position.block(base.getBlockX(), base.getBlockY(), base.getBlockZ());

        BlockData signData = Material.OAK_SIGN.createBlockData();
        Sign sign = (Sign) signData.createBlockState();
        SignSide front = sign.getSide(Side.FRONT);
        for (int i = 0; i < 4; i++) {
            Component line = Component.empty();
            if (i < batch.size()) {
                ProbeKey k = batch.get(i);
                // keybind text shows the bound key if the client registered that key binding,
                // otherwise it falls back to the raw name; translatable text shows a translation if one exists
                line = k.keybind() ? Component.keybind(k.key()) : Component.translatable(k.key());
            }
            front.line(i, line);
        }
        p.sendBlockChange(base, signData);
        p.sendBlockUpdate(base, sign);
        p.openVirtualSign(probe.pos, Side.FRONT);
        probe.deadline = System.currentTimeMillis() + probeTimeoutMs;

        // put the real block back: the client sees its sign vanish, closes the editor and
        // sends the sign text it saw (translated or raw) back to us
        p.getScheduler().runDelayed(this, t -> {
            p.sendBlockChange(probe.loc, probe.realBlock);
            p.closeInventory();
        }, null, 2L);
        // no answer at all -> give up quietly
        p.getScheduler().runDelayed(this, t -> {
            Probe cur = probes.get(p.getUniqueId());
            if (cur == probe && System.currentTimeMillis() >= probe.deadline) {
                probes.remove(p.getUniqueId());
                lastResult.put(p.getUniqueId(), "no answer (probe " + (probe.index + 1) + "/" + probe.batches.size() + ")");
                if (probe.requester != null) probe.requester.sendMessage("§e" + p.getName() + " did not answer the probe.");
                // a vanilla client always answers; no answer is lag or a mod swallowing the sign packet.
                // Only alert (never punish): a laggy connection looks the same.
                if (alertNoAnswer && p.isOnline()) staffAlert(blockedAlert, p,
                        "no reply to sign " + (probe.index + 1) + "/" + probe.batches.size() + ", ping " + p.getPing() + "ms", "alert only");
            }
        }, null, Math.max(2L, probeTimeoutMs / 50 + 1));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSignAnswer(UncheckedSignChangeEvent e) {
        Player p = e.getPlayer();
        Probe probe = probes.get(p.getUniqueId());
        if (probe == null || !e.getEditedBlockPosition().equals(probe.pos)) return;
        e.setCancelled(true);

        List<ProbeKey> batch = probe.batches.get(probe.index);
        List<Component> lines = e.lines();
        String found = null, detail = null;
        for (int i = 0; i < batch.size() && i < lines.size(); i++) {
            ProbeKey k = batch.get(i);
            String got = PLAIN.serialize(lines.get(i)).trim();
            // a clean client echoes the raw key, but the sign may cut it short to fit the line width,
            // so a long-enough prefix of the key is still the raw key, not a translation or bound key
            boolean rawEcho = got.equals(k.key()) || (got.length() >= 8 && k.key().startsWith(got));
            if (k.client() == null) {
                // vanilla control: every unmodified client resolves it (any language, any key binding).
                // Raw or blank means something on the client is rewriting the sign text.
                if (got.isEmpty() || rawEcho) {
                    probes.remove(p.getUniqueId());
                    String info = (k.keybind() ? "keybind " : "") + k.key() + " -> " + (got.isEmpty() ? "blank" : "\"" + got + "\"");
                    lastResult.put(p.getUniqueId(), "BLOCKED (" + info + ")");
                    if (probe.requester != null) probe.requester.sendMessage("§6" + p.getName() + ": probe is being blocked (" + info + ")");
                    probeBlocked(p, info);
                    return;
                }
                continue;
            }
            if (!got.isEmpty() && !rawEcho) {
                found = k.client();
                detail = (k.keybind() ? "keybind " : "") + k.key() + " -> \"" + got + "\"";
                break;
            }
        }
        if (found != null) {
            probes.remove(p.getUniqueId());
            lastResult.put(p.getUniqueId(), "DETECTED " + found + " (" + detail + ")");
            if (probe.requester != null) probe.requester.sendMessage("§c" + p.getName() + ": " + found + " detected (" + detail + ")");
            detect(p, found, "probe", detail);
            return;
        }
        probe.index++;
        if (probe.index < probe.batches.size()) {
            p.getScheduler().runDelayed(this, t -> sendBatch(p, probe), null, 3L);
        } else {
            probes.remove(p.getUniqueId());
            lastResult.put(p.getUniqueId(), "clean (" + probeAll.size() + " keys)");
            if (probe.requester != null) probe.requester.sendMessage("§a" + p.getName() + " passed the probe (" + probeAll.size() + " keys).");
        }
    }

    // ------------------------------------------------------------------ actions

    private void detect(Player p, String client, String method, String detail) {
        if (!caught.add(p.getUniqueId())) return;
        String name = p.getName();
        int offense;
        synchronized (this) {
            String path = p.getUniqueId().toString();
            offense = offenses.getInt(path + ".count", 0) + 1;
            offenses.set(path + ".name", name);
            offenses.set(path + ".count", offense);
            offenses.set(path + ".last", LocalDateTime.now().toString() + " " + client + " (" + method + ")");
            try { offenses.save(offensesFile); } catch (IOException ex) { getLogger().warning("Could not save offenses.yml: " + ex.getMessage()); }
        }
        final String off = String.valueOf(offense);
        final List<String> cmds = commandsFor(offense);
        getLogger().warning(name + " is using " + client + " (" + method + ": " + detail + ") - offense #" + off);
        String raw = alertFormat.replace("{player}", name).replace("{client}", client)
                .replace("{method}", method).replace("{detail}", detail).replace("{offense}", off);
        Component msg;
        try { msg = MiniMessage.miniMessage().deserialize(raw); } catch (Exception ex) { msg = Component.text(raw); }
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("clientshield.alerts")) staff.sendMessage(msg);
        }
        if (logFile) writeLog(name + " | " + client + " | " + method + " | " + detail + " | offense #" + off);
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            for (String cmd : cmds) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("{player}", name)
                        .replace("{client}", client).replace("{method}", method).replace("{detail}", detail)
                        .replace("{offense}", off));
            }
        });
    }

    /** The client rewrote the vanilla control line: something is hiding it from the probe. */
    private void probeBlocked(Player p, String detail) {
        String action = switch (blockedAction) { case "kick", "punish" -> blockedAction; default -> "alert"; };
        staffAlert(blockedAlert, p, detail, action);
        if (logFile) writeLog(p.getName() + " | probe blocked | " + detail + " | action " + action);
        switch (action) {
            case "kick" -> {
                Component m;
                try { m = MiniMessage.miniMessage().deserialize(blockedKickMessage); } catch (Exception ex) { m = Component.text(blockedKickMessage); }
                p.kick(m);
            }
            case "punish" -> detect(p, "probe blocker", "probe-blocked", detail);
            default -> { }
        }
    }

    private void staffAlert(String format, Player p, String detail, String action) {
        String raw = format.replace("{player}", p.getName()).replace("{detail}", detail).replace("{action}", action);
        Component msg;
        try { msg = MiniMessage.miniMessage().deserialize(raw); } catch (Exception ex) { msg = Component.text(raw); }
        getLogger().info(p.getName() + " probe: " + detail + " (" + action + ")");
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("clientshield.alerts")) staff.sendMessage(msg);
        }
    }

    private synchronized void writeLog(String line) {
        File f = new File(getDataFolder(), "detections.log");
        try (PrintWriter w = new PrintWriter(new FileWriter(f, true))) {
            w.println("[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "] " + line);
        } catch (IOException ex) {
            getLogger().warning("Could not write detections.log: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";
        switch (sub) {
            case "reload" -> {
                loadSettings();
                applyBehavior();
                sender.sendMessage("§aClientShield reloaded: " + brandKeywords.size() + " brand, "
                        + channelKeywords.size() + " channel, " + probeAll.size() + " probe keys. Behaviour checks: " + behaviorState);
            }
            case "check", "info" -> {
                if (args.length < 2) { sender.sendMessage("§e/" + label + " " + sub + " <player>"); return true; }
                Player t = Bukkit.getPlayerExact(args[1]);
                if (t == null) { sender.sendMessage("§cPlayer not online."); return true; }
                if (sub.equals("info")) {
                    sender.sendMessage("§b" + t.getName() + "§7: brand §f" + t.getClientBrandName()
                            + "§7, bedrock §f" + isBedrock(t)
                            + "§7, channels §f" + String.join(", ", t.getListeningPluginChannels())
                            + "§7, last probe §f" + lastResult.getOrDefault(t.getUniqueId(), "none")
                            + "§7, behaviour checks §f" + behaviorState);
                } else {
                    caught.remove(t.getUniqueId());
                    sender.sendMessage("§7Probing §f" + t.getName() + "§7...");
                    t.getScheduler().run(this, x -> { scan(t); startProbe(t, sender); }, null);
                }
            }
            default -> sender.sendMessage("§e/" + label + " check <player> §7| §e/" + label + " info <player> §7| §e/" + label + " reload");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) return List.of("check", "info", "reload");
        if (args.length == 2 && !args[0].equalsIgnoreCase("reload")) {
            List<String> out = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            return out;
        }
        return List.of();
    }
}
