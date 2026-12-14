# Worldshell Hivemind

Worldshell Hivemind runs as a separate Python process next to a Minecraft Java Edition server. The server bridge publishes world snapshots to a shared folder. Python evaluates [policy.toml](policy.toml) and writes its orders back. The bridge checks each order against the live world and dispatches a Worldshell command as the server console.

## Set up the server bridge

### Fabric 26.4

1. Install Fabric Loader 0.20.1 or newer for **Minecraft Java Edition 26.4** and run the server with Java 25. Put Fabric API for 26.4 (0.169.3+26.4 or newer) in the server's `mods` directory. [Fabric 26.4 release guide](https://fabricmc.net/2026/12/08/264.html) · [Fabric API 0.169.3+26.4 JAR](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/0.169.3+26.4/fabric-api-0.169.3+26.4.jar)
2. Copy `fabric-bridge/build/libs/worldshell-fabric-0.1.0.jar` into the server's `mods` directory and start or restart Fabric. The mod runs on the dedicated server. To rebuild the JAR from source, use JDK 25 and Gradle 9.8.0.

   ```powershell
   gradle -p fabric-bridge build
   ```

3. Use the server's `config/worldshell` directory as the agent's bridge folder. The Fabric mod logs that location on startup. To keep the bridge ticking with zero players online, set `pause-when-empty-seconds=-1` in the server's `server.properties`.

Install Simple Voice Chat for **Fabric 26.4** in the server's `mods` folder and in the target player's Minecraft client to enable hearing. Worldshell uses recent proximity speech activity and the voice chat server's distance settings, including whisper distance. [Simple Voice Chat setup](https://modrepo.de/minecraft/voicechat/wiki/installation) | [Server voice settings](https://modrepo.de/minecraft/voicechat/wiki/server_config)

