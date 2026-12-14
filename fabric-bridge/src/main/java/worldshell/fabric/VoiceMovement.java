package worldshell.fabric;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;
import worldshell.fabric.Navigation.Waypoint;
import worldshell.fabric.SpokenCommand.Action;

final class VoiceMovement {
    private static final double STEP_BLOCKS = 4;
    final Action action;
    final ServerLevel level;
    final UUID speaker;
    final Set<UUID> recipients;
    private final Map<UUID, Pose> assignedPoses = new HashMap<>();

    VoiceMovement(Action action, ServerPlayer player, Map<UUID, Mob> mobs) {
        this.action = action;
        level = player.level();
        speaker = player.getUUID();
        recipients = switch (action) {
            case FOLLOW, STOP -> null;
            default -> mobs.values().stream().filter(mob -> mob.level() == level)
                    .map(Mob::getUUID).collect(Collectors.toSet());
        };
    }

    boolean appliesTo(Mob mob) {
        return mob.level() == level && (recipients == null || recipients.contains(mob.getUUID()));
    }

    Pose pose(MinecraftServer server, Mob mob) {
        if (action == Action.FOLLOW) {
            ServerPlayer player = server.getPlayerList().getPlayer(speaker);
            return player != null && player.isAlive() && player.level() == level
                    ? new Pose(new Waypoint(level, Vec3.atBottomCenterOf(player.blockPosition())), null) : null;
        }
        return assignedPoses.computeIfAbsent(mob.getUUID(), id -> relativePose(mob));
    }

    private Pose relativePose(Mob mob) {
        float yaw = mob.getYRot();
        Vec3 position = mob.position();
        return switch (action) {
            case STOP -> new Pose(new Waypoint(level, position), null);
            case TURN_AROUND -> new Pose(new Waypoint(level, position), Mth.wrapDegrees(yaw + 180));
            case MOVE_FORWARD, MOVE_BACKWARD, MOVE_LEFT, MOVE_RIGHT -> {
                float offset = switch (action) {
                    case MOVE_BACKWARD -> 180;
                    case MOVE_LEFT -> -90;
                    case MOVE_RIGHT -> 90;
                    default -> 0;
                };
                Vec3 step = Vec3.directionFromRotation(0, yaw + offset).scale(STEP_BLOCKS);
                yield new Pose(new Waypoint(level, position.add(step)), null);
            }
            default -> throw new IllegalStateException("No movement pose for " + action);
        };
    }

    record Pose(Waypoint waypoint, Float facing) {}
}
