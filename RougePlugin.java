package me.rougeplugin;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import io.netty.channel.*;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Vector;

public final class RougePlugin extends JavaPlugin implements Listener, TabExecutor {
    private static final String VERSION = "1.4";
    private static final String THANKS = "Thank You for playing the Rouge SMP";
    private static final String USAGE =
        "/smp <skin|nick|player> <random|reset|name> [player|all]  |  /fireball <1-124> [player]  |  /smp info";

    private record Skin(String value, String signature) {}
    private record Account(String name, Skin skin) {}
    private record Original(String name, Set<ProfileProperty> props) {}
    private static final class Disguise { String nick; Skin skin; }

    private final Set<String> died = Collections.synchronizedSet(new HashSet<>());
    private final Map<UUID, Original> originals = new HashMap<>();
    private final Map<UUID, Disguise> disguises = new HashMap<>();
    // One lookup at a time keeps us under Mojang's rate limit
    private final ExecutorService lookups = Executors.newSingleThreadExecutor();
    private final AtomicInteger rewrites = new AtomicInteger();
    private volatile boolean hardcoreForEveryone = true;
    private volatile boolean hookInstalled = false;
    private NamespacedKey levelKey;

    // ------------------------------------------------------------ enable

    @Override
    public void onEnable() {
        saveDefaultConfig();
        hardcoreForEveryone = getConfig().getBoolean("hardcore-hearts-for-everyone", true);
        levelKey = new NamespacedKey(this, "fireball_level");
        died.addAll(getConfig().getStringList("died"));
        loadData();

        for (String old : List.of("HardHearts", "Rouge_SMP_plugin")) {
            if (getServer().getPluginManager().getPlugin(old) != null) {
                getLogger().severe("The OLD plugin '" + old + "' is still installed. Delete its jar from the "
                    + "plugins folder and restart, or it will clash with rougeplugin.");
            }
        }

        getServer().getPluginManager().registerEvents(this, this);
        for (String name : List.of("smp", "fireball")) {
            PluginCommand cmd = getCommand(name);
            if (cmd == null) {
                getLogger().severe("Command /" + name + " is missing from plugin.yml");
                continue;
            }
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        try {
            hookConnections();
            hookInstalled = true;
            getLogger().info("Hardcore hearts hook installed.");
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Hardcore hearts hook FAILED (the rest of the plugin still works)", t);
        }
        getLogger().info("rougeplugin v" + VERSION + " enabled.");
    }

    @Override
    public void onDisable() {
        lookups.shutdownNow();
    }

    // ------------------------------------------------------------ death

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getPlayer();
        String message = event.getDeathMessage();
        Location loc = player.getLocation();
        int viewDistance = viewDistanceOf(player);
        boolean ban = getConfig().getBoolean("ban-on-death", true);

        died.add(realName(player));
        getConfig().set("died", new ArrayList<>(died));
        saveConfig();

        getServer().getScheduler().runTask(this, () -> {
            if (!ban) {
                int n = playDeathSound(player, loc, viewDistance);
                playWither(player);
                getLogger().info("Wither sound played for " + n + " other player(s) near " + player.getName());
                return;
            }
            try {
                player.spigot().respawn();
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "Respawn failed", t);
            }
            try {
                restoreOriginalProfile(player); // so the ban uses the real name
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "Could not restore profile", t);
            }
            try {
                player.ban(THANKS, (Date) null, "rougeplugin", false);
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "player.ban failed, using the ban command", t);
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "ban " + realName(player) + " " + THANKS);
            }
            int n = playDeathSound(player, loc, viewDistance);
            getLogger().info("Wither sound played for " + n + " other player(s) near " + player.getName());
            player.kickPlayer((message != null ? message : "You died") + "\n\n" + THANKS);
        });
    }

    private int viewDistanceOf(Player p) {
        try {
            return p.getSendViewDistance();
        } catch (Throwable t) {
            return Bukkit.getViewDistance();
        }
    }

    // Everyone inside the chunks the dying player had loaded hears it
    private int playDeathSound(Player dead, Location loc, int viewDistance) {
        World world = loc.getWorld();
        int cx = loc.getBlockX() >> 4;
        int cz = loc.getBlockZ() >> 4;
        int heard = 0;
        for (Player other : world.getPlayers()) {
            if (other.equals(dead)) continue;
            int ox = other.getLocation().getBlockX() >> 4;
            int oz = other.getLocation().getBlockZ() >> 4;
            if (Math.abs(ox - cx) <= viewDistance && Math.abs(oz - cz) <= viewDistance) {
                playWither(other);
                heard++;
            }
        }
        return heard;
    }

    private void playWither(Player p) {
        try {
            p.playSound(p, Sound.ENTITY_WITHER_SPAWN, SoundCategory.MASTER, 1f, 1f);
        } catch (Throwable t) {
            p.playSound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 1f, 1f);
        }
    }

    // ------------------------------------------------------------ join/quit

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        originals.put(p.getUniqueId(),
            new Original(p.getName(), new HashSet<>(p.getPlayerProfile().getProperties())));
        if (disguises.containsKey(p.getUniqueId())) {
            getServer().getScheduler().runTaskLater(this, () -> {
                if (p.isOnline()) apply(p);
            }, 10L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        originals.remove(event.getPlayer().getUniqueId());
    }

    private String realName(Player p) {
        Original o = originals.get(p.getUniqueId());
        return o != null ? o.name() : p.getName();
    }

    // ------------------------------------------------------ skins and nicks

    private void apply(Player p) {
        try {
            applyUnsafe(p);
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Could not change the profile of " + p.getName(), t);
        }
    }

    private void applyUnsafe(Player p) {
        Original o = originals.get(p.getUniqueId());
        if (o == null) return;
        Disguise d = disguises.get(p.getUniqueId());
        String nick = d == null ? null : d.nick;
        Skin skin = d == null ? null : d.skin;

        PlayerProfile profile = Bukkit.createProfile(p.getUniqueId(), nick != null ? nick : o.name());
        Set<ProfileProperty> props = new HashSet<>();
        for (ProfileProperty prop : o.props()) {
            if (skin != null && prop.getName().equals("textures")) continue;
            props.add(prop);
        }
        if (skin != null) {
            props.add(skin.signature() == null
                ? new ProfileProperty("textures", skin.value())
                : new ProfileProperty("textures", skin.value(), skin.signature()));
        }
        profile.setProperties(props);
        p.setPlayerProfile(profile);

        p.setDisplayName(nick);
        p.setPlayerListName(nick);
    }

    private void restoreOriginalProfile(Player p) {
        Original o = originals.get(p.getUniqueId());
        if (o == null || !disguises.containsKey(p.getUniqueId())) return;
        PlayerProfile profile = Bukkit.createProfile(p.getUniqueId(), o.name());
        profile.setProperties(o.props());
        p.setPlayerProfile(profile);
    }

    private Skin originalSkin(UUID id) {
        Original o = originals.get(id);
        if (o == null) return null;
        for (ProfileProperty prop : o.props()) {
            if (prop.getName().equals("textures")) return new Skin(prop.getValue(), prop.getSignature());
        }
        return null;
    }

    // requested == null means "pick a random Minecraft account"
    private void change(CommandSender who, Player p, boolean doSkin, boolean doNick, String requested) {
        Set<String> used = usedNames();
        lookups.submit(() -> {
            Account account = null;
            try {
                account = requested == null ? randomAccount(used) : lookupAccount(requested);
            } catch (Throwable t) {
                getLogger().log(Level.WARNING, "Account lookup failed", t);
            }
            Account found = account;
            getServer().getScheduler().runTask(this, () -> finishChange(who, p, doSkin, doNick, requested, found));
        });
    }

    private void finishChange(CommandSender who, Player p, boolean doSkin, boolean doNick,
                              String requested, Account found) {
        if (!p.isOnline()) return;
        Disguise d = disguises.computeIfAbsent(p.getUniqueId(), k -> new Disguise());
        if (found != null) {
            if (doSkin) d.skin = found.skin();
            if (doNick) {
                if (!nickTaken(found.name(), p)) d.nick = found.name();
                else if (requested == null) d.nick = fallbackNick();
                else msg(who, found.name() + " is already taken by another player.");
            }
        } else if (requested != null) {
            msg(who, "No Minecraft account called " + requested + " (or Mojang can't be reached).");
        } else {
            msg(who, "Couldn't reach Mojang for " + p.getName() + ", used a fallback.");
            if (doSkin) {
                Skin donor = donorSkin(p);
                if (donor != null) d.skin = donor;
            }
            if (doNick) d.nick = fallbackNick();
        }
        if (d.skin == null && d.nick == null) disguises.remove(p.getUniqueId());
        saveData();
        apply(p);
    }

    private void setNick(CommandSender who, Player p, String nick) {
        if (nickTaken(nick, p)) {
            msg(who, nick + " is already taken by another player.");
            return;
        }
        disguises.computeIfAbsent(p.getUniqueId(), k -> new Disguise()).nick = nick;
        saveData();
        apply(p);
    }

    private void reset(Player p, boolean skin, boolean nick) {
        Disguise d = disguises.get(p.getUniqueId());
        if (d == null) return;
        if (skin) d.skin = null;
        if (nick) d.nick = null;
        if (d.skin == null && d.nick == null) disguises.remove(p.getUniqueId());
        saveData();
        apply(p);
    }

    private boolean nickTaken(String nick, Player except) {
        for (Player o : Bukkit.getOnlinePlayers()) {
            if (o.equals(except)) continue;
            if (o.getName().equalsIgnoreCase(nick) || realName(o).equalsIgnoreCase(nick)) return true;
        }
        for (Map.Entry<UUID, Disguise> e : disguises.entrySet()) {
            if (e.getKey().equals(except.getUniqueId())) continue;
            if (e.getValue().nick != null && e.getValue().nick.equalsIgnoreCase(nick)) return true;
        }
        return false;
    }

    // Looks up a real Minecraft account by name (blocking, run off the main thread)
    private Account lookupAccount(String name) {
        try {
            PlayerProfile profile = Bukkit.createProfile(name);
            if (!profile.complete(true) || profile.getName() == null) return null;
            for (ProfileProperty prop : profile.getProperties()) {
                if (prop.getName().equals("textures")) {
                    return new Account(profile.getName(), new Skin(prop.getValue(), prop.getSignature()));
                }
            }
        } catch (Throwable t) {
            getLogger().warning("Mojang lookup failed for " + name + ": " + t);
        }
        return null;
    }

    // Mojang has no "list of accounts", so we try random short names, which are almost all taken
    private Account randomAccount(Set<String> usedNames) {
        String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 15; attempt++) {
            StringBuilder guess = new StringBuilder();
            int length = random.nextBoolean() ? 3 : 4;
            for (int i = 0; i < length; i++) guess.append(chars.charAt(random.nextInt(chars.length())));
            Account account = lookupAccount(guess.toString());
            if (account != null && !usedNames.contains(account.name().toLowerCase())) return account;
        }
        return null;
    }

    private Skin donorSkin(Player except) {
        List<Skin> skins = new ArrayList<>();
        for (Player o : Bukkit.getOnlinePlayers()) {
            Skin skin = o.equals(except) ? null : originalSkin(o.getUniqueId());
            if (skin != null) skins.add(skin);
        }
        return skins.isEmpty() ? null : skins.get(ThreadLocalRandom.current().nextInt(skins.size()));
    }

    private Set<String> usedNames() {
        Set<String> used = new HashSet<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            used.add(p.getName().toLowerCase());
            used.add(realName(p).toLowerCase());
        }
        for (Disguise d : disguises.values()) {
            if (d.nick != null) used.add(d.nick.toLowerCase());
        }
        return used;
    }

    private String fallbackNick() {
        return "Player" + ThreadLocalRandom.current().nextInt(1000, 10000);
    }

    // ------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            if (command.getName().equalsIgnoreCase("fireball")) {
                String[] shifted = new String[args.length + 1];
                shifted[0] = "fireball";
                System.arraycopy(args, 0, shifted, 1, args.length);
                args = shifted;
            }
            return run(sender, args);
        } catch (Throwable t) {
            msg(sender, "Something went wrong: " + t);
            getLogger().log(Level.SEVERE, "Command failed", t);
            return true;
        }
    }

    private boolean run(CommandSender sender, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("info")) {
            msg(sender, "rougeplugin v" + VERSION + " is running.");
            msg(sender, "Hardcore hearts hook: " + (hookInstalled ? "installed" : "NOT installed")
                + " (" + (hardcoreForEveryone ? "everyone" : "dead players only") + ")");
            msg(sender, "Players given hardcore hearts since start: " + rewrites.get());
            msg(sender, "Usage: " + USAGE);
            return true;
        }
        String sub = args[0].toLowerCase();
        if (sub.equals("fireball")) return fireballCommand(sender, args);

        if (sub.equals("testsound")) {
            if (!(sender instanceof Player p)) {
                msg(sender, "Run this in game.");
                return true;
            }
            int n = playDeathSound(p, p.getLocation(), viewDistanceOf(p));
            playWither(p);
            msg(sender, "Played the wither sound for you and " + n + " other player(s) in range.");
            return true;
        }

        boolean skin = sub.equals("skin") || sub.equals("player");
        boolean nick = sub.equals("nick") || sub.equals("player");
        if ((!skin && !nick) || args.length < 2) {
            msg(sender, "Usage: " + USAGE);
            return true;
        }
        if (!sender.hasPermission("hardhearts.smp")) {
            msg(sender, "You don't have permission.");
            return true;
        }
        String action = args[1];
        List<Player> targets = resolveTargets(sender, args.length > 2 ? args[2] : null);
        if (targets == null) return true;

        if (action.equalsIgnoreCase("reset")) {
            for (Player t : targets) reset(t, skin, nick);
            msg(sender, "Reset " + sub + " for " + targets.size() + " player(s).");
        } else if (action.equalsIgnoreCase("random")) {
            for (Player t : targets) change(sender, t, skin, nick, null);
            msg(sender, "Randomizing " + sub + " for " + targets.size() + " player(s)...");
        } else {
            if (!action.matches("\\w{1,16}")) {
                msg(sender, "That isn't a valid Minecraft name.");
                return true;
            }
            if (nick && targets.size() > 1) {
                msg(sender, "You can't give several players the same nick. Use random instead.");
                return true;
            }
            for (Player t : targets) {
                if (skin) change(sender, t, true, nick, action);
                else setNick(sender, t, action);
            }
            msg(sender, "Changing " + sub + " to " + action + "...");
        }
        return true;
    }

    private List<Player> resolveTargets(CommandSender sender, String arg) {
        if (arg == null) {
            if (sender instanceof Player p) return List.of(p);
            msg(sender, "Name a player or use 'all'.");
            return null;
        }
        if (arg.equalsIgnoreCase("all") || arg.equalsIgnoreCase("everyone") || arg.equals("*")) {
            return new ArrayList<>(Bukkit.getOnlinePlayers());
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getName().equalsIgnoreCase(arg) || realName(p).equalsIgnoreCase(arg)) return List.of(p);
        }
        msg(sender, "Player not online: " + arg);
        return null;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String[] a = args;
        if (command.getName().equalsIgnoreCase("fireball")) {
            a = new String[args.length + 1];
            a[0] = "fireball";
            System.arraycopy(args, 0, a, 1, args.length);
        }
        List<String> options = new ArrayList<>();
        String sub = a.length > 0 ? a[0].toLowerCase() : "";
        if (a.length == 1) {
            options.addAll(List.of("skin", "nick", "player", "fireball", "info", "testsound"));
        } else if (a.length == 2) {
            if (sub.equals("fireball")) options.addAll(List.of("1", "5", "10", "50", "124"));
            else options.addAll(List.of("random", "reset"));
        } else if (a.length == 3) {
            options.add("all");
            for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
        }
        String prefix = a[a.length - 1].toLowerCase();
        return options.stream().filter(o -> o.toLowerCase().startsWith(prefix)).toList();
    }

    private void msg(CommandSender who, String text) {
        who.sendMessage(text);
    }

    // ------------------------------------------------------- fireball rod

    private boolean fireballCommand(CommandSender sender, String[] args) {
        if (!sender.hasPermission("hardhearts.fireball")) {
            msg(sender, "You don't have permission.");
            return true;
        }
        int max = getConfig().getInt("fireball-max-level", 124);
        int level;
        try {
            level = Integer.parseInt(args.length > 1 ? args[1] : "");
        } catch (NumberFormatException e) {
            msg(sender, "Usage: /fireball <1-" + max + "> [player]");
            return true;
        }
        if (level < 1 || level > max) {
            msg(sender, "Level must be between 1 and " + max + ".");
            return true;
        }
        List<Player> targets = resolveTargets(sender, args.length > 2 ? args[2] : null);
        if (targets == null) return true;
        for (Player t : targets) {
            Map<Integer, ItemStack> leftover = t.getInventory().addItem(createRod(level));
            for (ItemStack extra : leftover.values()) t.getWorld().dropItemNaturally(t.getLocation(), extra);
        }
        msg(sender, "Gave a level " + level + " fireball rod to " + targets.size() + " player(s).");
        return true;
    }

    private ItemStack createRod(int level) {
        ItemStack rod = new ItemStack(Material.FISHING_ROD);
        ItemMeta meta = rod.getItemMeta();
        meta.setDisplayName("\u00a76Fireball Rod");
        meta.setLore(List.of("\u00a7cLevel " + level, "\u00a77Right-click to launch.", "\u00a77Breaks after one use."));
        try {
            if (meta instanceof Damageable damageable) {
                damageable.setMaxDamage(4);
                damageable.setDamage(0);
            }
            meta.setEnchantmentGlintOverride(true);
        } catch (Throwable t) {
            getLogger().warning("Could not set rod durability/glow: " + t);
        }
        meta.getPersistentDataContainer().set(levelKey, PersistentDataType.INTEGER, level);
        rod.setItemMeta(meta);
        return rod;
    }

    private Integer fireballLevel(ItemStack item) {
        if (item == null || item.getType() != Material.FISHING_ROD || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(levelKey, PersistentDataType.INTEGER);
    }

    @EventHandler
    public void onRodUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Integer level = fireballLevel(event.getItem());
        EquipmentSlot hand = event.getHand();
        if (level == null || hand == null) return;
        event.setCancelled(true); // stops the normal fishing cast

        Player player = event.getPlayer();
        Vector direction = player.getEyeLocation().getDirection();
        try {
            Fireball fireball = player.launchProjectile(Fireball.class, direction);
            fireball.setDirection(direction);
            fireball.setYield((float) level);
            fireball.setIsIncendiary(true);
        } catch (Throwable t) {
            getLogger().log(Level.SEVERE, "Could not launch the fireball", t);
            msg(player, "The fireball failed to launch, see the console.");
            return; // keep the rod
        }
        player.getInventory().setItem(hand, null); // the rod breaks
        try {
            World world = player.getWorld();
            world.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, SoundCategory.PLAYERS, 1f, 1f);
            world.playSound(player.getLocation(), Sound.ENTITY_GHAST_SHOOT, SoundCategory.PLAYERS, 1f, 1f);
        } catch (Throwable ignored) {
            // sounds are optional
        }
    }

    // ---------------------------------------------------------------- data

    private void loadData() {
        File file = new File(getDataFolder(), "data.yml");
        if (!file.exists()) return;
        ConfigurationSection players = YamlConfiguration.loadConfiguration(file).getConfigurationSection("players");
        if (players == null) return;
        for (String key : players.getKeys(false)) {
            try {
                Disguise d = new Disguise();
                d.nick = players.getString(key + ".nick");
                String value = players.getString(key + ".skin-value");
                if (value != null) d.skin = new Skin(value, players.getString(key + ".skin-signature"));
                disguises.put(UUID.fromString(key), d);
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void saveData() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<UUID, Disguise> e : disguises.entrySet()) {
            String base = "players." + e.getKey();
            Disguise d = e.getValue();
            if (d.nick != null) yaml.set(base + ".nick", d.nick);
            if (d.skin != null) {
                yaml.set(base + ".skin-value", d.skin.value());
                yaml.set(base + ".skin-signature", d.skin.signature());
            }
        }
        try {
            getDataFolder().mkdirs();
            yaml.save(new File(getDataFolder(), "data.yml"));
        } catch (IOException e) {
            getLogger().warning("Could not save data.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------- hardcore hearts hook

    // Tells the client the world is hardcore when it logs in
    private void hookConnections() throws ReflectiveOperationException {
        Class<?> holder = Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder");
        Class<?> type = Class.forName("io.papermc.paper.network.ChannelInitializeListener");
        Object listener = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> switch (method.getName()) {
                case "afterInitChannel" -> {
                    ((Channel) args[0]).pipeline().addBefore("packet_handler", "rougeplugin", new Handler());
                    yield null;
                }
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "rougeplugin";
                default -> null;
            });
        holder.getMethod("addListener", Key.class, type).invoke(null, Key.key("rougeplugin", "hook"), listener);
    }

    private final class Handler extends ChannelDuplexHandler {
        private String name;

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg.getClass().getSimpleName().equals("ServerboundHelloPacket")) {
                name = (String) msg.getClass().getMethod("name").invoke(msg);
            }
            super.channelRead(ctx, msg);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg.getClass().getSimpleName().equals("ClientboundLoginPacket")
                    && (hardcoreForEveryone || (name != null && died.contains(name)))) {
                try {
                    msg = makeHardcore(msg);
                    rewrites.incrementAndGet();
                } catch (Throwable t) {
                    getLogger().log(Level.WARNING, "Could not set the hardcore flag", t);
                }
            }
            super.write(ctx, msg, promise);
        }
    }

    private static Object makeHardcore(Object packet) throws ReflectiveOperationException {
        RecordComponent[] parts = packet.getClass().getRecordComponents();
        Class<?>[] types = new Class<?>[parts.length];
        Object[] values = new Object[parts.length];
        for (int i = 0; i < parts.length; i++) {
            types[i] = parts[i].getType();
            Method accessor = parts[i].getAccessor();
            accessor.setAccessible(true);
            values[i] = parts[i].getName().equals("hardcore") ? Boolean.TRUE : accessor.invoke(packet);
        }
        Constructor<?> constructor = packet.getClass().getDeclaredConstructor(types);
        constructor.setAccessible(true);
        return constructor.newInstance(values);
    }
}