For spoken movement commands, extract the [small English Vosk model](https://alphacephei.com/vosk/models) into `config/worldshell/vosk-model-small-en-us-0.15` in the server directory. Start the server and the Python agent. The configured target can then say **“coordinates X one hundred twenty, Y sixty four, Z minus thirty”** in proximity voice chat. For unambiguous commands, you can also say three numbers directly after **“coordinates”**. Use **X**, **Y**, and **Z** to mark the boundaries between longer numbers.

The spoken destination has priority over emergency, targeting, hearing, and patrol. Loaded tagged mobs in the speaker's dimension navigate to the requested point. Each new spoken command replaces the previous one. Run `worldshell coordinates clear` in the server console to return to the regular policy. Recognition runs locally on the server without saving audio.

The configured speaker can also use these short commands in proximity voice chat.

| Say | What the tagged mobs do |
| --- | --- |
| **Follow** or **follow me** | Follow the speaker in the current dimension until another command. |
| **Stop** | Hold their current positions. |
| **Turn around** | Turn 180 degrees and hold position. |
| **Move forward**, **move backward**, **move left**, or **move right** | Pathfind roughly four blocks in that direction relative to each mob's facing. |
| **Explode** | Detonate and remove the currently loaded tagged mobs in the speaker's dimension. The blasts can damage nearby entities while leaving blocks intact. |

Operators can run `/hivemind test` to summon two tagged sheep at their location or `/hivemind end` to remove all loaded non-player entities tagged `worldshell` across dimensions and clear the active spoken order. From the server console, omit the slash. The cleanup includes entities tagged by hand.

### Paper 1.21.11

1. Build the Paper plugin with JDK 21 and Maven. [Paper setup](https://docs.papermc.io/paper/getting-started/) · [Maven installation](https://maven.apache.org/install.html)

   ```powershell
   mvn -f bridge/pom.xml package
   ```

2. Copy `bridge/target/worldshell-bridge-0.1.0.jar` into the server's `plugins` directory and start or restart Paper. Use `plugins/WorldshellBridge` as the bridge folder.

## Run the Python agent

Use Python 3.11 or newer and run the Python commands from this project folder. The agent uses the Python standard library by default. Run the server and agent under the same OS account or grant both accounts read and write access to the bridge folder and files.

1. Set `target_player` in [policy.toml](policy.toml) to the player's Java username. This names the authorized speaker for voice commands and the target for any enabled tracking features. Add the `worldshell` scoreboard tag to each mob you want to manage. For example, run this in the server console to tag the nearest husk to the console's execution position.

   ```text
   tag @e[type=minecraft:husk,sort=nearest,limit=1] add worldshell
   ```

2. Check the connection, then start one agent for this bridge folder. Replace the example Fabric path with your bridge folder.

   ```powershell
   python -m worldshell --bridge "C:\Minecraft\config\worldshell" --check
   python -m worldshell --bridge "C:\Minecraft\config\worldshell"
   ```

   Use `--dry-run` to preview orders without dispatching them. Restart the agent after editing the policy. The server console command `worldshell status` reports the latest batch and active assignments. The bridge's `snapshot.json` shows per-mob navigation status and the results of the latest batch.

## Enable or disable features

The [features] table in policy.toml sets each behavior. This setup enables spoken commands only.

| Setting | Behavior |
| --- | --- |
| `voice_commands` | Accept spoken orders from `target_player`. |
| `emergency` | Accept emergency destinations from the server console. |
| `visual_targeting` | Assign mobs to pursue the configured player on direct sight. |
| `proximity_hearing` | Investigate the configured player's voice after four seconds without sight. |
| `patrol` | Patrol around the last confirmed sighting. |

Set each switch to `true` or `false` and restart the Python agent to apply it. Patrol and proximity hearing still use sightings when enabled. On Fabric, voice-only mode uses player identity to authorize the speaker and suppresses native targeting by tagged mobs while the agent is connected.

## Decisions

- **Emergency.** Set an emergency from the server console with `worldshell emergency set minecraft:overworld 120 64 -35`. Use a loaded dimension's namespaced key and block coordinates. Tagged mobs in that dimension navigate toward the point. Targeting and patrol are suspended until you run `worldshell emergency clear` or restart the server.
- **Target.** A tagged mob can be assigned the configured survival or adventure player when the player is in the same world, within 48 blocks, and in the mob's line of sight. Its existing AI and goals determine whether it attacks or follows.
- **Sound.** After four seconds without direct sight of the configured target, a tagged mob that hears their proximity voice chat investigates the speaker's chunk ahead of its usual patrol. Visual confirmation and emergency orders take priority. The bridge uses speech activity in the same dimension, so walls can block sight without blocking hearing. Group-only speech is excluded. The agent records hearing activity and the chosen chunk in LangSmith without collecting audio.
- **Patrol.** Mobs without a visible target search nearby chunks in the last sighting's world. The policy scores the last-seen chunk, favors the direction of recent movement and frequently observed chunks, and subtracts a distance cost. Fixed tie breaks, stable mob IDs, and timed rotations make assignments repeatable. A visit counts when a sighting first enters a chunk. Sightings and visits are held in memory and reset when the agent or bridge restarts.

Patrol routes lead to the surface near the chunk center. Mobs use Minecraft's native pathfinder, so terrain, mob abilities, and loaded chunks determine where they can walk. When an assignment ends or the agent stops refreshing it, the bridge releases it and the mob resumes its own AI. Custom mobs must use Minecraft's mob goals, targets, and navigation to follow these orders.

## Monitor decisions in LangSmith

1. Install the tracing SDK from the Worldshell folder.

   ```powershell
   python -m pip install -r requirements-tracing.txt
   ```

2. Open [worldshell/langsmith_local.py](worldshell/langsmith_local.py) and paste your full token between the quotes on the `LANGSMITH_API_KEY` line. That file is ignored by Git. If it is missing in a fresh checkout, create it with `LANGSMITH_API_KEY = ""` and fill in the value. A token in this file selects its local LangSmith settings. Otherwise Worldshell reads `LANGSMITH_API_KEY` and the related settings from the environment. [LangSmith API keys](https://docs.langchain.com/langsmith/create-account-api-key)
3. The default destination is `worldshellhivemind-manager` in **Local** on LangSmith GCP US. If you use another region, set `LANGSMITH_ENDPOINT` in the same file. To select a workspace explicitly, copy its **Workspace ID** from **Settings > General** to `LANGSMITH_WORKSPACE_ID`. If the agent is missing, register an external agent with the identifier `worldshellhivemind-manager` in that workspace. [Regional endpoints](https://kb.langchain.com/articles/6271700631-pointing-the-langsmith-sdk-and-cli-at-a-non-us-regional-endpoint) | [Register an external agent](https://docs.langchain.com/langsmith/create-an-agent)
4. Run your usual bridge command. Open **Worldshell Hivemind Manager > Tracing > Local** and select a **Worldshell decision** trace. It contains the policy reasons, the bridge dispatch result, and any acknowledgement from the previous snapshot.

The first valid snapshot produces a trace even when the agent logs `Orders: []`. After that, traces follow changes in assignments, policy outcomes, dispatch, or bridge results. Use `--trace-all` to trace every processed snapshot. Player usernames, player UUIDs, exact player positions, and local paths stay on the machine.

Run `python -m worldshell --check-tracing` to verify that the configured token can read the agent and environment. This check sends no traces. Set `LANGSMITH_TRACING=false` in PowerShell to turn tracing off.

### Check an idle startup

The startup log reports the number of eligible players and controlled mobs. `Orders: []` means this snapshot produced an empty order batch. The terminal logs an order batch when its contents change. For a player-targeting test, set `target_player` in `policy.toml`, tag a loaded AI mob with `worldshell`, and have the target player in Survival or Adventure within 48 blocks and in sight of the mob. Restart the Python agent after changing the policy.

Run the Python tests with `python -m unittest discover -s tests -v`.
