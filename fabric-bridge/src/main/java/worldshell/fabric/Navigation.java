package worldshell.fabric;

import java.util.EnumSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;

final class Navigation extends Goal {
    private final Mob mob;
    private Waypoint destination;
    private final Float facing;
    private int nextAttempt;
    private String status = "waiting";

    Navigation(Mob mob, Waypoint destination, Float facing) {
        this.mob = mob;
        this.destination = destination;
        this.facing = facing;
        setFlags(facing == null ? EnumSet.of(Flag.MOVE) : EnumSet.of(Flag.MOVE, Flag.LOOK));
    }

    void setDestination(Waypoint waypoint) {
        if (!destination.equals(waypoint)) {
            destination = waypoint;
            mob.getNavigation().stop();
            nextAttempt = mob.tickCount;
            status = "waiting";
        }
    }

    String status() {
        return status;
    }

    @Override
    public boolean canUse() {
        return mob.level() == destination.level() && WorldshellFabric.controlled(mob);
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void start() {
        nextAttempt = mob.tickCount;
    }

    @Override
    public void stop() {
        mob.getNavigation().stop();
    }

    @Override
    public void tick() {
        if (facing != null) {
            mob.setYRot(facing);
            mob.setYBodyRot(facing);
            mob.setYHeadRot(facing);
        }
        var navigation = mob.getNavigation();
        Vec3 position = destination.position();
        double remaining = mob.distanceToSqr(position);
        if (remaining <= 2.25) {
            if (!status.equals("arrived")) {
                navigation.stop();
                status = "arrived";
            }
            return;
        }
        if ((!navigation.isDone() && status.equals("moving")) || mob.tickCount - nextAttempt < 0) {
            return;
        }
        nextAttempt = mob.tickCount + 20;
        BlockPos block = BlockPos.containing(position);
        if (!destination.level().getChunkSource().hasChunk(block.getX() >> 4, block.getZ() >> 4)) {
            status = "unloaded";
            return;
        }
        Path path = navigation.createPath(block, 0);
        Node end = path == null ? null : path.getEndNode();
        boolean progress = end != null && Vec3.atBottomCenterOf(end.asBlockPos()).distanceToSqr(position) < remaining;
        status = progress && navigation.moveTo(path, 1.0) ? "moving" : "unreachable";
    }

    record Waypoint(ServerLevel level, Vec3 position) {}
}
