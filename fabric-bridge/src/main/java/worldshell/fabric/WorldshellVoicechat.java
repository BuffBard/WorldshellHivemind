package worldshell.fabric;

import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;
import java.nio.file.Files;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;

public final class WorldshellVoicechat implements VoicechatPlugin {
    private volatile CoordinateRecognition recognition;

    @Override
    public String getPluginId() {
        return "worldshell_fabric";
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(MicrophonePacketEvent.class, this::onMicrophone, Integer.MIN_VALUE);
        registration.registerEvent(VoicechatServerStartedEvent.class, event -> {
            var model = FabricLoader.getInstance().getConfigDir().resolve("worldshell/vosk-model-small-en-us-0.15");
            if (Files.isDirectory(model)) {
                recognition = new CoordinateRecognition(model, event.getVoicechat());
            } else {
                LoggerFactory.getLogger("Worldshell").info("Worldshell speech model is missing at {}", model);
            }
        });
        registration.registerEvent(VoicechatServerStoppedEvent.class, event -> {
            var listener = recognition;
            recognition = null;
            if (listener != null) {
                listener.close();
            }
        });
    }

    private void onMicrophone(MicrophonePacketEvent event) {
        var sender = event.getSenderConnection();
        if (event.isCancelled() || sender == null || sender.isDisabled()) {
            return;
        }
        Group group = sender.getGroup();
        if (group != null && group.getType() != Group.Type.OPEN) {
            return;
        }
        var packet = event.getPacket();
        var player = sender.getPlayer().getUuid();
        var opus = packet.getOpusEncodedData();
        var listener = recognition;
        var permission = WorldshellFabric.voicePermission(player);
        if (listener != null && permission != null) {
            listener.offer(permission, opus);
        }
        if (opus.length == 0) {
            return;
        }
        var voicechat = event.getVoicechat();
        double range = packet.isWhispering()
                ? voicechat.getServerConfig().getDouble("whisper_distance", 24)
                : voicechat.getVoiceChatDistance();
        double broadcastRange = voicechat.getBroadcastRange();
        if (broadcastRange >= 0) {
            range = Math.min(range, broadcastRange);
        }
        if (range > 0 && Double.isFinite(range)) {
            WorldshellFabric.noteVoice(player, range);
        }
    }
}
