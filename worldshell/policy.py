from collections import Counter
from dataclasses import dataclass, fields
from math import floor
from pathlib import Path
import re
import tomllib


SOUND_PRIORITY_DELAY_MS = 4_000


@dataclass(frozen=True)
class Features:
    voice_commands: bool = True
    emergency: bool = True
    visual_targeting: bool = True
    proximity_hearing: bool = True
    patrol: bool = True

    @property
    def uses_sight(self):
        return self.visual_targeting or self.proximity_hearing or self.patrol


@dataclass(frozen=True)
class Policy:
    target_player: str
    patrol_radius_chunks: int
    last_seen_lifetime: int
    patrol_hold: int
    last_seen_bonus: int
    heading_weight: int
    visit_weight: int
    distance_weight: int
    features: Features = Features()

    @classmethod
    def load(cls, path):
        with Path(path).open("rb") as file:
            settings = tomllib.load(file)
        feature_settings = settings.pop("features", {})
        feature_names = {field.name for field in fields(Features)}
        if not isinstance(feature_settings, dict) or feature_settings.keys() - feature_names:
            raise ValueError("Invalid policy features table")
        for key, enabled in feature_settings.items():
            if type(enabled) is not bool:
                raise ValueError(f"features.{key} must be true or false")
        expected = {field.name for field in fields(cls)} - {"features"}
        if settings.keys() != expected:
            raise ValueError(f"Invalid policy keys: {', '.join(sorted(settings.keys() ^ expected))}")
        name = settings["target_player"]
        if not isinstance(name, str) or (name and not re.fullmatch(r"[A-Za-z0-9_]{1,16}", name)):
            raise ValueError("target_player must be a Java username or an empty string")
        for key in sorted(expected - {"target_player"}):
            value = settings[key]
            if type(value) is not int or value < 0:
                raise ValueError(f"{key} must be a nonnegative integer")
        if not 1 <= settings["patrol_radius_chunks"] <= 8:
            raise ValueError("patrol_radius_chunks must be between 1 and 8")
        if not settings["last_seen_lifetime"] or not settings["patrol_hold"]:
            raise ValueError("last_seen_lifetime and patrol_hold must be positive")
        return cls(**settings, features=Features(**feature_settings))


@dataclass(frozen=True)
class Position:
    world: str
    x: float
    z: float

    @property
    def chunk(self):
        return self.world, floor(self.x / 16), floor(self.z / 16)


@dataclass(frozen=True)
class Sighting:
    position: Position
    sequence: int
    heading: tuple[int, int]


