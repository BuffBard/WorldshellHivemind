package worldshell.fabric;

import com.google.gson.JsonParser;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.vosk.Model;
import org.vosk.Recognizer;
import worldshell.fabric.WorldshellFabric.VoicePermission;

final class CoordinateRecognition implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("Worldshell");
    private static final String GRAMMAR = """
            ["coordinates x y z ex why zee zed next comma minus negative zero one two three four
            five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen
            nineteen twenty thirty forty fifty sixty seventy eighty ninety hundred thousand million and",
            "follow","follow me","stop","turn around","move forward","move forwards","move backward","move backwards",
            "move left","move right","explode","[unk]"]
            """.replace("\n", " ");
    private static final long MAX_UTTERANCE = TimeUnit.SECONDS.toNanos(15);

    private final ArrayBlockingQueue<Frame> audio = new ArrayBlockingQueue<>(150);
    private final Thread worker;

    CoordinateRecognition(Path model, VoicechatServerApi voicechat) {
        worker = new Thread(() -> readAudio(model, voicechat), "Worldshell speech recognition");
        worker.setDaemon(true);
        worker.start();
    }

    void offer(VoicePermission permission, byte[] opus) {
        if (worker.isAlive() && audio.remainingCapacity() > 0) {
            audio.offer(new Frame(permission, opus.clone()));
        }
    }

    @Override
    public void close() {
        worker.interrupt();
        audio.clear();
    }

    private void readAudio(Path modelPath, VoicechatServerApi voicechat) {
        try (Model model = new Model(modelPath.toString()); Recognizer recognizer = new Recognizer(model, 48_000, GRAMMAR)) {
            var decoder = voicechat.createDecoder();
            try {
                LOGGER.info("Worldshell offline voice commands are ready");
                VoicePermission active = null;
                long beganAt = 0;
                while (!Thread.currentThread().isInterrupted()) {
                    Frame frame = audio.poll(600, TimeUnit.MILLISECONDS);
                    if (frame == null || frame.data().length == 0) {
                        if (active != null && (frame == null || active == frame.permission())) {
                            publish(active, recognizer.getFinalResult());
                            recognizer.reset();
                            decoder.resetState();
                            active = null;
                        }
                        continue;
                    }
                    if (frame.permission() != WorldshellFabric.voicePermission(frame.permission().player())) {
                        continue;
                    }
                    if (active != frame.permission()) {
                        recognizer.reset();
                        decoder.resetState();
                        active = frame.permission();
                        beganAt = System.nanoTime();
                    }
                    short[] pcm = decoder.decode(frame.data());
                    if (recognizer.acceptWaveForm(pcm, pcm.length)) {
                        publish(active, recognizer.getResult());
                        beganAt = System.nanoTime();
                    } else if (System.nanoTime() - beganAt > MAX_UTTERANCE) {
                        recognizer.reset();
                        decoder.resetState();
                        active = null;
                    }
                }
            } finally {
                decoder.close();
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | LinkageError error) {
            LOGGER.warn("Worldshell speech recognition stopped", error);
        } finally {
            audio.clear();
        }
    }

    private static void publish(VoicePermission speaker, String result) {
        String text = JsonParser.parseString(result).getAsJsonObject().get("text").getAsString();
        SpokenCommand command = SpokenCommand.parse(text);
        if (command != null) {
            WorldshellFabric.submitSpokenOrder(speaker, command);
        }
    }

    private record Frame(VoicePermission permission, byte[] data) {}
}
