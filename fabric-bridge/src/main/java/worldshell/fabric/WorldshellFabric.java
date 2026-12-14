package worldshell.fabric;

import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import worldshell.bridge.protocol.BridgeMailbox;
import worldshell.bridge.protocol.BridgeMailbox.Batch;
import worldshell.bridge.protocol.BridgeMailbox.Destination;
import worldshell.bridge.protocol.BridgeMailbox.FeatureSettings;
import worldshell.bridge.protocol.BridgeMailbox.MobObservation;
import worldshell.bridge.protocol.BridgeMailbox.Order;
import worldshell.bridge.protocol.BridgeMailbox.PlayerObservation;
import worldshell.bridge.protocol.BridgeMailbox.VoiceCommand;
import worldshell.fabric.Navigation.Waypoint;
import worldshell.fabric.SpokenCommand.Action;
import worldshell.fabric.mixin.CommandSourceStackAccessor;

public final class WorldshellFabric implements DedicatedServerModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("Worldshell");
    private static final String CONTROL_TAG = "worldshell";
    private static final double SIGHT_RANGE_SQUARED = 48 * 48;
    private static final int WORLD_LIMIT = 30_000_000;
    private static final long VOICE_LIFETIME = TimeUnit.MILLISECONDS.toNanos(1500);
    // Simple Voice Chat calls its microphone listener on the voice server thread.
    private static final Map<UUID, VoiceActivity> voiceActivity = new ConcurrentHashMap<>();
    private static volatile VoicePermission voicePermission;
    private static final AtomicReference<SpokenOrder> spokenOrder = new AtomicReference<>();
    private static volatile WorldshellFabric active;
    private volatile FeatureSettings features = FeatureSettings.NONE;
    private final Map<UUID, ManagedMob> managed = new HashMap<>();
    private final Map<UUID, String> results = new HashMap<>();
    private final List<Waypoint> blasts = new ArrayList<>();
    private BridgeMailbox mailbox;
    private long emergencyRevision;
    private Waypoint emergency;
    private Waypoint coordinates;
    private VoiceMovement voiceMovement;
    private PendingOrder pending;
    private String ioProblem;
    private int ticks;

    @Override
    public void onInitializeServer() {
        ServerLifecycleEvents.SERVER_STARTED.register(this::start);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::stop);
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, selection) -> {
            var emergencyCommand = Commands.literal("emergency")
                    .then(Commands.literal("clear").executes(context -> setEmergency(context.getSource(), null)))
                    .then(Commands.literal("set").then(Commands.argument("dimension", DimensionArgument.dimension())
                            .then(Commands.argument("position", Vec3Argument.vec3(false)).executes(context -> {
                                var level = DimensionArgument.getDimension(context, "dimension");
                                var position = Vec3Argument.getVec3(context, "position");
                                return setEmergency(context.getSource(), new Waypoint(level, position));
                            }))));
            var orderCommand = Commands.literal("order")
                    .then(Commands.argument("mob", UuidArgument.uuid()).executes(context ->
                            applyPending(UuidArgument.getUuid(context, "mob"))));
            dispatcher.register(Commands.literal("worldshell")
                    .requires(PermissionPredicates.custom(
                            context -> console(context.get(PermissionContext.COMMAND_SOURCE_STACK)), false))
                    .then(Commands.literal("status").executes(context -> status(context.getSource())))
                    .then(emergencyCommand)
                    .then(Commands.literal("coordinates").then(Commands.literal("clear").executes(context -> {
                        clearSpokenOrder();
                        reply(context.getSource(), "Worldshell spoken order cleared.");
                        return 1;
                    })))
                    .then(orderCommand));
            dispatcher.register(Commands.literal("hivemind")
                    .requires(Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER)))
                    .then(Commands.literal("test").executes(context -> summonTestSheep(context.getSource())))
                    .then(Commands.literal("end").executes(context -> removeTaggedEntities(context.getSource()))));
        });
    }

    private static int summonTestSheep(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        var first = EntityTypes.SHEEP.create(level, EntitySpawnReason.COMMAND);
        var second = EntityTypes.SHEEP.create(level, EntitySpawnReason.COMMAND);
        if (first == null || second == null) {
            source.sendFailure(Component.literal("Worldshell could not create the two test sheep."));
            return 0;
        }
        Vec3 center = source.getPosition();
        first.snapTo(center.add(-1, 0, 0));
        second.snapTo(center.add(1, 0, 0));
        for (Mob sheep : List.of(first, second)) {
            sheep.addTag(CONTROL_TAG);
            sheep.setPersistenceRequired();
        }
        if (!level.addFreshEntity(first) || !level.addFreshEntity(second)) {
            first.discard();
            second.discard();
            source.sendFailure(Component.literal("Worldshell could not summon both test sheep."));
            return 0;
        }
        reply(source, "Worldshell summoned two tagged sheep.");
        return 2;
    }

    private int removeTaggedEntities(CommandSourceStack source) {
        clearSpokenOrder();
        List<Entity> tagged = new ArrayList<>();
        for (ServerLevel level : source.getServer().getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                if (!(entity instanceof ServerPlayer) && entity.entityTags().contains(CONTROL_TAG)) {
                    tagged.add(entity);
                }
            }
        }
        for (Entity entity : tagged) {
            entity.discard();
        }
        reply(source, "Worldshell removed " + tagged.size() + " loaded tagged entities.");
        return tagged.size();
    }

    private static boolean console(CommandSourceStack source) {
        return source != null && source.getEntity() == null
                && ((CommandSourceStackAccessor) source).worldshell$source() == source.getServer();
    }

    private void start(MinecraftServer server) {
        Path folder = FabricLoader.getInstance().getConfigDir().resolve("worldshell");
        try {
            mailbox = new BridgeMailbox(folder);
        } catch (IOException error) {
            LOGGER.error("Could not open the Worldshell bridge folder at {}", folder, error);
            return;
        }
        active = this;
        LOGGER.info("Worldshell bridge uses {}", folder);
    }

    private void stop(MinecraftServer server) {
        active = null;
        voicePermission = null;
        spokenOrder.set(null);
        voiceActivity.clear();
        releaseAll();
        if (mailbox != null) {
            try {
                mailbox.close();
            } catch (IOException error) {
                LOGGER.warn("Could not remove the Worldshell snapshot", error);
            }
        }
    }

    private void tick(MinecraftServer server) {
        if (mailbox == null || ++ticks < 20) {
            return;
        }
        ticks = 0;
        Map<UUID, Mob> mobs = loadedMobs(server);
        for (var entry : List.copyOf(managed.entrySet())) {
            if (mobs.get(entry.getKey()) != entry.getValue().mob()) {
                release(entry.getKey());
            }
        }
        try {
            Batch batch = mailbox.read(emergencyRevision);
            if (batch != null) {
                dispatch(server, mobs, batch);
            }
        } catch (IOException | JsonParseException error) {
            warnIo("Could not read orders", error);
        }
        if (mailbox.leaseExpired()) {
            voicePermission = null;
            releaseAll();
        }
        if (voiceMovement != null && voiceMovement.action == Action.EXPLODE) {
            voiceMovement.recipients.removeIf(id -> {
                Mob mob = mobs.get(id);
                return mob == null || mob.level() != voiceMovement.level || !controlled(mob);
            });
            if (voiceMovement.recipients.isEmpty() || mailbox.leaseExpired()) {
                voiceMovement = null;
                emergencyRevision++;
            }
        }
        acceptSpokenOrder(server, mobs);
        if (voiceOnlyActive()) {
            for (Mob mob : mobs.values()) {
                if (mob.getTarget() != null) {
                    mob.setTarget(null);
                }
            }
        }
        try {
            publishSnapshot(server, mobs);
        } catch (IOException error) {
            warnIo("Could not publish snapshot", error);
        }
    }

    private void warnIo(String operation, Exception error) {
        String message = operation + ": " + error.getMessage();
        if (!message.equals(ioProblem)) {
            LOGGER.warn("{}", message);
            ioProblem = message;
        }
    }

    private static Map<UUID, Mob> loadedMobs(MinecraftServer server) {
        Map<UUID, Mob> mobs = new HashMap<>();
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity entity : level.getAllEntities()) {
                if (entity instanceof Mob mob && controlled(mob)) {
                    mobs.put(mob.getUUID(), mob);
                }
            }
        }
        return mobs;
    }

    static void noteVoice(UUID player, double range) {
        WorldshellFabric bridge = active;
        if (bridge != null && bridge.features.proximityHearing()) {
            voiceActivity.put(player, new VoiceActivity(System.nanoTime(), range * range));
        }
    }

    static VoicePermission voicePermission(UUID player) {
        VoicePermission permission = voicePermission;
        return permission != null && player.equals(permission.player()) ? permission : null;
    }

    static void submitSpokenOrder(VoicePermission permission, SpokenCommand command) {
        if (permission == voicePermission) {
            spokenOrder.set(new SpokenOrder(permission, command));
        }
    }

    private void acceptSpokenOrder(MinecraftServer server, Map<UUID, Mob> mobs) {
        SpokenOrder request = spokenOrder.getAndSet(null);
        if (request == null || request.permission() != voicePermission) {
            return;
        }
        ServerPlayer speaker = server.getPlayerList().getPlayer(request.permission().player());
        if (speaker == null || !eligible(speaker)) {
            return;
        }
        SpokenCommand command = request.command();
        if (command.action() != Action.COORDINATES) {
            setVoiceOrder(null, new VoiceMovement(command.action(), speaker, mobs));
            speaker.sendSystemMessage(Component.literal("Worldshell " + command.action().id().replace('_', ' ') + "."));
            return;
        }
        SpokenCoordinates point = command.coordinates();
        Waypoint waypoint = new Waypoint(speaker.level(), new Vec3(point.x(), point.y(), point.z()));
        if (!insideWorld(waypoint)) {
            speaker.sendSystemMessage(Component.literal("Worldshell coordinates are outside this dimension."));
            return;
        }
        setVoiceOrder(waypoint, null);
        speaker.sendSystemMessage(Component.literal(
                "Worldshell heading to " + point.x() + ", " + point.y() + ", " + point.z() + "."));
    }

    private void clearSpokenOrder() {
        VoicePermission permission = voicePermission;
        if (permission != null) {
            voicePermission = new VoicePermission(permission.player());
        }
        spokenOrder.set(null);
        setVoiceOrder(null, null);
    }

    private void setVoiceOrder(Waypoint destination, VoiceMovement movement) {
        coordinates = destination;
        voiceMovement = movement;
        emergencyRevision++;
        releaseAll();
        results.clear();
    }

    private void publishSnapshot(MinecraftServer server, Map<UUID, Mob> mobs) throws IOException {
        boolean observeSight = features.usesSight();
        boolean observeHearing = features.proximityHearing();
        if (observeHearing) {
            long now = System.nanoTime();
            voiceActivity.values().removeIf(activity -> now - activity.receivedAt() > VOICE_LIFETIME);
        }
        List<ServerPlayer> players = server.getPlayerList().getPlayers().stream()
                .filter(WorldshellFabric::eligible).toList();
        List<PlayerObservation> playerRows = new ArrayList<>();
        List<SpeakingPlayer> speaking = new ArrayList<>();
        for (ServerPlayer player : players) {
            playerRows.add(new PlayerObservation(player.getUUID(), player.getGameProfile().name(),
                    dimension(player.level()), observeSight ? player.getX() : null,
                    observeSight ? player.getZ() : null));
            VoiceActivity activity = observeHearing ? voiceActivity.get(player.getUUID()) : null;
            if (activity != null) {
                speaking.add(new SpeakingPlayer(player, activity.rangeSquared()));
            }
        }
        List<MobObservation> mobRows = new ArrayList<>();
        for (Mob mob : mobs.values()) {
            if (!controlled(mob)) {
                continue;
            }
            List<UUID> visible = observeSight
                    ? players.stream().filter(player -> canSee(mob, player)).map(ServerPlayer::getUUID).toList()
                    : List.of();
            List<UUID> audible = speaking.stream()
                    .filter(speaker -> speaker.player().level() == mob.level()
                            && mob.distanceToSqr(speaker.player()) <= speaker.rangeSquared())
                    .map(speaker -> speaker.player().getUUID()).toList();
            ManagedMob assignment = managed.get(mob.getUUID());
            String navigation = assignment == null || assignment.navigation() == null
                    ? null : assignment.navigation().status();
            mobRows.add(new MobObservation(mob.getUUID(), dimension(mob.level()),
                    mob.getX(), mob.getZ(), visible, navigation, audible));
        }
        VoiceCommand command = voiceMovement == null ? null : new VoiceCommand(
                voiceMovement.action.id(), dimension(voiceMovement.level),
                voiceMovement.recipients == null ? null : voiceMovement.recipients.stream().sorted().toList());
        mailbox.publish(emergencyRevision, describe(emergency), describe(coordinates), command, playerRows, mobRows, results);
    }

    private static Destination describe(Waypoint waypoint) {
        if (waypoint == null) {
            return null;
        }
        Vec3 point = waypoint.position();
        return new Destination(dimension(waypoint.level()), point.x, point.y, point.z);
    }

    private void updateFeatures(FeatureSettings settings) {
        if (features.equals(settings)) {
            return;
        }
        features = settings;
        if (!features.proximityHearing()) {
            voiceActivity.clear();
        }
        boolean clearEmergency = emergency != null && !features.emergency();
        boolean clearVoiceOrder = (coordinates != null || voiceMovement != null) && !features.voiceCommands();
        if (clearEmergency || clearVoiceOrder) {
            if (clearEmergency) {
                emergency = null;
            }
            if (clearVoiceOrder) {
                coordinates = null;
                voiceMovement = null;
            }
            emergencyRevision++;
            releaseAll();
        }
    }

    private void dispatch(MinecraftServer server, Map<UUID, Mob> mobs, Batch batch) {
        mailbox.markApplied(batch);
        updateFeatures(batch.features() == null ? FeatureSettings.ALL : batch.features());
        VoicePermission permission = voicePermission;
        UUID player = features.voiceCommands() ? batch.voiceTarget() : null;
        if (player == null) {
            voicePermission = null;
        } else if (permission == null || !player.equals(permission.player())) {
            voicePermission = new VoicePermission(player);
        }
        if (voiceMovement != null && voiceMovement.action == Action.FOLLOW && !voiceMovement.speaker.equals(player)) {
            setVoiceOrder(null, null);
        }
        results.clear();
        var console = server.createCommandSourceStack().withSuppressedOutput();
        try {
            for (Order order : batch.orders()) {
                pending = new PendingOrder(server, order, mobs.get(order.mob()));
                server.getCommands().performPrefixedCommand(console, "worldshell order " + order.mob());
                results.putIfAbsent(order.mob(), "command failed");
            }
            for (Waypoint blast : blasts) {
                Vec3 position = blast.position();
                blast.level().explode(null, position.x, position.y, position.z, 2.0F, Level.ExplosionInteraction.NONE);
            }
        } finally {
            pending = null;
            blasts.clear();
        }
        for (UUID id : List.copyOf(managed.keySet())) {
            if (!"accepted".equals(results.get(id))) {
                release(id);
            }
        }
    }

    private int applyPending(UUID id) {
        if (pending == null || !id.equals(pending.order().mob())) {
            return 0;
        }
        String outcome = applyOrder(pending.server(), pending.order(), pending.mob());
        results.put(id, outcome);
        return outcome.equals("accepted") ? 1 : 0;
    }

    private String applyOrder(MinecraftServer server, Order order, Mob mob) {
        if (mob == null || !controlled(mob)) {
            return "mob unavailable";
        }
        if (coordinates != null) {
            if (!order.action().equals("coordinates") || mob.level() != coordinates.level()) {
                return "outside active coordinate order";
            }
            navigate(mob, coordinates);
            return "accepted";
        }
        if (voiceMovement != null) {
            return applyVoiceMovement(server, order, mob);
        }
        if (emergency != null) {
            if (!order.action().equals("emergency") || mob.level() != emergency.level()) {
                return "outside active emergency";
            }
            navigate(mob, emergency);
            return "accepted";
        }
        return switch (order.action()) {
            case "target" -> features.visualTargeting()
                    ? target(mob, server.getPlayerList().getPlayer(order.player())) : "visual targeting disabled";
            case "patrol" -> features.patrol() || features.proximityHearing()
                    ? patrol(mob, order) : "patrol and proximity hearing disabled";
            default -> "no active emergency";
        };
    }

    private String applyVoiceMovement(MinecraftServer server, Order order, Mob mob) {
        if (!voiceMovement.action.id().equals(order.action()) || !voiceMovement.appliesTo(mob)) {
            return "outside active spoken order";
        }
        if (voiceMovement.action == Action.EXPLODE) {
            voiceMovement.recipients.remove(mob.getUUID());
            blasts.add(new Waypoint(voiceMovement.level, mob.position()));
            release(mob.getUUID());
            mob.discard();
            return "accepted";
        }
        var pose = voiceMovement.pose(server, mob);
        if (pose == null) {
            return "speaker unavailable in this dimension";
        }
        if (!insideWorld(pose.waypoint())) {
            return "spoken destination outside world";
        }
        navigate(mob, pose.waypoint(), pose.facing());
        return "accepted";
    }

    private String target(Mob mob, ServerPlayer player) {
        if (player == null || !eligible(player) || !canSee(mob, player)) {
            return "target no longer visible";
        }
        UUID id = mob.getUUID();
        UUID playerId = player.getUUID();
        ManagedMob current = managed.get(id);
        if (current == null || !playerId.equals(current.target())) {
            release(id);
            managed.put(id, new ManagedMob(mob, playerId, null));
        }
        if (mob.getTarget() != player) {
            mob.setTarget(player);
        }
        return mob.getTarget() == player ? "accepted" : "mob declined target";
    }

    private String patrol(Mob mob, Order order) {
        ServerLevel level = (ServerLevel) mob.level();
        if (!dimension(level).equals(order.world())) {
            return "mob changed worlds";
        }
        int chunkX = order.chunkX(), chunkZ = order.chunkZ();
        if (!level.getChunkSource().hasChunk(chunkX, chunkZ)) {
            return "patrol chunk unloaded";
        }
        int x = chunkX * 16 + 8, z = chunkZ * 16 + 8;
        int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        Waypoint destination = new Waypoint(level, new Vec3(x + 0.5, y, z + 0.5));
        if (!insideWorld(destination)) {
            return "patrol point outside world";
        }
        navigate(mob, destination);
        return "accepted";
    }

    private void navigate(Mob mob, Waypoint destination) {
        navigate(mob, destination, null);
    }

    private void navigate(Mob mob, Waypoint destination, Float facing) {
        UUID id = mob.getUUID();
        ManagedMob current = managed.get(id);
        if (current != null && current.navigation() != null) {
            current.navigation().setDestination(destination);
            return;
        }
        release(id);
        Navigation navigation = new Navigation(mob, destination, facing);
        managed.put(id, new ManagedMob(mob, null, navigation));
        mob.setTarget(null);
        mob.getGoalSelector().addGoal(-1, navigation);
    }

    private boolean voiceOnlyActive() {
        return features.voiceOnly() && mailbox != null && !mailbox.leaseExpired();
    }

    public static boolean allowsTarget(Mob mob, LivingEntity target) {
        if (active == null || target == null) {
            return true;
        }
        if (active.voiceOnlyActive() && controlled(mob)) {
            return false;
        }
        ManagedMob assignment = active.managed.get(mob.getUUID());
        return assignment == null || assignment.mob() != mob || !controlled(mob)
                || target.getUUID().equals(assignment.target());
    }

    private void releaseAll() {
        for (UUID id : List.copyOf(managed.keySet())) {
            release(id);
        }
    }

    private void release(UUID id) {
        ManagedMob current = managed.remove(id);
        if (current == null) {
            return;
        }
        Mob mob = current.mob();
        if (current.navigation() != null) {
            mob.getGoalSelector().removeGoal(current.navigation());
        } else if (mob.getTarget() != null && mob.getTarget().getUUID().equals(current.target())) {
            mob.setTarget(null);
        }
    }

    private int status(CommandSourceStack source) {
        if (mailbox == null) {
            source.sendFailure(Component.literal("Worldshell bridge is unavailable."));
            return 0;
        }
        reply(source, "Worldshell snapshot " + mailbox.sequence() + ", latest order batch " + mailbox.appliedSequence()
                + ", active orders " + managed.size() + ", emergency "
                + (emergency == null ? "clear" : emergency.position() + " in " + dimension(emergency.level()))
                + ", voice order " + (voiceMovement != null ? voiceMovement.action.id()
                        : coordinates == null ? "clear" : coordinates.position() + " in " + dimension(coordinates.level())));
        return 1;
    }

    private int setEmergency(CommandSourceStack source, Waypoint destination) {
        if (destination != null && !features.emergency()) {
            source.sendFailure(Component.literal("Worldshell emergency orders are disabled in policy.toml."));
            return 0;
        }
        if (destination != null && !insideWorld(destination)) {
            source.sendFailure(Component.literal("Emergency coordinates are outside this dimension."));
            return 0;
        }
        emergency = destination;
        emergencyRevision++;
        if (coordinates == null && voiceMovement == null) {
            releaseAll();
        }
        results.clear();
        reply(source, destination == null ? "Worldshell emergency cleared."
                : "Worldshell emergency set in " + dimension(destination.level()) + ".");
        return 1;
    }

    private static void reply(CommandSourceStack source, String message) {
        source.sendSuccess(() -> Component.literal(message), false);
    }

    private static boolean insideWorld(Waypoint destination) {
        Vec3 point = destination.position();
        return Math.abs(point.x) < WORLD_LIMIT && Math.abs(point.z) < WORLD_LIMIT
                && point.y >= destination.level().getMinY() && point.y < destination.level().getMaxY() + 1
                && destination.level().getWorldBorder().isWithinBounds(point);
    }

    private static String dimension(Level level) {
        return level.dimension().identifier().toString();
    }

    static boolean controlled(Mob mob) {
        return mob.isAlive() && !mob.isNoAi() && mob.entityTags().contains(CONTROL_TAG);
    }

    private static boolean eligible(ServerPlayer player) {
        GameType mode = player.gameMode();
        return player.isAlive() && !player.isPermanentlyInvulnerable() && !player.getAbilities().invulnerable
                && (mode == GameType.SURVIVAL || mode == GameType.ADVENTURE);
    }

    private static boolean canSee(Mob mob, ServerPlayer player) {
        return mob.level() == player.level() && mob.distanceToSqr(player) <= SIGHT_RANGE_SQUARED
                && mob.hasLineOfSight(player);
    }

    record VoicePermission(UUID player) {}
    private record SpokenOrder(VoicePermission permission, SpokenCommand command) {}
    private record VoiceActivity(long receivedAt, double rangeSquared) {}
    private record SpeakingPlayer(ServerPlayer player, double rangeSquared) {}
    private record ManagedMob(Mob mob, UUID target, Navigation navigation) {}
    private record PendingOrder(MinecraftServer server, Order order, Mob mob) {}
}
