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
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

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

    @Override
    public void onEnable() {
        died.addAll(getConfig().getStringList("died"));
        loadData();

        getServer().getPluginManager().registerEvents(this, this);
        PluginCommand cmd = getCommand("random");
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

    private void randomize(CommandSender who, Player p, boolean doSkin, boolean doNick) {
        UUID id = p.getUniqueId();
        Set<String> used = usedNames();
        lookups.submit(() -> {
            Account account = null;
            try {
                account = randomAccount(used);
            } catch (Exception e) {
                getLogger().warning("Random account lookup failed: " + e.getMessage());
            }
            Account found = account;
            getServer().getScheduler().runTask(this, () -> {
                if (!p.isOnline()) return;
                Disguise d = disguises.computeIfAbsent(id, k -> new Disguise());
                if (found != null) {
                    if (doSkin) d.skin = found.skin();
                    if (doNick) {
                        d.nick = usedNames().contains(found.name().toLowerCase()) ? fallbackNick() : found.name();
                    }
                } else {
                    msg(who, "Couldn't reach Mojang for " + p.getName() + ", used a fallback.");
                    if (doSkin) {
                        Skin donor = donorSkin(p);
                        if (donor != null) d.skin = donor;
                    }
                    if (doNick) d.nick = fallbackNick();
                }
                saveData();
                apply(p);
            });
        });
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

    // Picks a random real Minecraft account from Mojang (runs off the main thread).
    // Mojang has no "list of accounts", so we try random short names, which are almost all taken.
    private Account randomAccount(Set<String> usedNames) {
        String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 15; attempt++) {
            StringBuilder guess = new StringBuilder();
            int length = random.nextBoolean() ? 3 : 4;
            for (int i = 0; i < length; i++) guess.append(chars.charAt(random.nextInt(chars.length())));
            try {
                PlayerProfile profile = Bukkit.createProfile(guess.toString());
                if (!profile.complete(true) || profile.getName() == null) continue;
                if (usedNames.contains(profile.getName().toLowerCase())) continue;
                for (ProfileProperty prop : profile.getProperties()) {
                    if (prop.getName().equals("textures")) {
                        return new Account(profile.getName(), new Skin(prop.getValue(), prop.getSignature()));
                    }
                }
            } catch (Exception e) {
                getLogger().warning("Mojang lookup failed for " + guess + ": " + e.getMessage());
            }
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

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String type = args.length > 0 ? args[0].toLowerCase() : "";
        boolean skin = type.equals("skin") || type.equals("player");
        boolean nick = type.equals("nick") || type.equals("player");
        if (!skin && !nick) {
            msg(sender, "Usage: /random <skin|nick|player> [reset] [player|all]");
            return true;
        }
        boolean reset = args.length >= 2 && args[1].equalsIgnoreCase("reset");
        int targetIndex = reset ? 2 : 1;
        String targetArg = args.length > targetIndex ? args[targetIndex] : null;

        List<Player> targets = resolveTargets(sender, targetArg);
        if (targets == null) return true;
        for (Player t : targets) {
            if (reset) reset(t, skin, nick);
            else randomize(sender, t, skin, nick);
        }
        msg(sender, (reset ? "Reset " : "Randomized ") + type + " for " + targets.size() + " player(s).");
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
        List<String> options = new ArrayList<>();
        if (args.length == 1) {
            options.addAll(List.of("skin", "nick", "player"));
        } else if (args.length == 2 || (args.length == 3 && args[1].equalsIgnoreCase("reset"))) {
            if (args.length == 2) options.add("reset");
            options.add("all");
            for (Player p : Bukkit.getOnlinePlayers()) options.add(p.getName());
        }
        String prefix = args[args.length - 1].toLowerCase();
        return options.stream().filter(s -> s.toLowerCase().startsWith(prefix)).toList();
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
            if (name != null && died.contains(name)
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
