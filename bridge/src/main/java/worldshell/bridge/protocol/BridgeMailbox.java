package worldshell.bridge.protocol;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

public final class BridgeMailbox implements AutoCloseable {
    private static final int PROTOCOL = 1;
    private static final int ORDER_LEASE = 4;
    private static final int MAX_CHUNK_COORDINATE = 1_875_000;
    private static final long MAX_ORDER_BYTES = 1_048_576;
    private static final Pattern WORLD_KEY = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/_.-]+");
    private final Gson gson = new GsonBuilder().serializeNulls().create();
    private final String session = UUID.randomUUID().toString();
    private final Path snapshotFile;
    private final Path temporarySnapshot;
    private final Path ordersFile;
    private long sequence;
    private long appliedSequence;
    private long appliedAt;

    public BridgeMailbox(Path folder) throws IOException {
        Files.createDirectories(folder);
        snapshotFile = folder.resolve("snapshot.json");
        temporarySnapshot = folder.resolve(".snapshot.tmp");
        ordersFile = folder.resolve("orders.json");
    }

    public long sequence() {
        return sequence;
    }

    public long appliedSequence() {
        return appliedSequence;
    }

    public boolean leaseExpired() {
        return sequence - appliedAt >= ORDER_LEASE;
    }

    public Batch read(long emergencyRevision) throws IOException {
        if (!Files.isRegularFile(ordersFile) || Files.size(ordersFile) > MAX_ORDER_BYTES) {
            return null;
        }
        Batch batch = gson.fromJson(Files.readString(ordersFile), Batch.class);
        if (batch == null || batch.protocol != PROTOCOL || !session.equals(batch.session)
                || batch.sequence <= appliedSequence || batch.sequence > sequence
                || sequence - batch.sequence >= ORDER_LEASE
                || batch.emergencyRevision != emergencyRevision || batch.orders == null) {
            return null;
        }
        Set<UUID> mobs = new HashSet<>();
        for (Order order : batch.orders) {
            if (!validOrder(order) || !mobs.add(order.mob)) {
                return null;
            }
        }
        return batch;
    }

    public void markApplied(Batch batch) {
        appliedSequence = batch.sequence;
        appliedAt = sequence;
    }

    public void publish(long emergencyRevision, Destination emergency, List<PlayerObservation> players,
                        List<MobObservation> mobs, Map<UUID, String> results) throws IOException {
        publish(emergencyRevision, emergency, null, null, players, mobs, results);
    }

    public void publish(long emergencyRevision, Destination emergency, Destination coordinateDestination,
                        VoiceCommand voiceCommand, List<PlayerObservation> players, List<MobObservation> mobs, Map<UUID, String> results) throws IOException {
        Snapshot snapshot = new Snapshot(PROTOCOL, session, ++sequence, System.currentTimeMillis(),
                emergencyRevision, emergency, coordinateDestination, voiceCommand, players, mobs, appliedSequence, results);
        Files.writeString(temporarySnapshot, gson.toJson(snapshot));
        Files.move(temporarySnapshot, snapshotFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public void close() throws IOException {
        Files.deleteIfExists(snapshotFile);
        Files.deleteIfExists(temporarySnapshot);
    }

    private static boolean validOrder(Order order) {
        if (order == null || order.mob == null || order.action == null) {
            return false;
        }
        return switch (order.action) {
            case "target" -> order.player != null;
            case "patrol" -> order.world != null && WORLD_KEY.matcher(order.world).matches()
                    && validChunk(order.chunkX) && validChunk(order.chunkZ);
            case "emergency", "coordinates", "follow", "stop", "turn_around", "move_forward", "move_backward",
                    "move_left", "move_right", "explode" -> true;
            default -> false;
        };
    }

    private static boolean validChunk(Integer value) {
        return value != null && value >= -MAX_CHUNK_COORDINATE && value < MAX_CHUNK_COORDINATE;
    }

    public record Batch(int protocol, String session, long sequence, long emergencyRevision, List<Order> orders,
                        UUID voiceTarget, FeatureSettings features) {}
    public record Order(UUID mob, String action, UUID player, String world, Integer chunkX, Integer chunkZ) {}
    public record PlayerObservation(UUID id, String name, String world, Double x, Double z) {}
    public record FeatureSettings(
            @SerializedName("voice_commands") boolean voiceCommands,
            boolean emergency,
            @SerializedName("visual_targeting") boolean visualTargeting,
            @SerializedName("proximity_hearing") boolean proximityHearing,
            boolean patrol) {
        public static final FeatureSettings ALL = new FeatureSettings(true, true, true, true, true);
        public static final FeatureSettings NONE = new FeatureSettings(false, false, false, false, false);

        public boolean usesSight() {
            return visualTargeting || proximityHearing || patrol;
        }

        public boolean voiceOnly() {
            return voiceCommands && !usesSight() && !emergency;
        }
    }
    public record MobObservation(UUID id, String world, double x, double z, List<UUID> visible,
                                 String navigation, List<UUID> audible) {
        public MobObservation(UUID id, String world, double x, double z, List<UUID> visible, String navigation) {
            this(id, world, x, z, visible, navigation, List.of());
        }
    }
    public record Destination(String world, double x, double y, double z) {}
    public record VoiceCommand(String action, String world, List<UUID> recipients) {}
    private record Snapshot(int protocol, String session, long sequence, long publishedAt, long emergencyRevision,
                            Destination emergency, Destination coordinateDestination, VoiceCommand voiceCommand,
                            List<PlayerObservation> players, List<MobObservation> mobs,
                            long appliedSequence, Map<UUID, String> results) {}
}
