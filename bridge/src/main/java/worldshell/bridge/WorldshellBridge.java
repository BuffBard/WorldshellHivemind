package worldshell.bridge;

import com.google.gson.JsonParseException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.plugin.java.JavaPlugin;
import worldshell.bridge.protocol.BridgeMailbox;
import worldshell.bridge.protocol.BridgeMailbox.Batch;
import worldshell.bridge.protocol.BridgeMailbox.Destination;
import worldshell.bridge.protocol.BridgeMailbox.MobObservation;
import worldshell.bridge.protocol.BridgeMailbox.Order;
import worldshell.bridge.protocol.BridgeMailbox.PlayerObservation;

public final class WorldshellBridge extends JavaPlugin implements Listener {
    private static final double SIGHT_RANGE_SQUARED = 48 * 48;
    private static final String TAG = "worldshell";
    private static final String CONSOLE_ORDER = "worldshellbridge:worldshell order ";
    private final Map<UUID, ManagedMob> managed = new HashMap<>();
    private final Map<UUID, String> results = new HashMap<>();
    private BridgeMailbox mailbox;
    private long emergencyRevision;
    private Location emergency;
    private boolean dispatching;
    private String ioProblem;

    @Override
    public void onEnable() {
        try {
            mailbox = new BridgeMailbox(getDataFolder().toPath());
        } catch (IOException error) {
            throw new IllegalStateException("Could not create the Worldshell bridge folder", error);
        }
        Objects.requireNonNull(getCommand("worldshell")).setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::update, 1, 20);
    }

    @Override
    public void onDisable() {
        releaseAll();
        if (mailbox != null) {
            try {
                mailbox.close();
            } catch (IOException error) {
                getLogger().warning(error.getMessage());
            }
        }
    }

    private void update() {
        try {
            readOrders();
        } catch (IOException | JsonParseException error) {
            reportIoProblem("Could not read orders: " + error.getMessage());
        }
        if (mailbox.leaseExpired()) {
            releaseAll();
        }
        try {
            publishSnapshot();
        } catch (IOException error) {
            reportIoProblem("Could not publish snapshot: " + error.getMessage());
        }
    }

    private void reportIoProblem(String problem) {
        if (!problem.equals(ioProblem)) {
            getLogger().warning(problem);
            ioProblem = problem;
        }
    }

    private void readOrders() throws IOException {
        Batch batch = mailbox.read(emergencyRevision);
        if (batch == null) {
            return;
        }

        mailbox.markApplied(batch);
        results.clear();
        dispatching = true;
        try {
            for (Order order : batch.orders()) {
                String argument = switch (order.action()) {
                    case "target" -> "target " + order.player();
                    case "patrol" -> "patrol " + order.world() + " " + order.chunkX() + " " + order.chunkZ();
                    case "emergency" -> "emergency";
                    default -> throw new IllegalStateException("Unexpected validated action " + order.action());
                };
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), CONSOLE_ORDER + order.mob() + " " + argument);
            }
        } finally {
            dispatching = false;
        }
        for (UUID id : List.copyOf(managed.keySet())) {
            if (!"accepted".equals(results.get(id))) {
                release(id);
            }
        }
    }

    private void publishSnapshot() throws IOException {
        List<Player> players = Bukkit.getOnlinePlayers().stream()
                .filter(WorldshellBridge::eligiblePlayer).map(Player.class::cast).toList();
        List<PlayerObservation> playerRows = new ArrayList<>();
        for (Player player : players) {
            Location loc = player.getLocation();
            playerRows.add(new PlayerObservation(player.getUniqueId(), player.getName(),
                    worldKey(loc), loc.getX(), loc.getZ()));
        }
        List<MobObservation> mobRows = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            for (Mob mob : world.getEntitiesByClass(Mob.class)) {
                if (!controlled(mob)) {
                    continue;
                }
                Location loc = mob.getLocation();
                List<UUID> visible = players.stream().filter(player -> canSee(mob, loc, player))
                        .map(Player::getUniqueId).toList();
                ManagedMob assignment = managed.get(mob.getUniqueId());
                String navigation = assignment == null || assignment.navigation == null
                        ? null : assignment.navigation.status();
                mobRows.add(new MobObservation(mob.getUniqueId(), worldKey(loc),
                        loc.getX(), loc.getZ(), visible, navigation));
            }
        }
        Destination signal = emergency == null ? null : new Destination(
                worldKey(emergency), emergency.getX(), emergency.getY(), emergency.getZ());
        mailbox.publish(emergencyRevision, signal, playerRows, mobRows, results);
    }

    private static String worldKey(Location location) {
        return location.getWorld().getKey().toString();
    }

    private static boolean controlled(Mob mob) {
        return mob.isValid() && mob.hasAI() && mob.isAware() && mob.getScoreboardTags().contains(TAG);
    }

    private static boolean eligiblePlayer(Player player) {
        return player.isOnline() && !player.isDead() && !player.isInvulnerable()
                && (player.getGameMode() == GameMode.SURVIVAL || player.getGameMode() == GameMode.ADVENTURE);
    }

    private static boolean canSee(Mob mob, Location location, Player player) {
        return mob.getWorld().equals(player.getWorld())
                && location.distanceSquared(player.getLocation()) <= SIGHT_RANGE_SQUARED
                && mob.hasLineOfSight(player);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) {
            sender.sendMessage("Worldshell commands are available from the server console.");
            return true;
        }
        if (dispatching && args.length >= 3 && args[0].equals("order")) {
            UUID id = UUID.fromString(args[1]);
            results.put(id, applyOrder(id, args));
            return true;
        }
        if (args.length == 1 && args[0].equals("status")) {
            sender.sendMessage("Worldshell snapshot " + mailbox.sequence() + ", latest order batch " + mailbox.appliedSequence()
                    + ", active orders " + managed.size() + ", emergency "
                    + (emergency == null ? "clear" : emergency.toVector() + " in " + worldKey(emergency)));
            return true;
        }
        if (args.length >= 2 && args[0].equals("emergency")) {
            if (args.length == 2 && args[1].equals("clear")) {
                setEmergency(null);
                sender.sendMessage("Worldshell emergency cleared.");
                return true;
            }
            if (args.length == 6 && args[1].equals("set")) {
                try {
                    setEmergency(parseDestination(args));
                    sender.sendMessage("Worldshell emergency set in " + worldKey(emergency) + ".");
                } catch (IllegalArgumentException error) {
                    sender.sendMessage(error.getMessage());
                }
                return true;
            }
        }
        return false;
    }

    private static Location parseDestination(String[] args) {
        World world = Bukkit.getWorld(args[2]);
        if (world == null) {
            NamespacedKey key = NamespacedKey.fromString(args[2]);
            world = key == null ? null : Bukkit.getWorld(key);
        }
        if (world == null) {
            throw new IllegalArgumentException("Unknown loaded world: " + args[2]);
        }
        double x, y, z;
        try {
            x = Double.parseDouble(args[3]);
            y = Double.parseDouble(args[4]);
            z = Double.parseDouble(args[5]);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Emergency coordinates must be numbers.");
        }
        Location location = new Location(world, x, y, z);
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) >= 30_000_000 || Math.abs(z) >= 30_000_000
                || y < world.getMinHeight() || y >= world.getMaxHeight()
                || !world.getWorldBorder().isInside(location)) {
            throw new IllegalArgumentException("Emergency coordinates are outside this world.");
        }
        return location;
    }

    private void setEmergency(Location destination) {
        emergency = destination;
        emergencyRevision++;
        releaseAll();
        results.clear();
    }

    private String applyOrder(UUID id, String[] args) {
        if (!(Bukkit.getEntity(id) instanceof Mob mob) || !controlled(mob)) {
            return "mob unavailable";
        }
        if (emergency != null) {
            if (!args[2].equals("emergency") || !mob.getWorld().equals(emergency.getWorld())) {
                return "outside active emergency";
            }
            navigate(mob, emergency);
            return "accepted";
        }

        if (args[2].equals("target")) {
            UUID playerId = UUID.fromString(args[3]);
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !eligiblePlayer(player) || !canSee(mob, mob.getLocation(), player)) {
                return "target no longer visible";
            }
            ManagedMob current = managed.get(id);
            if (current == null || current.mob != mob || !playerId.equals(current.target)) {
                release(id);
                managed.put(id, new ManagedMob(mob, playerId, null));
            }
            if (!player.equals(mob.getTarget())) {
                mob.setTarget(player);
            }
            return player.equals(mob.getTarget()) ? "accepted" : "mob declined target";
        }
        if (args[2].equals("patrol")) {
            World world = mob.getWorld();
            if (!world.getKey().toString().equals(args[3])) {
                return "mob changed worlds";
            }
            int chunkX = Integer.parseInt(args[4]);
            int chunkZ = Integer.parseInt(args[5]);
            if (!world.isChunkLoaded(chunkX, chunkZ)) {
                return "patrol chunk unloaded";
            }
            int x = chunkX * 16 + 8;
            int z = chunkZ * 16 + 8;
            int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1;
            Location destination = new Location(world, x + 0.5, y, z + 0.5);
            if (y >= world.getMaxHeight() || !world.getWorldBorder().isInside(destination)) {
                return "patrol point outside world";
            }
            navigate(mob, destination);
            return "accepted";
        }
        return "no active emergency";
    }

    private void navigate(Mob mob, Location destination) {
        UUID id = mob.getUniqueId();
        ManagedMob current = managed.get(id);
        if (current != null && current.mob == mob && current.navigation != null) {
            current.navigation.setDestination(destination);
            return;
        }
        release(id);
        Navigation navigation = new Navigation(this, mob, destination);
        managed.put(id, new ManagedMob(mob, null, navigation));
        mob.setTarget(null);
        Bukkit.getMobGoals().addGoal(mob, -1, navigation);
    }

    @EventHandler(ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        ManagedMob current = managed.get(event.getEntity().getUniqueId());
        if (current != null && controlled(current.mob) && event.getTarget() != null
                && !event.getTarget().getUniqueId().equals(current.target)) {
            event.setCancelled(true);
        }
    }

    private void releaseAll() {
        for (UUID id : List.copyOf(managed.keySet())) {
            release(id);
        }
    }

    private void release(UUID id) {
        ManagedMob current = managed.remove(id);
        if (current == null || !current.mob.isValid()) {
            return;
        }
        Mob mob = current.mob;
        if (current.navigation != null) {
            Bukkit.getMobGoals().removeGoal(mob, current.navigation);
            mob.getPathfinder().stopPathfinding();
        } else if (mob.getTarget() != null && mob.getTarget().getUniqueId().equals(current.target)) {
            mob.setTarget(null);
        }
    }

    private record ManagedMob(Mob mob, UUID target, Navigation navigation) {}
}
