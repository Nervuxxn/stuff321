package me.domain;

import java.io.File;
import java.io.IOException;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class DomainPlugin extends JavaPlugin implements Listener {

    private static final String OWNER = "xnervuv";
    private static final long COOLDOWN_MS = 30_000;
    private static final int LAYERS = 3;

    private static final class Duel {
        UUID a, b;
        Location center;
        BukkitTask task;
        int ticks;
        final net.kyori.adventure.bossbar.BossBar bar = net.kyori.adventure.bossbar.BossBar.bossBar(
                Component.text("Domain Expansion"), 1f,
                net.kyori.adventure.bossbar.BossBar.Color.PURPLE,
                net.kyori.adventure.bossbar.BossBar.Overlay.PROGRESS);
        // original state of every block in and around the dome, so it can all be put back
        final Map<Location, org.bukkit.block.data.BlockData> original = new HashMap<>();
        final List<Location> wall = new ArrayList<>();
        final Set<Entity> placed = new HashSet<>();
        boolean has(UUID id) { return a.equals(id) || b.equals(id); }
    }

    private final List<Duel> duels = new ArrayList<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private NamespacedKey key;
    private double radius;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        radius = getConfig().getDouble("radius", 15);
        key = new NamespacedKey(this, "domain_item");
        getServer().getPluginManager().registerEvents(this, this);
        restoreSavedArenas();
        for (Player p : Bukkit.getOnlinePlayers()) { grant(p); restore(p); }
    }

    @Override
    public void onDisable() {
        for (Duel d : new ArrayList<>(duels)) {
            duels.remove(d);
            close(d);
            restoreIfOnline(d.a);
            restoreIfOnline(d.b);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player user) || !user.getName().equalsIgnoreCase(OWNER)) return true;
        if (args.length == 0) return false;
        switch (args[0].toLowerCase()) {
            case "give" -> {
                Player t = Bukkit.getPlayerExact(OWNER);
                if (t == null) { sender.sendMessage(OWNER + " is not online."); return true; }
                ItemStack item = new ItemStack(Material.BOOK);
                ItemMeta meta = item.getItemMeta();
                meta.displayName(Component.text("Domain Expansion", NamedTextColor.DARK_PURPLE));
                meta.setEnchantmentGlintOverride(true);
                meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
                item.setItemMeta(meta);
                t.getInventory().addItem(item);
            }
            case "setkit" -> {
                if (!(sender instanceof Player p) || duelOf(p.getUniqueId()) != null) return true;
                YamlConfiguration y = new YamlConfiguration();
                y.set("items", encode(p.getInventory().getContents()));
                save(y, new File(getDataFolder(), "kit.yml"));
                sender.sendMessage("Kit saved from your current inventory.");
            }
            case "end", "terminate" -> {
                for (Duel d : new ArrayList<>(duels)) end(d, "Domain closed by an admin.");
            }
            default -> { return false; }
        }
        return true;
    }

    // ---------- start / end ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTag(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player user) || !(e.getEntity() instanceof Player target)) return;
        ItemStack hand = user.getInventory().getItemInMainHand();
        if (hand.getType() != Material.BOOK || !hand.hasItemMeta() || !hand.getItemMeta().getPersistentDataContainer().has(key)) return;
        e.setCancelled(true);
        if (!user.getName().equalsIgnoreCase(OWNER)) return;
        long now = System.currentTimeMillis();
        if (cooldowns.getOrDefault(user.getUniqueId(), 0L) > now) {
            user.sendMessage("Domain on cooldown: "
                    + ((cooldowns.get(user.getUniqueId()) - now + 999) / 1000) + "s left.");
            return;
        }
        if (!canDuel(user) || !canDuel(target)) return;
        for (Duel d : duels) {
            if (d.center.getWorld().equals(user.getWorld())
                    && d.center.distance(user.getLocation()) < radius * 2 + LAYERS * 2 + 2) {
                user.sendMessage("Too close to another domain.");
                return;
            }
        }
        cooldowns.put(user.getUniqueId(), now + COOLDOWN_MS);
        // Wait one tick so we don't swap inventories in the middle of an attack
        Bukkit.getScheduler().runTask(this, () -> start(user, target));
    }

    private boolean canDuel(Player p) {
        return p.isOnline() && !p.isDead() && duelOf(p.getUniqueId()) == null
                && !file(p.getUniqueId()).exists()
                && (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE);
    }

    private void start(Player a, Player b) {
        if (!canDuel(a) || !canDuel(b) || !a.getWorld().equals(b.getWorld())) return;
        Duel d = new Duel();
        d.a = a.getUniqueId();
        d.b = b.getUniqueId();
        d.center = a.getLocation();
        if (!stash(a)) return;
        if (!stash(b)) { restore(a); return; }
        duels.add(d);
        buildArena(d);
        ItemStack[] kit = kit();
        for (Player p : List.of(a, b)) {
            p.leaveVehicle();
            p.getInventory().setContents(Arrays.stream(kit)
                    .map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new));
            p.setFoodLevel(20);
            p.setFireTicks(0);
            p.setHealth(p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue());
            p.showBossBar(d.bar);
            p.sendMessage(Component.text("DOMAIN EXPANSION!", NamedTextColor.DARK_PURPLE));
            p.playSound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 1f, 0.7f);
        }
        d.task = Bukkit.getScheduler().runTaskTimer(this, () -> tick(d), 1L, 2L);
    }

    private void end(Duel d, String message) {
        if (!duels.remove(d)) return;
        close(d);
        for (UUID id : List.of(d.a, d.b)) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.sendMessage(message);
            restore(p);
        }
    }

    // ---------- the arena: real 3-layer glass, restored afterwards ----------

    private File arenaFile(Duel d) { return new File(getDataFolder(), "arenas/" + d.a + ".yml"); }

    private void buildArena(Duel d) {
        int r = (int) Math.ceil(radius) + LAYERS + 1;
        YamlConfiguration y = new YamlConfiguration();
        List<String> saved = new ArrayList<>();
        y.set("world", d.center.getWorld().getName());
        for (int x = -r; x <= r; x++)
            for (int dy = -r; dy <= r; dy++)
                for (int z = -r; z <= r; z++) {
                    org.bukkit.block.Block b = d.center.getBlock().getRelative(x, dy, z);
                    if (b.getY() < b.getWorld().getMinHeight() || b.getY() >= b.getWorld().getMaxHeight()) continue;
                    double dist = b.getLocation().add(0.5, 0.5, 0.5).distance(d.center);
                    if (dist >= radius + LAYERS || keep(b)) continue;
                    d.original.put(b.getLocation(), b.getBlockData());
                    if (dist >= radius) d.wall.add(b.getLocation());
                    saved.add(b.getX() + ";" + b.getY() + ";" + b.getZ() + ";" + b.getBlockData().getAsString());
                }
        y.set("blocks", saved);
        save(y, arenaFile(d)); // written before changing anything, in case of a crash
        repair(d);
    }

    /** Chests, spawners etc. and unbreakable blocks are never touched. */
    private boolean keep(org.bukkit.block.Block b) {
        return b.getState() instanceof org.bukkit.block.TileState || b.getType().getHardness() < 0;
    }

    private void repair(Duel d) {
        for (Location l : d.wall)
            if (l.getBlock().getType() != Material.PURPLE_STAINED_GLASS)
                l.getBlock().setType(Material.PURPLE_STAINED_GLASS, false);
    }

    private void close(Duel d) {
        d.task.cancel();
        for (Player p : Bukkit.getOnlinePlayers()) p.hideBossBar(d.bar);
        d.placed.forEach(Entity::remove);
        d.original.forEach((l, data) -> {
            if (!l.getBlock().getBlockData().equals(data)) l.getBlock().setBlockData(data, false);
        });
        // don't leave players or dropped items buried in the restored terrain
        for (Entity en : d.center.getWorld().getNearbyEntities(d.center, radius, radius, radius))
            if (en instanceof Player || en instanceof Item) {
                Location spot = safe(en.getLocation());
                if (spot.getY() != en.getLocation().getY()) en.teleport(spot);
            }
        arenaFile(d).delete();
    }

    private void restoreSavedArenas() {
        File[] files = new File(getDataFolder(), "arenas").listFiles();
        if (files == null) return;
        for (File f : files) {
            YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
            World world = Bukkit.getWorld(y.getString("world", ""));
            if (world == null) continue;
            for (String line : y.getStringList("blocks")) {
                String[] p = line.split(";", 4);
                world.getBlockAt(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]))
                        .setBlockData(Bukkit.createBlockData(p[3]), false);
            }
            f.delete();
        }
    }

    // ---------- saving inventories ----------

    private File file(UUID id) { return new File(getDataFolder(), "saves/" + id + ".yml"); }

    private String encode(ItemStack[] items) {
        return Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(items));
    }

    private ItemStack[] decode(String s) {
        if (s == null) return new ItemStack[0];
        return ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(s));
    }

    private boolean save(YamlConfiguration y, File f) {
        try { y.save(f); return true; }
        catch (IOException ex) { getLogger().severe("Could not save " + f + ": " + ex); return false; }
    }

    /** Opens the Ranked SMP extra inventory, or returns null if the player has none. */
    private Inventory openExtra(Player p) {
        String cmd = getConfig().getString("extra-inventory-command", "");
        if (cmd.isBlank()) return null;
        p.closeInventory();
        p.performCommand(cmd);
        InventoryType type = p.getOpenInventory().getTopInventory().getType();
        if (type == InventoryType.CRAFTING || type == InventoryType.CREATIVE) return null;
        return p.getOpenInventory().getTopInventory();
    }

    /** Writes everything to disk FIRST, then empties the extra inventory and main inventory. */
    private boolean stash(Player p) {
        p.closeInventory();
        Inventory extra = openExtra(p);
        ItemStack[] extraItems = new ItemStack[extra == null ? 0 : extra.getSize()];
        List<String> ignore = getConfig().getStringList("extra-inventory-ignore");
        for (int i = 0; i < extraItems.length; i++) {
            ItemStack item = extra.getItem(i);
            if (item != null && !item.isEmpty() && !ignore.contains(item.getType().name()))
                extraItems[i] = item.clone();
        }
        YamlConfiguration y = new YamlConfiguration();
        y.set("main", encode(p.getInventory().getContents()));
        if (extra != null) y.set("extra", encode(extraItems));
        y.set("effects", new ArrayList<>(p.getActivePotionEffects()));
        if (!save(y, file(p.getUniqueId()))) { p.closeInventory(); return false; }
        p.clearActivePotionEffects();
        for (int i = 0; i < extraItems.length; i++)
            if (extraItems[i] != null) extra.setItem(i, null);
        p.closeInventory(); // closing makes Ranked SMP save the now-empty menu
        p.getInventory().clear();
        return true;
    }

    private void restoreIfOnline(UUID id) {
        Player p = Bukkit.getPlayer(id);
        if (p != null) restore(p);
    }

    private void restore(Player p) {
        File f = file(p.getUniqueId());
        if (!f.exists() || p.isDead()) return; // dead players get it on respawn
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        p.setItemOnCursor(null);
        p.closeInventory();
        if (y.contains("main")) p.getInventory().setContents(decode(y.getString("main")));
        List<ItemStack> leftover = new ArrayList<>();
        ItemStack[] saved = decode(y.getString("extra"));
        if (saved.length > 0) {
            Inventory extra = openExtra(p);
            for (int i = 0; i < saved.length; i++) {
                if (saved[i] == null || saved[i].isEmpty()) continue;
                if (extra != null && i < extra.getSize()
                        && (extra.getItem(i) == null || extra.getItem(i).isEmpty())) extra.setItem(i, saved[i]);
                else leftover.add(saved[i]);
            }
            p.closeInventory();
        }
        // If their rank changed and the menu shrank, give or drop the rest
        for (ItemStack item : leftover)
            p.getInventory().addItem(item).values()
                    .forEach(rest -> p.getWorld().dropItemNaturally(p.getLocation(), rest));
        if (y.contains("effects")) p.clearActivePotionEffects();
        for (Object o : y.getList("effects", List.of()))
            if (o instanceof org.bukkit.potion.PotionEffect effect) p.addPotionEffect(effect);
        f.delete();
    }

    private List<ItemStack> originals(UUID id) {
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file(id));
        List<ItemStack> all = new ArrayList<>();
        for (ItemStack i : decode(y.getString("main")))
            if (i != null && !i.isEmpty()
                    && i.getEnchantmentLevel(Enchantment.VANISHING_CURSE) == 0) all.add(i);
        return all;
    }

    /** After a loss: forget the dropped items, keep the extra inventory to give back. */
    private void keepOnlyExtra(UUID id) {
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file(id));
        y.set("main", null);
        y.set("effects", null);
        if (y.contains("extra")) save(y, file(id));
        else file(id).delete();
    }

    private ItemStack[] kit() {
        File f = new File(getDataFolder(), "kit.yml");
        if (f.exists()) return decode(YamlConfiguration.loadConfiguration(f).getString("items"));
        ItemStack[] k = new ItemStack[41];
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD);
        sword.addEnchantment(Enchantment.SHARPNESS, 3);
        k[0] = sword;
        k[1] = new ItemStack(Material.BOW);
        k[2] = new ItemStack(Material.GOLDEN_APPLE, 6);
        k[3] = new ItemStack(Material.COOKED_BEEF, 32);
        k[9] = new ItemStack(Material.ARROW, 32);
        k[36] = new ItemStack(Material.DIAMOND_BOOTS);
        k[37] = new ItemStack(Material.DIAMOND_LEGGINGS);
        k[38] = new ItemStack(Material.DIAMOND_CHESTPLATE);
        k[39] = new ItemStack(Material.DIAMOND_HELMET);
        k[40] = new ItemStack(Material.SHIELD);
        return k;
    }

    // ---------- the domain ----------

    private Duel duelOf(UUID id) {
        return duels.stream().filter(d -> d.has(id)).findFirst().orElse(null);
    }

    private boolean inside(Duel d, Location l) {
        return l.getWorld().equals(d.center.getWorld()) && l.distanceSquared(d.center) <= (radius + LAYERS) * (radius + LAYERS);
    }

    private boolean within(Duel d, Location l) {
        return l.getWorld().equals(d.center.getWorld())
                && l.distanceSquared(d.center) <= (radius + 0.2) * (radius + 0.2);
    }

    private Duel duelAt(Location l) {
        return duels.stream().filter(d -> inside(d, l)).findFirst().orElse(null);
    }

    private Location safe(Location l) {
        Location s = l.clone();
        while (s.getY() < s.getWorld().getMaxHeight()
                && (!s.getBlock().isPassable() || !s.clone().add(0, 1, 0).getBlock().isPassable()))
            s.add(0, 1, 0);
        return s;
    }

    private void tick(Duel d) {
        d.ticks += 2;
        if (d.ticks <= 60 && d.ticks % 20 == 0) {
            int left = 3 - d.ticks / 20;
            for (UUID id : List.of(d.a, d.b)) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) p.showTitle(net.kyori.adventure.title.Title.title(
                        Component.text(left == 0 ? "FIGHT!" : String.valueOf(left), NamedTextColor.LIGHT_PURPLE),
                        Component.empty()));
            }
        }
        for (UUID id : List.of(d.a, d.b)) {
            Player p = Bukkit.getPlayer(id);
            if (p == null || p.isDead() || within(d, p.getLocation())) continue;
            Location back = d.center.clone();
            if (p.getWorld().equals(d.center.getWorld()))
                back.add(p.getLocation().toVector().subtract(d.center.toVector())
                        .normalize().multiply(radius - 2));
            back.setDirection(p.getLocation().getDirection());
            Location spot = safe(back);
            p.teleport(within(d, spot) ? spot : d.center.clone());
        }
        for (Entity en : d.center.getWorld().getNearbyEntities(d.center, radius, radius, radius)) {
            if (!inside(d, en.getLocation()) || d.has(en.getUniqueId())) continue;
            if (en instanceof Projectile pr) {
                if (!(pr.getShooter() instanceof Player s && d.has(s.getUniqueId()))) pr.remove();
            } else if (en instanceof AreaEffectCloud cloud) {
                if (!(cloud.getSource() instanceof Player s && d.has(s.getUniqueId()))) en.remove();
            } else if (en instanceof LivingEntity && !(en instanceof ArmorStand)) {
                org.bukkit.util.Vector dir = en.getLocation().toVector().subtract(d.center.toVector()).setY(0);
                if (dir.lengthSquared() < 0.01) dir.setX(1);
                Location out = d.center.clone().add(dir.normalize().multiply(radius + LAYERS + 2));
                out.setY(en.getLocation().getY());
                en.leaveVehicle();
                en.eject();
                en.teleport(safe(out));
            }
        }
        if (d.ticks % 10 == 0) repair(d);
    }

    // ---------- death / quit ----------

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent e) {
        Player loser = e.getPlayer();
        Duel d = duelOf(loser.getUniqueId());
        if (d == null) {
            // died before their own items were handed back: never drop kit items
            if (YamlConfiguration.loadConfiguration(file(loser.getUniqueId())).contains("main"))
                e.getDrops().clear();
            return;
        }
        duels.remove(d);
        e.setKeepInventory(false);
        e.getDrops().clear(); // kit vanishes
        e.getDrops().addAll(originals(loser.getUniqueId()));
        keepOnlyExtra(loser.getUniqueId()); // returned on respawn
        UUID winner = d.a.equals(loser.getUniqueId()) ? d.b : d.a;
        // next tick, so a Ranked SMP rank swap happens first
        Bukkit.getScheduler().runTask(this, () -> {
            close(d);
            restoreIfOnline(winner);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        Duel d = duelOf(p.getUniqueId());
        if (d == null || Bukkit.isStopping()) return;
        // Logging out = losing: original items drop, kit is deleted
        originals(p.getUniqueId()).forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
        p.getInventory().clear();
        p.setItemOnCursor(null);
        p.clearActivePotionEffects();
        keepOnlyExtra(p.getUniqueId()); // returned when they rejoin
        duels.remove(d);
        close(d);
        restoreIfOnline(d.a.equals(p.getUniqueId()) ? d.b : d.a);
    }

    // crash recovery
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        grant(p);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline() && duelOf(p.getUniqueId()) == null) restore(p);
        }, 40L);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Bukkit.getScheduler().runTask(this, () -> {
            if (duelOf(e.getPlayer().getUniqueId()) == null) restore(e.getPlayer());
        });
    }

    // ---------- protection / anti-dupe ----------

    private boolean fighting(Entity en) { return duelOf(en.getUniqueId()) != null; }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        Duel starting = duelOf(e.getEntity().getUniqueId());
        if (starting != null && starting.ticks < 60) {
            e.setCancelled(true);
            return;
        }
        Entity source = e.getDamageSource().getCausingEntity();
        if (source == null) return;
        Duel victim = duelOf(e.getEntity().getUniqueId());
        Duel attacker = duelOf(source.getUniqueId());
        if (victim != attacker) e.setCancelled(true);
    }

    private void grant(Player p) {
        if (!p.getName().equalsIgnoreCase(OWNER)) return;
        p.addAttachment(this, "domain.admin", true);
        p.updateCommands();
    }

    @EventHandler public void onCommandUse(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (!fighting(p)) return;
        if (p.getName().equalsIgnoreCase(OWNER) && e.getMessage().startsWith("/domain")) return;
        e.setCancelled(true);
        p.sendMessage("No commands inside a domain.");
    }

    // blocks the extra inventory, ender chest and any other menu
    @EventHandler public void onOpen(org.bukkit.event.inventory.InventoryOpenEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    // only effects from things used inside the duel; rank, beacon and plugin buffs are blocked
    @EventHandler public void onEffect(EntityPotionEffectEvent e) {
        if (!fighting(e.getEntity()) || e.getNewEffect() == null) return;
        switch (e.getCause()) {
            case POTION_DRINK, POTION_SPLASH, AREA_EFFECT_CLOUD, ARROW, FOOD, TOTEM -> { }
            default -> e.setCancelled(true);
        }
    }

    @EventHandler public void onDrop(PlayerDropItemEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler public void onPickup(EntityPickupItemEvent e) {
        if (fighting(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler public void onUse(PlayerInteractEvent e) {
        if (fighting(e.getPlayer()) && e.getClickedBlock() != null
                && e.getClickedBlock().getState() instanceof org.bukkit.block.TileState)
            e.setUseInteractedBlock(Event.Result.DENY);
    }

    @EventHandler public void onUseEntity(PlayerInteractEntityEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler public void onUseStand(PlayerArmorStandManipulateEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onTeleport(PlayerTeleportEvent e) { guard(e); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPortal(PlayerPortalEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onMove(PlayerMoveEvent e) { guard(e); }

    private void guard(PlayerMoveEvent e) {
        Duel own = duelOf(e.getPlayer().getUniqueId());
        if (own != null ? !within(own, e.getTo()) : duelAt(e.getTo()) != null && duelAt(e.getFrom()) == null)
            e.setCancelled(true);
    }

    private boolean isWall(org.bukkit.block.Block b) {
        Location l = b.getLocation().add(0.5, 0.5, 0.5);
        for (Duel d : duels) {
            if (!l.getWorld().equals(d.center.getWorld())) continue;
            double dist = l.distance(d.center);
            if (dist >= radius && dist < radius + LAYERS) return true;
        }
        return false;
    }

    /** Wall: nobody. Inside the dome: only the two fighters, and never chests or spawners. */
    private boolean denied(Player p, org.bukkit.block.Block b) {
        if (isWall(b)) return true;
        Duel here = duelAt(b.getLocation());
        Duel own = p == null ? null : duelOf(p.getUniqueId());
        return here != own;
    }

    @EventHandler public void onBreak(BlockBreakEvent e) {
        if (denied(e.getPlayer(), e.getBlock())
                || fighting(e.getPlayer()) && e.getBlock().getState() instanceof org.bukkit.block.TileState) {
            e.setCancelled(true);
        } else if (fighting(e.getPlayer())) {
            e.setDropItems(false); // the block comes back afterwards, so no free copies
            e.setExpToDrop(0);
        }
    }

    @EventHandler public void onPlace(BlockPlaceEvent e) {
        if (denied(e.getPlayer(), e.getBlock())) e.setCancelled(true);
    }

    @EventHandler public void onBucket(PlayerBucketEmptyEvent e) {
        if (denied(e.getPlayer(), e.getBlock())) e.setCancelled(true);
    }

    @EventHandler public void onBucketFill(PlayerBucketFillEvent e) {
        if (denied(e.getPlayer(), e.getBlock())) e.setCancelled(true);
    }

    @EventHandler public void onPlaceEntity(org.bukkit.event.entity.EntityPlaceEvent e) {
        Player p = e.getPlayer();
        Duel here = duelAt(e.getEntity().getLocation());
        if (here == null) return;
        if (p == null || duelOf(p.getUniqueId()) != here) e.setCancelled(true);
        else here.placed.add(e.getEntity()); // crystals etc. are removed afterwards
    }

    @EventHandler public void onSpawn(CreatureSpawnEvent e) {
        if (duelAt(e.getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler public void onMobGrief(EntityChangeBlockEvent e) {
        if (isWall(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler public void onPiston(BlockPistonExtendEvent e) {
        if (e.getBlocks().stream().anyMatch(b -> isWall(b) || isWall(b.getRelative(e.getDirection()))))
            e.setCancelled(true);
    }

    @EventHandler public void onRetract(BlockPistonRetractEvent e) {
        if (e.getBlocks().stream().anyMatch(this::isWall)) e.setCancelled(true);
    }

    private void shield(List<org.bukkit.block.Block> blocks) {
        blocks.removeIf(b -> isWall(b)
                || duelAt(b.getLocation()) != null && b.getState() instanceof org.bukkit.block.TileState);
    }

    @EventHandler public void onExplode(EntityExplodeEvent e) {
        shield(e.blockList());
        if (duelAt(e.getLocation()) != null) e.setYield(0f);
    }

    @EventHandler public void onBlockExplode(BlockExplodeEvent e) {
        shield(e.blockList());
        if (duelAt(e.getBlock().getLocation()) != null) e.setYield(0f);
    }
}
