package dev.khangplaymusic.clientshield;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight movement/combat checks so ClientShield also catches clients it cannot probe
 * (Wurst, LiquidBounce, closed-source clients) by what they DO: Reach, KillAura, AutoClicker,
 * Fly and Speed. Turns itself off when another anti-cheat is installed, to avoid double flags.
 */
final class BehaviorChecks implements Listener {

    /** Anti-cheats that already cover movement/combat. */
    private static final List<String> OTHER_ANTICHEATS = List.of(
            "GuardAC", "GrimAC", "Grim", "Vulcan", "NoCheatPlus", "Spartan", "Matrix", "Themis",
            "Polar", "Intave", "Karhu", "Verus", "AAC", "Kauri", "LightAntiCheat", "Negativity");

    private final ClientShield plugin;
    private final Map<UUID, Data> data = new ConcurrentHashMap<>();

    private boolean reachOn, auraOn, cpsOn, flyOn, speedOn, punishOn, kbOn, placeOn, breakOn;
    private double maxReach, maxAngle, maxBps, iceMult, speedBonus, vlDecay, punishVl, kbMinRatio, breakMinRatio;
    private int maxCps, maxHover, speedWindows, kbHits, maxPlaces;
    private long graceJoin, graceTeleport, graceVelocity;

    BehaviorChecks(ClientShield plugin) {
        this.plugin = plugin;
    }

    /** "auto" = on unless another anti-cheat is installed. Returns the name of that anti-cheat, or null. */
    static String otherAntiCheat() {
        for (String name : OTHER_ANTICHEATS) {
            var p = Bukkit.getPluginManager().getPlugin(name);
            if (p != null && p.isEnabled()) return name;
        }
        return null;
    }

    void load(ConfigurationSection c) {
        reachOn = c.getBoolean("reach.enabled", true);
        maxReach = c.getDouble("reach.max-reach", 3.6);
        auraOn = c.getBoolean("killaura.enabled", true);
        maxAngle = c.getDouble("killaura.max-angle", 75);
        cpsOn = c.getBoolean("autoclicker.enabled", true);
        maxCps = c.getInt("autoclicker.max-cps", 20);
        flyOn = c.getBoolean("fly.enabled", true);
        maxHover = c.getInt("fly.max-hover-moves", 20);
        speedOn = c.getBoolean("speed.enabled", true);
        maxBps = c.getDouble("speed.max-bps", 9.0);
        iceMult = c.getDouble("speed.ice-multiplier", 2.2);
        speedBonus = c.getDouble("speed.speed-effect-bonus", 0.2);
        speedWindows = c.getInt("speed.windows-before-flag", 2);
        kbOn = c.getBoolean("velocity.enabled", true);
        kbMinRatio = c.getDouble("velocity.min-taken", 0.15);
        kbHits = c.getInt("velocity.hits-before-flag", 3);
        placeOn = c.getBoolean("fastplace.enabled", true);
        maxPlaces = c.getInt("fastplace.max-per-second", 16);
        breakOn = c.getBoolean("fastbreak.enabled", true);
        breakMinRatio = c.getDouble("fastbreak.min-time", 0.7);
        vlDecay = c.getDouble("vl-decay", 1.0);
        punishOn = c.getBoolean("punish.enabled", false);
        punishVl = c.getDouble("punish.vl", 40);
        graceJoin = 3000;
        graceTeleport = 1500;
        graceVelocity = 1500;
    }

