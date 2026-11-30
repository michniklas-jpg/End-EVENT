package de.endevent;

import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.chat.hover.content.Text;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.ItemDespawnEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Random;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * End-Event: Das End ist gesperrt, bis ein Admin es öffnet (sofort oder per Countdown).
 * Dann kämpfen alle gemeinsam gegen einen Enderdrachen mit mehrfachem Leben.
 * Das Drachenei bekommt nur, wer im Umkreis allein ist.
 */
public class EndEvent extends JavaPlugin implements Listener, TabExecutor {

    private boolean open;
    private File stateFile;

    private BossBar bar;
    private BukkitTask countdown;
    private long countdownEnd;
    private long countdownTotal;
    private long lastAnnounced = -1;
    private final Map<UUID, Long> deniedAt = new HashMap<>();

    // Ablauf: Teleport-Phase (15 s), Spawn-Sequenz (10 s)
    private boolean armed;
    private boolean spawning;
    private BukkitTask seqTask;
    private EnderDragon seqDragon;
    private UUID ownDragonId;
    private BossBar dragonBar;
    private BukkitTask barTask;
    private boolean eggSpawned;
    private final Random random = new Random();

    // ------------------------------------------------------------------
    // Start
    // ------------------------------------------------------------------

    @Override
    public void onEnable() {
        saveDefaultConfig();
        stateFile = new File(getDataFolder(), "state.yml");
        if (stateFile.exists()) {
            YamlConfiguration st = YamlConfiguration.loadConfiguration(stateFile);
            open = st.getBoolean("open", false);
            eggSpawned = st.getBoolean("egg-spawned", false);
        }

        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("endevent").setExecutor(this);
        getCommand("endevent").setTabCompleter(this);

        // Drachen, die schon existieren, bekommen ihr Leben
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (World w : endWorlds()) ensureDragons(w);
        }, 40L);
        getLogger().info("EndEvent aktiv. Das End ist " + (open ? "OFFEN" : "gesperrt") + ".");
    }

    @Override
    public void onDisable() {
        cancelCountdown();
        abortSequence();
        removeDragonBar();
    }

    private void saveState() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("open", open);
        y.set("egg-spawned", eggSpawned);
        try {
            getDataFolder().mkdirs();
            y.save(stateFile);
        } catch (IOException ex) {
            getLogger().warning("state.yml konnte nicht gespeichert werden: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Hilfen
    // ------------------------------------------------------------------

    private String msg(String key, String... kv) {
        String s = getConfig().getString("messages." + key, key);
        for (int i = 0; i + 1 < kv.length; i += 2) s = s.replace("{" + kv[i] + "}", kv[i + 1]);
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    private String prefixed(String key, String... kv) {
        return ChatColor.translateAlternateColorCodes('&', getConfig().getString("messages.prefix", "")) + msg(key, kv);
    }

    private List<World> endWorlds() {
        List<World> out = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) if (w.getEnvironment() == World.Environment.THE_END) out.add(w);
        return out;
    }

    private static String time(long seconds) {
        long m = seconds / 60;
        long s = seconds % 60;
        return m > 0 ? m + ":" + String.format("%02d", s) + " min" : s + " s";
    }

    private void play(String sound, float vol, float pitch) {
        for (Player p : Bukkit.getOnlinePlayers()) p.playSound(p.getLocation(), sound, vol, pitch);
    }

    // ------------------------------------------------------------------
    // Öffnen / Schließen / Countdown
    // ------------------------------------------------------------------

    private void cancelCountdown() {
        if (countdown != null) {
            countdown.cancel();
            countdown = null;
        }
        if (bar != null) {
            bar.removeAll();
            bar = null;
        }
        countdownEnd = 0;
        lastAnnounced = -1;
        armed = false;
        spawning = false;
    }

    private void startCountdown(long seconds) {
        cancelCountdown();
        countdownTotal = seconds;
        countdownEnd = System.currentTimeMillis() + countdownTotal * 1000L;
        bar = Bukkit.createBossBar(msg("bossbar", "time", time(countdownTotal)), BarColor.PURPLE, BarStyle.SOLID);
        for (Player p : Bukkit.getOnlinePlayers()) bar.addPlayer(p);

        Bukkit.broadcastMessage(prefixed("countdown-started", "time", time(countdownTotal)));
        play("block.beacon.activate", 1f, 1f);

        countdown = Bukkit.getScheduler().runTaskTimer(this, this::tickCountdown, 20L, 20L);
    }

    private void tickCountdown() {
        long remaining = (countdownEnd - System.currentTimeMillis() + 999) / 1000;

        int openAt = Math.max(1, getConfig().getInt("event.open-seconds-before", 15));
        int spawnAt = Math.max(1, getConfig().getInt("event.spawn-seconds-before", 10));

        // Phase 1: End wird geöffnet, im Chat kann man sich teleportieren. Der Drache wird versteckt und festgehalten.
        if (!armed && remaining <= openAt) {
            armed = true;
            prepareDragon();
            if (!open) openEnd();
        }
        // Phase 2: Der Drache erscheint (Sequenz dauert spawn-duration-seconds)
        if (!spawning && remaining <= spawnAt) {
            spawning = true;
            startSpawn();
        }

        if (remaining <= 0) {
            cancelCountdown();
            return;
        }
        if (bar != null) {
            bar.setTitle(msg("bossbar", "time", time(remaining)));
            bar.setProgress(Math.max(0.0, Math.min(1.0, remaining / (double) countdownTotal)));
        }
        if (remaining == lastAnnounced) return;
        boolean announce = remaining == 600 || remaining == 300 || remaining == 120 || remaining == 60
                || remaining == 30 || remaining == 10 || remaining <= 5;
        if (announce) {
            lastAnnounced = remaining;
            if (remaining <= 10) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    p.sendTitle("\u00a7d\u00a7l" + remaining, msg("subtitle-countdown", "time", time(remaining)), 0, 25, 5);
                    p.playSound(p.getLocation(), "block.note_block.pling", 1f, remaining <= 3 ? 1.6f : 1.2f);
                }
            } else {
                Bukkit.broadcastMessage(prefixed("countdown-started", "time", time(remaining)));
                play("block.note_block.pling", 0.8f, 1f);
            }
        }
    }

    private void openEnd() {
        open = true;
        saveState();
        for (World w : endWorlds()) ensureDragons(w);

        for (Player p : Bukkit.getOnlinePlayers()) {
            p.sendTitle(msg("title-open"), msg("subtitle-open"), 10, 70, 20);
            TextComponent line = new TextComponent(prefixed("opened-chat"));
            TextComponent btn = new TextComponent(msg("join-button"));
            btn.setClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/endevent join"));
            btn.setHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new Text(new ComponentBuilder(msg("join-hover")).create())));
            line.addExtra(btn);
            p.spigot().sendMessage(line);
        }
        play("entity.ender_dragon.growl", 1f, 0.8f);

        if (getConfig().getBoolean("event.auto-teleport", false)) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getGameMode() != GameMode.SPECTATOR) teleportToEnd(p);
            }
        }
    }

    private void closeEnd() {
        cancelCountdown();
        open = false;
        saveState();
        if (getConfig().getBoolean("event.close-sends-players-out", true)) {
            Location out = Bukkit.getWorlds().get(0).getSpawnLocation().add(0.5, 0, 0.5);
            for (World w : endWorlds()) {
                for (Player p : new ArrayList<>(w.getPlayers())) {
                    if (!p.hasPermission("endevent.bypass")) p.teleport(out);
                }
            }
        }
    }

    /** Teleportiert auf die Spawn-Plattform im End (wird bei Bedarf gebaut). */
    private void teleportToEnd(Player p) {
        List<World> ends = endWorlds();
        if (ends.isEmpty()) {
            p.sendMessage(prefixed("no-end-world"));
            return;
        }
        World end = ends.get(0);
        Location spawn = end.getSpawnLocation();
        Block below = spawn.getBlock().getRelative(0, -1, 0);
        if (below.getType().isAir()) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    end.getBlockAt(spawn.getBlockX() + dx, spawn.getBlockY() - 1, spawn.getBlockZ() + dz).setType(Material.OBSIDIAN);
                    for (int dy = 0; dy < 3; dy++) {
                        end.getBlockAt(spawn.getBlockX() + dx, spawn.getBlockY() + dy, spawn.getBlockZ() + dz).setType(Material.AIR);
                    }
                }
            }
        }
        p.teleport(spawn.clone().add(0.5, 0, 0.5));
        p.sendMessage(prefixed("joined"));
    }

    // ------------------------------------------------------------------
    // Sperre
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        Location to = e.getTo();
        if (to == null || to.getWorld() == null) return;
        if (to.getWorld().getEnvironment() != World.Environment.THE_END) return;
        if (e.getFrom().getWorld() == to.getWorld()) return;
        if (open || e.getPlayer().hasPermission("endevent.bypass")) return;

        e.setCancelled(true);
        long now = System.currentTimeMillis();
        Long last = deniedAt.get(e.getPlayer().getUniqueId());
        if (last == null || now - last > 3000L) {
            deniedAt.put(e.getPlayer().getUniqueId(), now);
            e.getPlayer().sendMessage(prefixed("closed"));
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (bar != null) bar.addPlayer(p);
        if (!open && p.getWorld().getEnvironment() == World.Environment.THE_END && !p.hasPermission("endevent.bypass")) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (p.isOnline()) p.teleport(Bukkit.getWorlds().get(0).getSpawnLocation().add(0.5, 0, 0.5));
            }, 5L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        deniedAt.remove(e.getPlayer().getUniqueId());
        if (bar != null) bar.removePlayer(e.getPlayer());
    }

    // ------------------------------------------------------------------
    // Enderdrache mit mehr Leben
    // ------------------------------------------------------------------

    private Attribute maxHealthAttribute() {
        Attribute a = Registry.ATTRIBUTE.get(NamespacedKey.minecraft("max_health"));
        if (a == null) a = Registry.ATTRIBUTE.get(NamespacedKey.minecraft("generic.max_health"));
        return a;
    }

    private double targetMax() {
        return 200.0 * Math.max(1.0, getConfig().getDouble("dragon.health-multiplier", 4.0));
    }

    private void applyHealth(EnderDragon d) {
        Attribute attr = maxHealthAttribute();
        if (attr == null) return;
        AttributeInstance inst = d.getAttribute(attr);
        if (inst == null) return;
        double target = targetMax();
        double oldMax = inst.getBaseValue();
        if (oldMax >= target - 0.01) return;
        double ratio = oldMax > 0 ? Math.min(1.0, d.getHealth() / oldMax) : 1.0;
        inst.setBaseValue(target);
        d.setHealth(Math.max(1.0, Math.min(target, target * ratio)));
    }

    private void ensureDragons(World w) {
        for (EnderDragon d : w.getEntitiesByClass(EnderDragon.class)) applyHealth(d);
    }

    @EventHandler
    public void onSpawn(EntitySpawnEvent e) {
        if (!(e.getEntity() instanceof EnderDragon d)) return;
        Bukkit.getScheduler().runTask(this, () -> {
            if (d.isValid()) applyHealth(d);
        });
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent e) {
        World w = e.getPlayer().getWorld();
        if (w.getEnvironment() == World.Environment.THE_END) ensureDragons(w);
    }

    // ------------------------------------------------------------------
    // Drachen-Spawn mit Effekten
    // ------------------------------------------------------------------

    private EnderDragon firstDragon(World w) {
        Collection<EnderDragon> all = w.getEntitiesByClass(EnderDragon.class);
        for (EnderDragon d : all) if (d.isValid() && !d.isDead()) return d;
        return null;
    }

    private int centerY(World w) {
        w.getChunkAt(0, 0); // Chunk laden
        return w.getHighestBlockYAt(0, 0) + 1;
    }

    private Location hoverLoc(World w) {
        return new Location(w, 0.5, centerY(w) + 35, 0.5);
    }

    /** Vor dem Spawn: Der Drache wartet unsichtbar, still und unverwundbar hoch über der Insel. */
    private void prepareDragon() {
        for (World w : endWorlds()) {
            EnderDragon d = firstDragon(w);
            if (d == null) continue;
            applyHealth(d);
            d.setInvulnerable(true);
            d.setSilent(true);
            d.setInvisible(true);
            d.setPhase(EnderDragon.Phase.HOVER);
            d.teleport(hoverLoc(w).add(0, 55, 0));
        }
    }

    private void restoreDragon(EnderDragon d) {
        if (d == null || !d.isValid()) return;
        d.setInvulnerable(false);
        d.setGlowing(false);
        d.setInvisible(false);
        d.setSilent(false);
        d.setPhase(EnderDragon.Phase.CIRCLING);
    }

    private void abortSequence() {
        if (seqTask != null) {
            seqTask.cancel();
            seqTask = null;
        }
        if (seqDragon != null) {
            restoreDragon(seqDragon);
            seqDragon = null;
        }
        for (World w : endWorlds()) {
            EnderDragon d = firstDragon(w);
            if (d != null && d.isInvulnerable()) restoreDragon(d);
        }
    }

    private void sendToEnd(World w, String sound, float vol, float pitch) {
        for (Player p : w.getPlayers()) p.playSound(p.getLocation(), sound, vol, pitch);
    }

    private void particles(World w, Particle type, double x, double y, double z, int count, double dx, double dy, double dz, double speed) {
        for (Player p : w.getPlayers()) p.spawnParticle(type, x, y, z, count, dx, dy, dz, speed);
    }

    private void startSpawn() {
        List<World> ends = endWorlds();
        if (ends.isEmpty()) return;
        abortSequence();
        final World w = ends.get(0);
        final Location hover = hoverLoc(w);
        final Location start = hover.clone().add(0, 55, 0);
        final int cy = centerY(w);

        EnderDragon found = firstDragon(w);
        boolean own = false;
        if (found == null) {
            found = w.spawn(start, EnderDragon.class);
            own = true;
        }
        final EnderDragon dragon = found;
        seqDragon = dragon;
        dragon.setInvulnerable(true);
        dragon.setSilent(true);
        dragon.setInvisible(false);
        dragon.setGlowing(true);
        dragon.setPhase(EnderDragon.Phase.HOVER);
        applyHealth(dragon);
        if (own) {
            ownDragonId = dragon.getUniqueId();
            createDragonBar(dragon);
        } else {
            ownDragonId = null;
        }

        final int total = Math.max(40, getConfig().getInt("event.spawn-duration-seconds", 10) * 20);
        final String title = msg("spawn-title");
        final String subtitle = msg("spawn-subtitle");

        sendToEnd(w, "entity.ender_dragon.growl", 1.5f, 0.6f);
        for (Player p : w.getPlayers()) p.sendTitle(msg("spawn-start-title"), msg("spawn-start-subtitle"), 5, 40, 10);

        seqTask = Bukkit.getScheduler().runTaskTimer(this, new Runnable() {
            int t = 0;

            @Override
            public void run() {
                if (!dragon.isValid()) {
                    cancelSeq();
                    return;
                }
                double prog = Math.min(1.0, t / (double) total);
                double ease = 1.0 - Math.pow(1.0 - prog, 2);

                // Drache sinkt von oben auf seine Position über der Insel
                Location loc = start.clone().add(hover.clone().subtract(start).toVector().multiply(ease));
                loc.setYaw((float) (t * 3.0 % 360));
                dragon.teleport(loc);
                if (t % 10 == 0) dragon.setPhase(EnderDragon.Phase.HOVER);

                double cx = 0.5;
                double cz = 0.5;

                // Wachsender Partikelring um die Insel + Lichtsäule zum Drachen
                if (t % 2 == 0) {
                    double radius = 3 + prog * 16;
                    int points = 28;
                    double rot = t * 0.12;
                    for (int i = 0; i < points; i++) {
                        double a = rot + i * (Math.PI * 2 / points);
                        double x = cx + Math.cos(a) * radius;
                        double z = cz + Math.sin(a) * radius;
                        particles(w, Particle.PORTAL, x, cy + 0.3, z, 4, 0.2, 0.6, 0.2, 0.4);
                        particles(w, Particle.END_ROD, x, cy + 0.8 + prog * 2, z, 1, 0.05, 0.3, 0.05, 0.02);
                    }
                }
                if (t % 4 == 0) {
                    for (double y = cy; y < loc.getY(); y += 2.5) {
                        particles(w, Particle.END_ROD, cx, y, cz, 1, 0.3, 0.1, 0.3, 0.01);
                        particles(w, Particle.REVERSE_PORTAL, cx, y, cz, 2, 0.5, 0.2, 0.5, 0.2);
                    }
                }
                // Aura um den Drachen
                if (t % 3 == 0) {
                    particles(w, Particle.PORTAL, loc.getX(), loc.getY() + 2, loc.getZ(), 30, 5, 2, 5, 0.6);
                    particles(w, Particle.CLOUD, loc.getX(), loc.getY() + 1, loc.getZ(), 6, 3, 1, 3, 0.05);
                }
                // Blitze und Donner jede Sekunde, heftiger zum Ende
                if (t % 20 == 10) {
                    double r = 8 + random.nextDouble() * 12;
                    double a = random.nextDouble() * Math.PI * 2;
                    w.strikeLightningEffect(new Location(w, cx + Math.cos(a) * r, cy, cz + Math.sin(a) * r));
                    if (prog > 0.6) {
                        double a2 = random.nextDouble() * Math.PI * 2;
                        w.strikeLightningEffect(new Location(w, cx + Math.cos(a2) * (r * 0.6), cy, cz + Math.sin(a2) * (r * 0.6)));
                    }
                    sendToEnd(w, "entity.lightning_bolt.thunder", 1.0f, 0.7f + (float) prog * 0.5f);
                }
                if (t == total / 2) {
                    sendToEnd(w, "entity.warden.sonic_boom", 1.0f, 0.6f);
                    particles(w, Particle.EXPLOSION_EMITTER, loc.getX(), loc.getY(), loc.getZ(), 2, 3, 1, 3, 0);
                }
                if (t % 20 == 0 && t > 0 && t < total) {
                    sendToEnd(w, "entity.ender_dragon.growl", 1.0f, 0.5f + (float) prog * 0.7f);
                }

                if (t >= total) {
                    finishSpawn(w, dragon, loc, title, subtitle);
                    cancelSeq();
                    return;
                }
                t++;
            }

            private void cancelSeq() {
                if (seqTask != null) {
                    seqTask.cancel();
                    seqTask = null;
                }
            }
        }, 1L, 1L);
    }

    private void finishSpawn(World w, EnderDragon dragon, Location loc, String title, String subtitle) {
        dragon.setInvulnerable(false);
        dragon.setGlowing(false);
        dragon.setSilent(false);
        dragon.setPhase(EnderDragon.Phase.CIRCLING);
        applyHealth(dragon);
        seqDragon = null;

        for (Player p : w.getPlayers()) p.sendTitle(title, subtitle, 5, 50, 15);
        sendToEnd(w, "entity.wither.spawn", 1.5f, 0.8f);
        sendToEnd(w, "entity.generic.explode", 1.5f, 0.6f);
        particles(w, Particle.EXPLOSION_EMITTER, loc.getX(), loc.getY(), loc.getZ(), 6, 4, 2, 4, 0);
        // Druckwelle
        for (int ring = 0; ring < 3; ring++) {
            final int r = ring;
            Bukkit.getScheduler().runTaskLater(this, () -> {
                double radius = 6 + r * 8;
                for (int i = 0; i < 60; i++) {
                    double a = i * (Math.PI * 2 / 60);
                    particles(w, Particle.CLOUD, 0.5 + Math.cos(a) * radius, loc.getY() - 8, 0.5 + Math.sin(a) * radius, 2, 0.2, 0.3, 0.2, 0.05);
                }
            }, ring * 4L);
        }
        Bukkit.broadcastMessage(prefixed("spawned"));
    }

    // ------------------------------------------------------------------
    // Eigene Boss-Leiste (nur für Drachen, die das Plugin selbst spawnt)
    // ------------------------------------------------------------------

    private void createDragonBar(EnderDragon d) {
        removeDragonBar();
        dragonBar = Bukkit.createBossBar(msg("dragon-bar"), BarColor.PINK, BarStyle.SOLID);
        barTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!d.isValid() || d.isDead()) {
                removeDragonBar();
                return;
            }
            Attribute attr = maxHealthAttribute();
            AttributeInstance inst = attr == null ? null : d.getAttribute(attr);
            double max = inst == null ? 200.0 : inst.getValue();
            dragonBar.setProgress(Math.max(0.0, Math.min(1.0, d.getHealth() / max)));
            for (Player p : d.getWorld().getPlayers()) dragonBar.addPlayer(p);
        }, 0L, 5L);
    }

    private void removeDragonBar() {
        if (barTask != null) {
            barTask.cancel();
            barTask = null;
        }
        if (dragonBar != null) {
            dragonBar.removeAll();
            dragonBar = null;
        }
    }

    // ------------------------------------------------------------------
    // Drache besiegt: Portal und Drachenei (nur einmal)
    // ------------------------------------------------------------------

    @EventHandler
    public void onDragonDeath(EntityDeathEvent e) {
        if (!(e.getEntity() instanceof EnderDragon d)) return;
        World w = d.getWorld();
        Player killer = d.getKiller();
        Bukkit.broadcastMessage(prefixed("dragon-dead", "player", killer == null ? "?" : killer.getName()));
        boolean own = ownDragonId != null && ownDragonId.equals(d.getUniqueId());
        removeDragonBar();

        // Portal (nur bei selbst gespawntem Drachen nötig) und Ei nach der Todesanimation
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (own && w.getEnderDragonBattle() != null) w.getEnderDragonBattle().generateEndPortal(true);
        }, 260L);
        Bukkit.getScheduler().runTaskLater(this, () -> ensureEgg(w), 340L);
    }

    /** Das Drachenei erscheint nur einmal auf der Insel. */
    private void ensureEgg(World w) {
        if (eggSpawned || !getConfig().getBoolean("egg.spawn-on-kill", true)) return;
        w.getChunkAt(0, 0);
        int top = w.getHighestBlockYAt(0, 0);
        for (int y = top; y >= top - 6; y--) {
            if (w.getBlockAt(0, y, 0).getType() == Material.DRAGON_EGG) {
                eggSpawned = true;
                saveState();
                return;
            }
        }
        w.getBlockAt(0, top + 1, 0).setType(Material.DRAGON_EGG);
        eggSpawned = true;
        saveState();
    }

    // ------------------------------------------------------------------
    // Drachenei: nur wer allein ist, bekommt es
    // ------------------------------------------------------------------

    private boolean eggProtected() {
        return getConfig().getBoolean("egg.protected", true);
    }

    private int othersNear(Player p) {
        double r = Math.max(1.0, getConfig().getDouble("egg.radius", 10.0));
        int count = 0;
        for (Player o : p.getWorld().getPlayers()) {
            if (o.equals(p) || o.getGameMode() == GameMode.SPECTATOR) continue;
            if (o.getLocation().distanceSquared(p.getLocation()) <= r * r) count++;
        }
        return count;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEggClick(PlayerInteractEvent e) {
        if (!eggProtected()) return;
        Action a = e.getAction();
        if (a != Action.LEFT_CLICK_BLOCK && a != Action.RIGHT_CLICK_BLOCK) return;
        Block b = e.getClickedBlock();
        if (b == null || b.getType() != Material.DRAGON_EGG) return;

        e.setCancelled(true); // verhindert, dass das Ei wegspringt
        if (a == Action.RIGHT_CLICK_BLOCK && e.getHand() != EquipmentSlot.HAND) return;

        Player p = e.getPlayer();
        int others = othersNear(p);
        if (others > 0) {
            p.sendMessage(prefixed("egg-not-alone", "count", String.valueOf(others),
                    "radius", String.valueOf((int) getConfig().getDouble("egg.radius", 10.0))));
            return;
        }
        b.setType(Material.AIR);
        for (ItemStack left : p.getInventory().addItem(new ItemStack(Material.DRAGON_EGG)).values()) {
            p.getWorld().dropItem(p.getLocation(), left);
        }
        Bukkit.broadcastMessage(prefixed("egg-taken", "player", p.getName()));
        play("ui.toast.challenge_complete", 1f, 1f);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggBreak(BlockBreakEvent e) {
        if (eggProtected() && e.getBlock().getType() == Material.DRAGON_EGG) e.setCancelled(true);
    }

    /** Das Ei darf nicht von selbst teleportieren. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggMove(BlockFromToEvent e) {
        if (eggProtected() && e.getBlock().getType() == Material.DRAGON_EGG) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggFall(EntityChangeBlockEvent e) {
        if (eggProtected() && e.getBlock().getType() == Material.DRAGON_EGG) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggExplode(EntityExplodeEvent e) {
        if (eggProtected()) e.blockList().removeIf(b -> b.getType() == Material.DRAGON_EGG);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggBlockExplode(BlockExplodeEvent e) {
        if (eggProtected()) e.blockList().removeIf(b -> b.getType() == Material.DRAGON_EGG);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggPistonExtend(BlockPistonExtendEvent e) {
        if (eggProtected() && e.getBlocks().stream().anyMatch(b -> b.getType() == Material.DRAGON_EGG)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggPistonRetract(BlockPistonRetractEvent e) {
        if (eggProtected() && e.getBlocks().stream().anyMatch(b -> b.getType() == Material.DRAGON_EGG)) e.setCancelled(true);
    }

    /** Ein Ei-Item verschwindet nie von selbst. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEggDespawn(ItemDespawnEvent e) {
        Entity it = e.getEntity();
        if (it instanceof Item i && i.getItemStack().getType() == Material.DRAGON_EGG) {
            e.setCancelled(true);
            i.setTicksLived(1);
        }
    }

    // ------------------------------------------------------------------
    // Befehl
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        boolean admin = sender.hasPermission("endevent.admin");

        switch (sub) {
            case "status" -> {
                if (countdown != null) {
                    long remaining = Math.max(0, (countdownEnd - System.currentTimeMillis() + 999) / 1000);
                    sender.sendMessage(prefixed("status-countdown", "time", time(remaining)));
                } else if (open) {
                    String health = "?";
                    String max = String.valueOf((int) targetMax());
                    for (World w : endWorlds()) {
                        for (EnderDragon d : w.getEntitiesByClass(EnderDragon.class)) {
                            health = String.valueOf((int) d.getHealth());
                            break;
                        }
                    }
                    sender.sendMessage(prefixed("status-open", "health", health, "max", max));
                } else {
                    sender.sendMessage(prefixed("status-closed"));
                }
            }
            case "join" -> {
                if (!(sender instanceof Player p)) {
                    sender.sendMessage(prefixed("only-player"));
                    return true;
                }
                if (!open && !p.hasPermission("endevent.bypass")) {
                    p.sendMessage(prefixed("not-open"));
                    return true;
                }
                teleportToEnd(p);
            }
            case "open" -> {
                if (!admin) {
                    sender.sendMessage(prefixed("no-permission"));
                } else if (open) {
                    sender.sendMessage(prefixed("already-open"));
                } else {
                    cancelCountdown();
                    openEnd();
                    sender.sendMessage(prefixed("opened-now"));
                }
            }
            case "close" -> {
                if (!admin) {
                    sender.sendMessage(prefixed("no-permission"));
                } else if (!open && countdown == null) {
                    sender.sendMessage(prefixed("already-closed"));
                } else {
                    closeEnd();
                    sender.sendMessage(prefixed("closed-now"));
                }
            }
            case "start" -> {
                if (!admin) {
                    sender.sendMessage(prefixed("no-permission"));
                    return true;
                }
                if (open) {
                    sender.sendMessage(prefixed("already-open"));
                    return true;
                }
                long seconds = Math.max(1, getConfig().getInt("event.default-countdown-minutes", 10)) * 60L;
                if (args.length >= 2) {
                    String a = args[1].toLowerCase();
                    try {
                        if (a.endsWith("s")) seconds = Math.max(5, Math.min(14400, Long.parseLong(a.substring(0, a.length() - 1))));
                        else seconds = Math.max(1, Math.min(240, Long.parseLong(a))) * 60L;
                    } catch (NumberFormatException ex) {
                        sender.sendMessage(prefixed("usage"));
                        return true;
                    }
                }
                startCountdown(seconds);
            }
            case "spawn" -> {
                if (!admin) {
                    sender.sendMessage(prefixed("no-permission"));
                    return true;
                }
                if (endWorlds().isEmpty()) {
                    sender.sendMessage(prefixed("no-end-world"));
                    return true;
                }
                cancelCountdown();
                if (!open) {
                    open = true;
                    saveState();
                }
                startSpawn();
            }
            case "stop" -> {
                if (!admin) {
                    sender.sendMessage(prefixed("no-permission"));
                } else if (countdown == null && seqTask == null) {
                    sender.sendMessage(prefixed("no-countdown"));
                } else {
                    cancelCountdown();
                    abortSequence();
                    Bukkit.broadcastMessage(prefixed("countdown-stopped"));
                }
            }
            default -> sender.sendMessage(prefixed("usage"));
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            List<String> all = sender.hasPermission("endevent.admin")
                    ? List.of("status", "join", "open", "close", "start", "spawn", "stop")
                    : List.of("status", "join");
            for (String s : all) if (s.startsWith(args[0].toLowerCase())) out.add(s);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("start") && sender.hasPermission("endevent.admin")) {
            out.addAll(List.of("1", "5", "10", "30", "20s"));
        }
        return out;
    }
}
