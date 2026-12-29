package me.smp;

import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class SurvivalCore extends JavaPlugin implements Listener {
    private File file;
    private YamlConfiguration data;
    private final Map<UUID, UUID> tpa = new HashMap<>();
    private final Map<UUID, Long> rtpCooldown = new HashMap<>();

    /** A menu: remembers what each slot does. */
    private static class Menu implements InventoryHolder {
        final Map<Integer, Runnable> actions = new HashMap<>();
        Inventory inv;
        Menu(String title) { inv = Bukkit.createInventory(this, 54, Component.text(title)); }
        public Inventory getInventory() { return inv; }
        void add(ItemStack icon, String info, Runnable action) {
            int slot = inv.firstEmpty();
            if (slot < 0) return;
            ItemStack copy = icon.clone();
            ItemMeta meta = copy.getItemMeta();
            List<Component> lore = meta.hasLore() ? new ArrayList<>(meta.lore()) : new ArrayList<>();
            lore.add(Component.text(info));
            meta.lore(lore);
            copy.setItemMeta(meta);
            inv.setItem(slot, copy);
            actions.put(slot, action);
        }
    }

    @Override public void onEnable() {
        saveDefaultConfig();
        file = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(file);
        getServer().getPluginManager().registerEvents(this, this);
        // 1 shard per minute for players at the AFK spot
        getServer().getScheduler().runTaskTimer(this, () -> {
            Location afk = data.getLocation("afk");
            if (afk == null) return;
            for (Player p : Bukkit.getOnlinePlayers())
                if (p.getWorld().equals(afk.getWorld()) && p.getLocation().distance(afk) < 10) add(p.getUniqueId(), "shards", 1);
            save();
        }, 1200L, 1200L);
    }

    @Override public void onDisable() { save(); }

    private void save() {
        try { data.save(file); } catch (IOException e) { getLogger().severe("Could not save: " + e.getMessage()); }
    }

    private long get(UUID id, String key) {
        return data.getLong("players." + id + "." + key, key.equals("money") ? getConfig().getLong("start-money") : 0);
    }
    private void add(UUID id, String key, long amount) { data.set("players." + id + "." + key, get(id, key) + amount); }
    private boolean take(Player p, String key, long amount) {
        if (amount < 0 || get(p.getUniqueId(), key) < amount) { p.sendMessage("Not enough " + key + "."); return false; }
        add(p.getUniqueId(), key, -amount);
        return true;
    }
    private void give(Player p, ItemStack item) {
        p.getInventory().addItem(item.clone()).values().forEach(left -> p.getWorld().dropItem(p.getLocation(), left));
    }
    private int count(Player p, Material m) {
        ItemStack plain = new ItemStack(m);
        int n = 0;
        for (ItemStack i : p.getInventory().getStorageContents()) if (i != null && i.isSimilar(plain)) n += i.getAmount();
        return n;
    }
    private static long number(String s) {
        s = s.toLowerCase();
        long mult = s.endsWith("k") ? 1_000 : s.endsWith("m") ? 1_000_000 : 1;
        if (mult > 1) s = s.substring(0, s.length() - 1);
        long n = Long.parseLong(s);
        if (n <= 0 || n > 1_000_000_000_000L / mult) throw new NumberFormatException();
        return n * mult;
    }
    private static String name(String uuid) {
        String n = Bukkit.getOfflinePlayer(UUID.fromString(uuid)).getName();
        return n == null ? "Unknown" : n;
    }
    private Set<String> keys(String path) {
        ConfigurationSection s = data.getConfigurationSection(path);
        return s == null ? Set.of() : s.getKeys(false);
    }

    @Override public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (!(sender instanceof Player p)) return true;
        UUID id = p.getUniqueId();
        try {
            switch (cmd.getName()) {
                case "bal" -> p.sendMessage("Balance: $" + get(id, "money"));
                case "shards" -> p.sendMessage("Shards: " + get(id, "shards"));
                case "pay" -> {
                    Player t = Bukkit.getPlayerExact(a[0]);
                    long n = number(a[1]);
                    if (t != null && t != p && take(p, "money", n)) {
                        add(t.getUniqueId(), "money", n);
                        t.sendMessage(p.getName() + " paid you $" + n);
                        p.sendMessage("Paid $" + n);
                    }
                }
                case "baltop" -> keys("players").stream()
                        .sorted(Comparator.comparingLong((String u) -> get(UUID.fromString(u), "money")).reversed())
                        .limit(10).forEach(u -> p.sendMessage(name(u) + ": $" + get(UUID.fromString(u), "money")));
                case "shop" -> shop(p, "shop", "money");
                case "shardshop" -> shop(p, "shardshop", "shards");
                case "worth" -> {
                    Material m = p.getInventory().getItemInMainHand().getType();
                    p.sendMessage(m + " sells for $" + getConfig().getLong("worth." + m.name()));
                }
                case "sell" -> {
                    boolean all = a.length > 0 && a[0].equalsIgnoreCase("all");
                    Material held = p.getInventory().getItemInMainHand().getType();
                    long total = 0;
                    for (String key : getConfig().getConfigurationSection("worth").getKeys(false)) {
                        Material m = Material.valueOf(key);
                        if (!all && m != held) continue;
                        int n = count(p, m);
                        if (n == 0) continue;
                        p.getInventory().removeItem(new ItemStack(m, n));
                        total += n * getConfig().getLong("worth." + key);
                    }
                    add(id, "money", total);
                    p.sendMessage("Sold for $" + total);
                }
                case "ah" -> {
                    if (a.length == 2 && a[0].equalsIgnoreCase("sell")) {
                        long price = number(a[1]);
                        ItemStack item = p.getInventory().getItemInMainHand().clone();
                        if (item.getType().isAir()) p.sendMessage("Hold an item.");
                        else if (keys("ah").stream().filter(k -> id.toString().equals(data.getString("ah." + k + ".seller"))).count() >= 5)
                            p.sendMessage("Max 5 listings.");
                        else {
                            String key = "ah." + UUID.randomUUID();
                            data.set(key + ".seller", id.toString());
                            data.set(key + ".price", price);
                            data.set(key + ".item", item);
                            p.getInventory().setItemInMainHand(null);
                            p.sendMessage("Listed for $" + price);
                        }
                    } else auctions(p);
                }
                case "order" -> {
                    Material m = Material.matchMaterial(a[0]);
                    long n = number(a[1]), each = number(a[2]);
                    if (m == null || !m.isItem() || m.isAir() || n > 100_000 || each > 1_000_000_000L) p.sendMessage("Invalid order.");
                    else if (take(p, "money", n * each)) {
                        String key = "orders." + UUID.randomUUID();
                        data.set(key + ".owner", id.toString());
                        data.set(key + ".item", m.name());
                        data.set(key + ".left", n);
                        data.set(key + ".price", each);
                        p.sendMessage("Order placed.");
                    }
                }
                case "orders" -> orders(p);
                case "claim" -> {
                    for (String key : List.copyOf(keys("claims." + id))) {
                        Material m = Material.valueOf(key);
                        long n = data.getLong("claims." + id + "." + key);
                        long now = Math.min(n, 576);
                        data.set("claims." + id + "." + key, n > now ? n - now : null);
                        for (long left = now; left > 0; left -= m.getMaxStackSize())
                            give(p, new ItemStack(m, (int) Math.min(left, m.getMaxStackSize())));
                    }
                }
                case "sethome" -> {
                    String home = a.length > 0 ? a[0].toLowerCase().replace('.', '_') : "home";
                    if (keys("homes." + id).size() >= 3 && !keys("homes." + id).contains(home)) p.sendMessage("Max 3 homes.");
                    else { data.set("homes." + id + "." + home, p.getLocation()); p.sendMessage("Home set."); }
                }
                case "home" -> teleport(p, data.getLocation("homes." + id + "." + (a.length > 0 ? a[0].toLowerCase() : "home")));
                case "delhome" -> data.set("homes." + id + "." + (a.length > 0 ? a[0].toLowerCase() : "home"), null);
                case "setspawn" -> data.set("spawn", p.getLocation());
                case "setafk" -> data.set("afk", p.getLocation());
                case "spawn" -> teleport(p, data.getLocation("spawn"));
                case "afk" -> teleport(p, data.getLocation("afk"));
                case "rtp" -> rtp(p);
                case "tpa" -> {
                    Player t = Bukkit.getPlayerExact(a[0]);
                    if (t != null && t != p) {
                        tpa.put(t.getUniqueId(), id);
                        t.sendMessage(p.getName() + " wants to teleport to you. /tpaccept");
                        p.sendMessage("Request sent.");
                    }
                }
                case "tpaccept" -> {
                    UUID from = tpa.remove(id);
                    Player t = from == null ? null : Bukkit.getPlayer(from);
                    if (t != null) teleport(t, p.getLocation());
                }
                case "bounty" -> {
                    Player t = Bukkit.getPlayerExact(a[0]);
                    if (t == null || t == p) return true;
                    if (a.length > 1) {
                        long n = number(a[1]);
                        if (take(p, "money", n)) add(t.getUniqueId(), "bounty", n);
                    }
                    p.sendMessage("Bounty on " + t.getName() + ": $" + get(t.getUniqueId(), "bounty"));
                }
                case "stats" -> p.sendMessage("Kills: " + get(id, "kills") + "  Deaths: " + get(id, "deaths")
                        + "  Hours: " + p.getStatistic(Statistic.PLAY_ONE_MINUTE) / 72000);
            }
            save();
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            p.sendMessage("Usage: /pay name amount, /tpa name, /bounty name [amount], /ah sell price, /order item amount price");
        }
        return true;
    }

    private void teleport(Player p, Location to) {
        if (to == null || to.getWorld() == null) p.sendMessage("Location not set.");
        else p.teleportAsync(to);
    }

    private void rtp(Player p) {
        long now = System.currentTimeMillis();
        if (now - rtpCooldown.getOrDefault(p.getUniqueId(), 0L) < 30_000) { p.sendMessage("Wait before using /rtp again."); return; }
        rtpCooldown.put(p.getUniqueId(), now);
        World w = Bukkit.getWorlds().get(0);
        int r = getConfig().getInt("rtp-radius");
        int x = ThreadLocalRandom.current().nextInt(-r, r), z = ThreadLocalRandom.current().nextInt(-r, r);
        w.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk -> {
            var ground = w.getHighestBlockAt(x, z);
            if (!ground.getType().isSolid() || ground.getType() == Material.MAGMA_BLOCK) p.sendMessage("Unsafe spot, try again in 30s.");
            else p.teleportAsync(ground.getLocation().add(0.5, 1, 0.5));
        });
    }

    private void shop(Player p, String section, String currency) {
        Menu menu = new Menu(section.equals("shop") ? "Shop" : "Shard Shop");
        for (String key : getConfig().getConfigurationSection(section).getKeys(false)) {
            ItemStack item = new ItemStack(Material.valueOf(key));
            long price = getConfig().getLong(section + "." + key);
            menu.add(item, "Buy 1: " + price + " " + currency, () -> {
                if (take(p, currency, price)) { give(p, item); save(); }
            });
        }
        p.openInventory(menu.inv);
    }

    private void auctions(Player p) {
        Menu menu = new Menu("Auction House");
        for (String k : keys("ah")) {
            String key = "ah." + k, seller = data.getString(key + ".seller");
            boolean own = seller.equals(p.getUniqueId().toString());
            long price = data.getLong(key + ".price");
            ItemStack item = data.getItemStack(key + ".item");
            menu.add(item, own ? "Click to cancel" : "$" + price + " from " + name(seller), () -> {
                if (!data.contains(key)) { p.sendMessage("Already gone."); auctions(p); return; }
                if (!own) {
                    if (!take(p, "money", price)) return;
                    add(UUID.fromString(seller), "money", price);
                }
                data.set(key, null);
                give(p, item);
                save();
                auctions(p);
            });
        }
        p.openInventory(menu.inv);
    }

    private void orders(Player p) {
        Menu menu = new Menu("Orders");
        for (String k : keys("orders")) {
            String key = "orders." + k, owner = data.getString(key + ".owner");
            Material m = Material.valueOf(data.getString(key + ".item"));
            long left = data.getLong(key + ".left"), price = data.getLong(key + ".price");
            boolean own = owner.equals(p.getUniqueId().toString());
            menu.add(new ItemStack(m), left + " wanted at $" + price + (own ? " (click to cancel)" : " (click to deliver)"), () -> {
                if (!data.contains(key)) { orders(p); return; }
                long wanted = data.getLong(key + ".left");
                if (own) {
                    add(p.getUniqueId(), "money", wanted * price);
                    data.set(key, null);
                } else {
                    int n = (int) Math.min(wanted, count(p, m));
                    if (n == 0) { p.sendMessage("You have none."); return; }
                    p.getInventory().removeItem(new ItemStack(m, n));
                    add(p.getUniqueId(), "money", n * price);
                    String claim = "claims." + owner + "." + m.name();
                    data.set(claim, data.getLong(claim) + n);
                    if (wanted == n) data.set(key, null); else data.set(key + ".left", wanted - n);
                }
                save();
                orders(p);
            });
        }
        p.openInventory(menu.inv);
    }

    @EventHandler public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        Runnable action = menu.actions.get(e.getRawSlot());
        // run next tick: menus must not be reopened inside the click event
        if (action != null && e.isLeftClick()) getServer().getScheduler().runTask(this, () -> {
            if (e.getWhoClicked().getOpenInventory().getTopInventory().getHolder() == menu) action.run();
        });
    }

    @EventHandler public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler public void onDeath(PlayerDeathEvent e) {
        Player dead = e.getEntity(), killer = dead.getKiller();
        add(dead.getUniqueId(), "deaths", 1);
        if (killer != null && killer != dead) {
            add(killer.getUniqueId(), "kills", 1);
            long bounty = get(dead.getUniqueId(), "bounty");
            if (bounty > 0) {
                add(killer.getUniqueId(), "money", bounty);
                add(dead.getUniqueId(), "bounty", -bounty);
                killer.sendMessage("Bounty claimed: $" + bounty);
            }
        }
        save();
    }
}
