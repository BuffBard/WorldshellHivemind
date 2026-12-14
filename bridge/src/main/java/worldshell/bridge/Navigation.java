package worldshell.bridge;

import com.destroystokyo.paper.entity.ai.Goal;
import com.destroystokyo.paper.entity.ai.GoalKey;
import com.destroystokyo.paper.entity.ai.GoalType;
import java.util.EnumSet;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Mob;

final class Navigation implements Goal<Mob> {
    private final Mob mob;
    private final GoalKey<Mob> key;
    private Location destination;
    private int nextAttempt;
    private String status = "waiting";

    Navigation(WorldshellBridge plugin, Mob mob, Location destination) {
        this.mob = mob;
        this.key = GoalKey.of(Mob.class, new NamespacedKey(plugin, "navigation"));
        this.destination = destination;
    }

    void setDestination(Location destination) {
        if (!this.destination.equals(destination)) {
            mob.getPathfinder().stopPathfinding();
            this.destination = destination;
            nextAttempt = Bukkit.getCurrentTick();
            status = "waiting";
        }
    }

    String status() {
        return status;
    }

    @Override
    public boolean shouldActivate() {
        return mob.getWorld().equals(destination.getWorld());
    }

    @Override
    public void start() {
        nextAttempt = Bukkit.getCurrentTick();
    }

    @Override
    public void stop() {
        mob.getPathfinder().stopPathfinding();
    }

    @Override
    public void tick() {
        var pathfinder = mob.getPathfinder();
        if (mob.getLocation().distanceSquared(destination) <= 2.25) {
            if (!status.equals("arrived")) {
                pathfinder.stopPathfinding();
                status = "arrived";
            }
            return;
        }
        if (pathfinder.hasPath() && status.equals("moving")) {
            return;
        }
        int tick = Bukkit.getCurrentTick();
        if (tick - nextAttempt < 0) {
            return;
        }
        nextAttempt = tick + 20;
        if (!destination.getWorld().isChunkLoaded(destination.getBlockX() >> 4, destination.getBlockZ() >> 4)) {
            status = "unloaded";
            return;
        }
        var path = pathfinder.findPath(destination);
        Location endpoint = path == null ? null : path.getFinalPoint();
        boolean makesProgress = endpoint != null
                && endpoint.distanceSquared(destination) < mob.getLocation().distanceSquared(destination);
        status = makesProgress && pathfinder.moveTo(path) ? "moving" : "unreachable";
    }

    @Override
    public GoalKey<Mob> getKey() {
        return key;
    }

    @Override
    public EnumSet<GoalType> getTypes() {
        return EnumSet.of(GoalType.MOVE);
    }
}
