package me.hardhearts;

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
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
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

public final class HardHearts extends JavaPlugin implements Listener, TabExecutor {
    private static final String THANKS = "Thank You for playing the Rouge SMP";

    private record Skin(String value, String signature) {}
    private record Account(String name, Skin skin) {}
    private record Original(String name, Set<ProfileProperty> props) {}
    private static final class Disguise { String nick; Skin skin; }

    private final Set<String> died = Collections.synchronizedSet(new HashSet<>());
    private final Map<UUID, Original> originals = new HashMap<>();
    private final Map<UUID, Disguise> disguises = new HashMap<>();
    // One lookup at a time keeps us under Mojang's rate limit
    private final ExecutorService lookups = Executors.newSingleThreadExecutor();
    private volatile boolean hardcoreForEveryone = true;
    private NamespacedKey levelKey;

    @Override
    public void onEnable() {
        getConfig().addDefault("hardcore-hearts-for-everyone", true);
        getConfig().addDefault("fireball-max-level", 124);
        getConfig().options().copyDefaults(true);
        saveConfig();
        hardcoreForEveryone = getConfig().getBoolean("hardcore-hearts-for-everyone", true);
        levelKey = new NamespacedKey(this, "fireball_level");
        died.addAll(getConfig().getStringList("died"));
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        PluginCommand cmd = getCommand("smp");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        try {
            hookConnections();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not hook connections", e);
        }
    }

    @Override
    public void onDisable() {
        lookups.shutdownNow();
    }

    // ---------------------------------------------------------------- death

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getPlayer();
        String message = event.getDeathMessage();
        Location loc = player.getLocation();
        int viewDistance = player.getSendViewDistance();

        died.add(realName(player));
        getConfig().set("died", new ArrayList<>(died));
        saveConfig();

        getServer().getScheduler().runTask(this, () -> {
            player.spigot().respawn();
            restoreOriginalProfile(player); // so the ban uses the real name
            player.ban(THANKS, (Date) null, "HardHearts", false);
            playDeathSound(player, loc, viewDistance);
            player.kickPlayer((message != null ? message : "You died") + "\n\n" + THANKS);
        });
    }

    // Everyone inside the chunks the dying player had loaded hears it
    private void playDeathSound(Player dead, Location loc, int viewDistance) {
        World world = loc.getWorld();
        int cx = loc.getBlockX() >> 4;
        int cz = loc.getBlockZ() >> 4;
        for (Player other : world.getPlayers()) {
            if (other.equals(dead)) continue;
            int ox = other.getLocation().getBlockX() >> 4;
            int oz = other.getLocation().getBlockZ() >> 4;
            if (Math.abs(ox - cx) <= viewDistance && Math.abs(oz - cz) <= viewDistance) {
                playWither(other);
            }
        }
    }

    private void playWither(Player p) {
        p.playSound(p, Sound.ENTITY_WITHER_SPAWN, SoundCategory.MASTER, 1f, 1f);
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

        Component display = nick == null ? null : Component.text(nick);
        p.displayName(display);
        p.playerListName(display);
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

    // name == null means "pick a random Minecraft account"
    private void change(CommandSender who, Player p, boolean doSkin, boolean doNick, String name) {
        Set<String> used = usedNames();
        lookups.submit(() -> {
            Account account = null;
            try {
                account = name == null ? randomAccount(used) : lookupAccount(name);
            } catch (Exception e) {
                getLogger().warning("Account lookup failed: " + e.getMessage());
            }
            Account found = account;
            getServer().getScheduler().runTask(this, () -> finishChange(who, p, doSkin, doNick, name, found));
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

    private void reset(Player p, boolean skin, boolean nick) {
        Disguise d = disguises.get(p.getUniqueId());
        if (d == null) return;
        if (skin) d.skin = null;
        if (nick) d.nick = null;
        if (d.skin == null && d.nick == null) disguises.remove(p.getUniqueId());
        saveData();
        apply(p);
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
        } catch (Exception e) {
            getLogger().warning("Mojang lookup failed for " + name + ": " + e.getMessage());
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

    // ------------------------------------------------------------- command

    private static final String USAGE =
        "/smp <skin|nick|player> <random|reset|name> [player|all]  |  /smp fireball <level> [player]";

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            msg(sender, "Usage: " + USAGE);
            return true;
        }
        String sub = args[0].toLowerCase();
        if (sub.equals("fireball")) return fireballCommand(sender, args);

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

    // ------------------------------------------------------------ fireball rod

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
            msg(sender, "Usage: /smp fireball <1-" + max + "> [player]");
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
        meta.displayName(Component.text("Fireball Rod", NamedTextColor.GOLD)
            .decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
            Component.text("Level " + level, NamedTextColor.RED).decoration(TextDecoration.ITALIC, false),
            Component.text("Right-click to launch. Breaks after one use.", NamedTextColor.GRAY)
                .decoration(TextDecoration.ITALIC, false)));
        if (meta instanceof Damageable damageable) {
            damageable.setMaxDamage(4);
            damageable.setDamage(0);
        }
        meta.setEnchantmentGlintOverride(true);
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
        player.getInventory().setItem(hand, null); // the rod breaks
        World world = player.getWorld();
        world.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, SoundCategory.PLAYERS, 1f, 1f);
        world.playSound(player.getLocation(), Sound.ENTITY_GHAST_SHOOT, SoundCategory.PLAYERS, 1f, 1f);

        Vector direction = player.getEyeLocation().getDirection();
        Fireball fireball = player.launchProjectile(Fireball.class, direction);
        fireball.setDirection(direction);
        fireball.setYield((float) level);
        fireball.setIsIncendiary(true);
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
        List<String> options = new ArrayList<>();
        String sub = args.length > 0 ? args[0].toLowerCase() : "";
        if (args.length == 1) {
            options.addAll(List.of("skin", "nick", "player", "fireball"));
        } else if (args.length == 2) {
            if (sub.equals("fireball")) options.addAll(List.of("1", "5", "10", "50", "124"));
            else options.addAll(List.of("random", "reset"));
        } else if (args.length == 3) {
            options.add("all");
            for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
        }
        String prefix = args[args.length - 1].toLowerCase();
        return options.stream().filter(o -> o.toLowerCase().startsWith(prefix)).toList();
    }

    private void msg(CommandSender who, String text) {
        who.sendMessage(Component.text(text));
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

    // Tells the client the world is hardcore when a player who has died logs in
    private void hookConnections() throws ReflectiveOperationException {
        Class<?> holder = Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder");
        Class<?> type = Class.forName("io.papermc.paper.network.ChannelInitializeListener");
        Object listener = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
            (proxy, method, args) -> switch (method.getName()) {
                case "afterInitChannel" -> {
                    ((Channel) args[0]).pipeline().addBefore("packet_handler", "hardhearts", new Handler());
                    yield null;
                }
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                case "toString" -> "HardHearts";
                default -> null;
            });
        holder.getMethod("addListener", Key.class, type).invoke(null, Key.key("hardhearts", "hook"), listener);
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
            if (name != null && (hardcoreForEveryone || died.contains(name))
                    && msg.getClass().getSimpleName().equals("ClientboundLoginPacket")) {
                msg = makeHardcore(msg);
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
            values[i] = parts[i].getName().equals("hardcore")
                    ? Boolean.TRUE : parts[i].getAccessor().invoke(packet);
        }
        return packet.getClass().getDeclaredConstructor(types).newInstance(values);
    }
}