    void start() {
        Bukkit.getPluginManager().registerEvents(this, plugin);
        for (Player p : Bukkit.getOnlinePlayers()) data.put(p.getUniqueId(), new Data(p));
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, t -> {
            for (Data d : data.values()) d.vl = Math.max(0, d.vl - vlDecay);
        }, 200L, 200L);
    }

    void stop() {
        HandlerList.unregisterAll(this);
        data.clear();
    }

    // ------------------------------------------------------------------ bookkeeping

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Data d = new Data(e.getPlayer());
        d.grace(graceJoin); d.teleGraceUntil = System.currentTimeMillis() + graceJoin;
        data.put(e.getPlayer().getUniqueId(), d);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        data.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        Data d = data.get(e.getPlayer().getUniqueId());
        if (d == null) return;
        d.grace(graceTeleport); d.teleGraceUntil = System.currentTimeMillis() + graceTeleport;
        d.lastGood = e.getTo();
        d.resetMovement();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        Data d = data.get(e.getPlayer().getUniqueId());
        if (d == null) return;
        d.grace(graceTeleport); d.teleGraceUntil = System.currentTimeMillis() + graceTeleport;
        d.lastGood = e.getRespawnLocation();
        d.resetMovement();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent e) {
        Player p = e.getPlayer();
        Data d = data.get(p.getUniqueId());
        if (d == null) return;
        long now = System.currentTimeMillis();
        boolean wasExempt = now < d.teleGraceUntil;
        d.grace(graceVelocity);
        // knockback from a melee hit: check how far the player actually got pushed
        if (kbOn && !wasExempt && now - d.lastMeleeTaken < 100) checkKnockback(p, d, e.getVelocity());
    }

    /** Anti-knockback (Drip "Velocity", Wurst AntiKnockback...): the player barely moves after being hit. */
    private void checkKnockback(Player p, Data d, Vector kb) {
        double horiz = Math.hypot(kb.getX(), kb.getZ());
        int ping = p.getPing();
        if (horiz < 0.2 || ping > 400 || movementExempt(p) || nearClimbOrFluid(p.getLocation())) return;
        // the client only reports its pushed position one round-trip later
        long delay = 5L + (long) Math.ceil(ping / 50.0) + 2L;
        Vector dir = new Vector(kb.getX(), 0, kb.getZ()).normalize();
        if (blocked(p.getLocation(), dir)) return;
        Location start = p.getLocation().clone();
        // expected push over 5 ticks with ground friction (0.546) - the smaller, safer estimate
        double expected = horiz * (1 + 0.546 + 0.298 + 0.163 + 0.089);
        // onMove records the furthest the player gets pushed along the knockback direction
        final Object token = new Object();
        d.kbToken = token;
        d.kbStart = start;
        d.kbDir = dir;
        d.kbMax = 0;
        p.getScheduler().runDelayed(plugin, t -> {
            if (d.kbToken != token) return;          // a newer hit took over this window
            d.kbToken = null;
            Location now = p.getLocation();
            if (now.getWorld() != start.getWorld() || movementExempt(p) || blocked(now, dir)) return;
            double ratio = d.kbMax / expected;
            if (ratio < kbMinRatio) {
                if (++d.kbLow >= kbHits) {
                    flag(p, d, "Velocity", String.format(Locale.ROOT, "took %.0f%% knockback (%d hits in a row)",
                            Math.max(0, ratio) * 100, d.kbLow), 3);
                    d.kbLow = 0;
                }
            } else d.kbLow = 0;
        }, null, delay);
    }

    /** A wall in the push direction legitimately stops knockback. */
    private static boolean blocked(Location l, Vector dir) {
        for (double y = 0.1; y <= 1.7; y += 0.8) {
            Block b = l.clone().add(dir.getX() * 0.8, y, dir.getZ() * 0.8).getBlock();
            if (!b.isPassable()) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ blocks

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!placeOn) return;
        Player p = e.getPlayer();
        Data d = data.get(p.getUniqueId());
        if (d == null || skip(p)) return;
        long now = System.currentTimeMillis();
        d.places.addLast(now);
        while (!d.places.isEmpty() && now - d.places.peekFirst() > 1000) d.places.pollFirst();
        if (d.places.size() > maxPlaces) {
            flag(p, d, "FastPlace", d.places.size() + "/" + maxPlaces + " blocks per second", 1);
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStartBreak(BlockDamageEvent e) {
        Data d = data.get(e.getPlayer().getUniqueId());
        if (d == null) return;
        d.breakBlock = e.getBlock().getLocation();
        d.breakStart = System.currentTimeMillis();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (!breakOn) return;
        Player p = e.getPlayer();
        Data d = data.get(p.getUniqueId());
        if (d == null || skip(p)) return;
        Block b = e.getBlock();
        float perTick = b.getBreakSpeed(p);          // includes tool, enchants, Haste, water, air
        if (perTick <= 0 || perTick >= 1) return;     // unbreakable or instant-break
        if (d.breakBlock == null || !d.breakBlock.equals(b.getLocation())) return;
        long expectedMs = (long) Math.ceil(1.0 / perTick) * 50L;
        long took = System.currentTimeMillis() - d.breakStart;
        if (expectedMs >= 200 && took < expectedMs * breakMinRatio) {
            flag(p, d, "FastBreak", String.format(Locale.ROOT, "broke %s in %dms, needs ~%dms",
                    b.getType().name().toLowerCase(Locale.ROOT), took, expectedMs), 2);
            e.setCancelled(true);
        }
        d.breakBlock = null;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamaged(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Data d = data.get(p.getUniqueId());
        var cause = e.getCause();
        if (d != null && cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK) d.lastMeleeTaken = System.currentTimeMillis();
        if (d != null && (cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION)) d.grace(graceVelocity * 2);
    }

    private boolean skip(Player p) {
        GameMode gm = p.getGameMode();
        return gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR || plugin.isExempt(p);
    }

    // ------------------------------------------------------------------ combat

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p) || e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        Data d = data.get(p.getUniqueId());
        if (d == null || skip(p)) return;
        long now = System.currentTimeMillis();
        Entity target = e.getEntity();

        if (cpsOn) {
            d.hits.addLast(now);
            while (!d.hits.isEmpty() && now - d.hits.peekFirst() > 1000) d.hits.pollFirst();
            if (d.hits.size() > maxCps) {
                flag(p, d, "AutoClicker", d.hits.size() + "/" + maxCps + " hits per second", 1);
                e.setCancelled(true);
                return;
            }
        }

        Vector eye = p.getEyeLocation().toVector();
        BoundingBox box = target.getBoundingBox();

        if (reachOn && now >= d.graceUntil) {
            double reach = distanceToBox(eye, box);
            if (reach > maxReach) {
                flag(p, d, "Reach", String.format(Locale.ROOT, "%.2f/%.2f blocks", reach, maxReach), 2);
                e.setCancelled(true);
                return;
            }
        }

        if (auraOn) {
            // hitting something well outside where the player is looking
            Vector toTarget = box.getCenter().subtract(eye);
            double dist = toTarget.length();
            if (dist > 1.5) {
                double angle = Math.toDegrees(p.getEyeLocation().getDirection().angle(toTarget));
                if (angle > maxAngle) {
                    flag(p, d, "KillAura", String.format(Locale.ROOT, "hit %.0f deg off-aim", angle), 3);
                    e.setCancelled(true);
                    return;
                }
            }
            // two different targets in the same tick
            if (d.lastTarget != null && !d.lastTarget.equals(target.getUniqueId()) && now - d.lastHitAt < 50) {
                flag(p, d, "KillAura", "hit 2 targets in one tick", 3);
                e.setCancelled(true);
            }
            d.lastTarget = target.getUniqueId();
            d.lastHitAt = now;
        }
    }

    private static double distanceToBox(Vector eye, BoundingBox b) {
        double x = Math.max(b.getMinX(), Math.min(eye.getX(), b.getMaxX()));
        double y = Math.max(b.getMinY(), Math.min(eye.getY(), b.getMaxY()));
        double z = Math.max(b.getMinZ(), Math.min(eye.getZ(), b.getMaxZ()));
        return eye.distance(new Vector(x, y, z));
    }

    // ------------------------------------------------------------------ movement

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Data d = data.get(p.getUniqueId());
        if (d == null) return;
        Location from = e.getFrom(), to = e.getTo();
        if (from.getWorld() != to.getWorld()) { d.resetMovement(); return; }
        if (d.kbToken != null && d.kbStart.getWorld() == to.getWorld()) {
            double push = (to.getX() - d.kbStart.getX()) * d.kbDir.getX() + (to.getZ() - d.kbStart.getZ()) * d.kbDir.getZ();
            if (push > d.kbMax) d.kbMax = push;
        }

        long now = System.currentTimeMillis();
        boolean exempt = now < d.graceUntil || movementExempt(p);
        if (iceBelow(to)) d.lastIce = now;
        boolean grounded = nearSolid(to);
        if (grounded && !exempt) d.lastGood = to.clone();

        if (speedOn) {
            double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
            d.windowDist += Math.sqrt(dx * dx + dz * dz);
            if (exempt) d.windowExempt = true;
            if (now - d.windowStart >= 1000) {
                double secs = (now - d.windowStart) / 1000.0;
                double bps = d.windowDist / secs;
                double limit = maxBps;
                PotionEffect sp = p.getPotionEffect(PotionEffectType.SPEED);
                if (sp != null) limit *= 1 + speedBonus * (sp.getAmplifier() + 1);
                if (now - d.lastIce < 2000) limit *= iceMult;
                if (!d.windowExempt && secs < 3 && bps > limit) {
                    if (++d.fastWindows >= speedWindows) {
                        flag(p, d, "Speed", String.format(Locale.ROOT, "%.1f/%.1f blocks/s", bps, limit), 2);
                        setback(p, d);
                        d.fastWindows = 0;
                    }
                } else d.fastWindows = 0;
                d.windowStart = now;
                d.windowDist = 0;
                d.windowExempt = false;
            }
        }

        if (flyOn) {
            double dy = to.getY() - from.getY();
            if (exempt || grounded || nearClimbOrFluid(to)) {
                d.hoverMoves = 0;
            } else if (dy > -0.03) {
                if (++d.hoverMoves > maxHover) {
                    flag(p, d, "Fly", String.format(Locale.ROOT, "%d moves in the air, dy %.2f", d.hoverMoves, dy), 3);
                    setback(p, d);
                    d.hoverMoves = 0;
                }
            } else if (dy < -0.2) {
                d.hoverMoves = Math.max(0, d.hoverMoves - 2);
            }
        }
    }

    private boolean movementExempt(Player p) {
        if (skip(p)) return true;
        if (p.getAllowFlight() || p.isFlying() || p.isGliding() || p.isInsideVehicle() || p.isRiptiding()
                || p.isSwimming() || p.isDead()) return true;
        return p.hasPotionEffect(PotionEffectType.LEVITATION) || p.hasPotionEffect(PotionEffectType.SLOW_FALLING)
                || p.hasPotionEffect(PotionEffectType.DOLPHINS_GRACE);
    }

    private static boolean iceBelow(Location l) {
        return Tag.ICE.isTagged(l.clone().add(0, -0.5, 0).getBlock().getType())
                || Tag.ICE.isTagged(l.clone().add(0, -1.0, 0).getBlock().getType());
    }

    private static boolean nearSolid(Location l) {
        for (int x = (int) Math.floor(l.getX() - 0.5); x <= (int) Math.floor(l.getX() + 0.5); x++)
            for (int y = (int) Math.floor(l.getY() - 0.7); y <= (int) Math.floor(l.getY() + 0.2); y++)
                for (int z = (int) Math.floor(l.getZ() - 0.5); z <= (int) Math.floor(l.getZ() + 0.5); z++) {
                    Block b = l.getWorld().getBlockAt(x, y, z);
                    if (b.getType().isSolid() || !b.isPassable()) return true;
                }
        return false;
    }

    private static boolean nearClimbOrFluid(Location l) {
        for (int x = -1; x <= 1; x++)
            for (int y = -1; y <= 2; y++)
                for (int z = -1; z <= 1; z++) {
                    Block b = l.clone().add(x * 0.6, y, z * 0.6).getBlock();
                    Material m = b.getType();
                    if (b.isLiquid() || Tag.CLIMBABLE.isTagged(m) || m == Material.COBWEB || m == Material.POWDER_SNOW
                            || m == Material.SCAFFOLDING || m == Material.BUBBLE_COLUMN || m == Material.SLIME_BLOCK
                            || m == Material.HONEY_BLOCK || m == Material.SWEET_BERRY_BUSH) return true;
                }
        return false;
    }

    private void setback(Player p, Data d) {
        Location back = d.lastGood;
        if (back == null || back.getWorld() != p.getWorld()) return;
        Location dest = back.clone();
        dest.setYaw(p.getLocation().getYaw());
        dest.setPitch(p.getLocation().getPitch());
        p.teleportAsync(dest);
        d.resetMovement();
    }

    // ------------------------------------------------------------------ violations

    private void flag(Player p, Data d, String check, String info, double add) {
        d.vl += add;
        plugin.behaviorAlert(p, check, info, d.vl);
        if (punishOn && d.vl >= punishVl && !d.punished) {
            d.punished = true;
            plugin.behaviorPunish(p, check, info);
        }
    }

    private static final class Data {
        volatile double vl;
        boolean punished;
        long graceUntil, teleGraceUntil, lastIce, lastHitAt, lastMeleeTaken, breakStart;
        volatile int kbLow;
        volatile Object kbToken;
        volatile Location kbStart;
        volatile Vector kbDir;
        volatile double kbMax;
        UUID lastTarget;
        Location lastGood, breakBlock;
        final ArrayDeque<Long> places = new ArrayDeque<>();
        long windowStart = System.currentTimeMillis();
        double windowDist;
        boolean windowExempt = true;
        int fastWindows, hoverMoves;
        final ArrayDeque<Long> hits = new ArrayDeque<>();

        Data(Player p) {
            lastGood = p.getLocation();
        }

        void grace(long ms) { graceUntil = Math.max(graceUntil, System.currentTimeMillis() + ms); }

        void resetMovement() {
            windowStart = System.currentTimeMillis();
            windowDist = 0;
            windowExempt = true;
            fastWindows = 0;
            hoverMoves = 0;
        }
    }
}