class Hivemind:
    def __init__(self, policy):
        self.policy = policy
        self.session = None
        self.player_id = None
        self.last_visual_ms = None
        self.sighting = None
        self.visits = Counter()
        self.patrol_key = None
        self.patrol_started = 0
        self.patrol_scores = {}

    def decide(self, snapshot, *, report=None):
        session = snapshot["session"]
        if self.session != session:
            self.session = session
            self.reset_memory()

        sequence = snapshot["sequence"]
        features = self.policy.features
        mobs = sorted(snapshot["mobs"], key=lambda mob: mob["id"])
        target_name = self.policy.target_player.casefold()
        target = next(
            (
                player for player in snapshot["players"]
                if player["name"].casefold() == target_name
            ),
            None,
        )
        visible = set()
        audible = set()
        sound_chunk = None
        milliseconds_without_sight = None
        if target is not None:
            if self.player_id != target["id"]:
                self.reset_memory()
                self.player_id = target["id"]
        if target is not None and features.uses_sight:
            visible = {mob["id"] for mob in mobs if self.can_see(mob, target)}
            published_at = snapshot["publishedAt"]
            if self.last_visual_ms is None or visible or published_at < self.last_visual_ms:
                self.last_visual_ms = published_at
            milliseconds_without_sight = published_at - self.last_visual_ms
            if visible and features.patrol:
                self.observe(target, sequence)
        if target is not None and features.proximity_hearing:
            audible = {
                mob["id"] for mob in mobs
                if mob["world"] == target["world"] and target["id"] in mob.get("audible", ())
            }
            if audible and milliseconds_without_sight >= SOUND_PRIORITY_DELAY_MS:
                _, x, z = Position(target["world"], target["x"], target["z"]).chunk
                if -1_875_000 <= x < 1_875_000 and -1_875_000 <= z < 1_875_000:
                    sound_chunk = (x, z)

        sighting = self.sighting
        sighting_status = "missing"
        if sighting is not None:
            age = sequence - sighting.sequence
            sighting_status = "expired" if age > self.policy.last_seen_lifetime else "fresh"
        if report is not None:
            report["target_available"] = target is not None
            report["mobs_with_line_of_sight"] = len(visible)
            report["sighting_status"] = sighting_status
            report["mobs_that_hear_target"] = len(audible)
            report["milliseconds_without_sight"] = milliseconds_without_sight
            if sighting is not None:
                world, x, z = sighting.position.chunk
                report["last_sighting"] = {
                    "world": world, "chunk": [x, z], "heading_xz": list(sighting.heading),
                    "age_snapshots": age,
                }
            report["decisions"] = []

        emergency = snapshot["emergency"] if features.emergency else None
        coordinates = snapshot.get("coordinateDestination") if features.voice_commands else None
        voice_command = snapshot.get("voiceCommand") if features.voice_commands else None
        recipients = None if voice_command is None else voice_command.get("recipients")
        if recipients is not None:
            recipients = set(recipients)
        if coordinates is not None or voice_command is not None or emergency is not None or not features.patrol:
            self.patrol_key = None
            candidates = []
        else:
            candidates = self.patrol_chunks(sequence)

        orders = []
        patrol_count = 0
        for mob in mobs:
            mob_id, world = mob["id"], mob["world"]
            order = None
            investigating_sound = sound_chunk is not None and mob_id in audible
            if coordinates is not None:
                if world == coordinates["world"]:
                    order = {"mob": mob_id, "action": "coordinates"}
                    reason = "Spoken coordinate destination takes priority"
                else:
                    reason = "Spoken coordinate destination is in a different world"
            elif voice_command is not None:
                if world == voice_command["world"] and (recipients is None or mob_id in recipients):
                    order = {"mob": mob_id, "action": voice_command["action"]}
                    reason = "Spoken command takes priority"
                else:
                    reason = "Spoken command is assigned to other mobs"
            elif emergency is not None:
                if world == emergency["world"]:
                    order = {"mob": mob_id, "action": "emergency"}
                    reason = "Emergency takes priority in this world"
                else:
                    reason = "Emergency is in a different world"
            elif features.visual_targeting and mob_id in visible:
                order = {"mob": mob_id, "action": "target", "player": target["id"]}
                reason = "Configured player is in this mob's line of sight"
            elif investigating_sound:
                x, z = sound_chunk
                order = {"mob": mob_id, "action": "patrol", "world": world, "chunkX": x, "chunkZ": z}
                reason = "Configured player is audible after four seconds without direct sight"
            elif candidates and world == sighting.position.world:
                x, z = candidates[patrol_count % len(candidates)]
                order = {
                    "mob": mob_id, "action": "patrol", "world": world,
                    "chunkX": x, "chunkZ": z,
                }
                reason = "Player out of sight. Chunk chosen from the ranked patrol rotation"
                patrol_count += 1
            elif not features.patrol:
                reason = "Waiting for a command" if features.voice_commands else "No enabled rule calls for an order"
            elif sighting_status == "missing":
                reason = "No confirmed sighting to patrol"
            elif sighting_status == "expired":
                reason = "Last sighting expired"
            elif world != sighting.position.world:
                reason = "Last sighting is in a different world"
            else:
                reason = "No patrol chunks within world bounds"

            if order is not None:
                orders.append(order)
            if report is not None:
                action = "idle" if order is None else order["action"]
                decision = {"mob": mob_id, "world": world, "action": action, "reason": reason}
                if action == "patrol":
                    decision["chunk"] = [x, z]
                    if investigating_sound:
                        decision["action"] = "investigate_sound"
                    else:
                        decision["score"] = self.patrol_scores[(x, z)].copy()
                report["decisions"].append(decision)
        if report is not None and candidates:
            report["patrol_candidate_count"] = len(candidates)
            report["patrol_rotation_start_rank"] = self.patrol_scores[candidates[0]]["rank"]
        return orders

    def reset_memory(self):
        self.player_id = None
        self.last_visual_ms = None
        self.sighting = None
        self.visits.clear()
        self.patrol_key = None
        self.patrol_scores.clear()

    @staticmethod
    def can_see(mob, player):
        return mob["world"] == player["world"] and player["id"] in mob["visible"]

    def observe(self, target, sequence):
        position = Position(target["world"], target["x"], target["z"])
        previous = self.sighting
        if previous is not None and sequence <= previous.sequence:
            return
        heading = (0, 0)
        if (previous is not None and previous.position.world == position.world
                and sequence == previous.sequence + 1):
            dx, dz = position.x - previous.position.x, position.z - previous.position.z
            heading = previous.heading
            if max(abs(dx), abs(dz)) >= 0.25:
                heading = tuple(
                    (1 if offset > 0 else -1) if abs(offset) >= 0.25 else 0
                    for offset in (dx, dz)
                )
        chunk = position.chunk
        if previous is None or previous.position.chunk != chunk:
            self.visits[chunk] += 1
            self.patrol_scores.clear()
        self.sighting = Sighting(position, sequence, heading)

    def patrol_chunks(self, sequence, *, scores=None):
        sighting = self.sighting
        if sighting is None or sequence - sighting.sequence > self.policy.last_seen_lifetime:
            self.patrol_key = None
            return []

        key = (sighting.position.chunk, sighting.heading)
        if self.patrol_key != key:
            self.patrol_key = key
            self.patrol_started = sequence
            self.patrol_scores.clear()

        if not self.patrol_scores:
            self.patrol_scores = self._rank_patrol(*key)

        chunks = list(self.patrol_scores)
        if scores is not None:
            for chunk in sorted(chunks):
                scores[chunk] = self.patrol_scores[chunk].copy()
        if not chunks:
            return []
        offset = ((sequence - self.patrol_started) // self.policy.patrol_hold) % len(chunks)
        return chunks[offset:] + chunks[:offset]

    def _rank_patrol(self, center, heading):
        world, center_x, center_z = center
        heading_x, heading_z = heading
        radius = self.policy.patrol_radius_chunks
        ranked = []
        scores = {}
        for x in range(max(-1_875_000, center_x - radius), min(1_875_000, center_x + radius + 1)):
            for z in range(max(-1_875_000, center_z - radius), min(1_875_000, center_z + radius + 1)):
                dx, dz = x - center_x, z - center_z
                distance = abs(dx) + abs(dz)
                visits = self.visits[(world, x, z)]
                last_seen_bonus = self.policy.last_seen_bonus if distance == 0 else 0
                heading_bias = self.policy.heading_weight * (dx * heading_x + dz * heading_z)
                visit_bonus = self.policy.visit_weight * visits
                distance_cost = self.policy.distance_weight * distance
                score = last_seen_bonus + heading_bias + visit_bonus - distance_cost
                ranked.append((-score, distance, x, z))
                scores[(x, z)] = {
                    "total": score, "observed_visits": visits, "last_seen_bonus": last_seen_bonus,
                    "heading_bias": heading_bias, "visit_bonus": visit_bonus,
                    "distance_cost": distance_cost,
                }
        ordered_scores = {}
        for rank, (_, _, x, z) in enumerate(sorted(ranked), start=1):
            details = scores[(x, z)]
            details["rank"] = rank
            ordered_scores[(x, z)] = details
        return ordered_scores

