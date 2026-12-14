package worldshell.fabric;

import java.util.Locale;

record SpokenCommand(Action action, SpokenCoordinates coordinates) {
    static SpokenCommand parse(String transcript) {
        String text = transcript.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        Action action = switch (text) {
            case "follow", "follow me" -> Action.FOLLOW;
            case "stop" -> Action.STOP;
            case "turn around" -> Action.TURN_AROUND;
            case "move forward", "move forwards" -> Action.MOVE_FORWARD;
            case "move backward", "move backwards" -> Action.MOVE_BACKWARD;
            case "move left" -> Action.MOVE_LEFT;
            case "move right" -> Action.MOVE_RIGHT;
            case "explode" -> Action.EXPLODE;
            default -> null;
        };
        if (action != null) {
            return new SpokenCommand(action, null);
        }
        SpokenCoordinates coordinates = SpokenCoordinates.parse(text);
        return coordinates == null ? null : new SpokenCommand(Action.COORDINATES, coordinates);
    }

    enum Action {
        COORDINATES, FOLLOW, STOP, TURN_AROUND, MOVE_FORWARD, MOVE_BACKWARD, MOVE_LEFT, MOVE_RIGHT, EXPLODE;

        String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
