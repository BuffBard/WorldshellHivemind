from dataclasses import replace
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from worldshell.__main__ import process_snapshot, read_snapshot, write_orders
from worldshell.policy import Features, Hivemind, Policy
from worldshell.tracing import LangSmithTrace


POLICY = Path(__file__).resolve().parents[1] / "policy.toml"
WORLD = "minecraft:overworld"
NETHER = "minecraft:the_nether"


def mob(identifier, *, visible=(), world=WORLD):
    return {"id": identifier, "world": world, "visible": visible}


def snapshot(sequence, *, mobs=(), x=0.0, z=0.0, emergency=None, session="first"):
    return {
        "protocol": 1,
        "publishedAt": time.time_ns() // 1_000_000,
        "session": session,
        "sequence": sequence,
        "emergencyRevision": 0,
        "emergency": emergency,
        "appliedSequence": max(0, sequence - 1),
        "results": {},
        "players": [{"name": "Scout", "id": "scout-id", "world": WORLD, "x": x, "z": z}],
        "mobs": mobs,
    }


class PolicyTests(unittest.TestCase):
    def setUp(self):
        self.policy = replace(Policy.load(POLICY), target_player="scout", features=Features())

    def test_emergency_overrides_visible_target_and_stays_in_world(self):
        agent = Hivemind(self.policy)
        mobs = [mob("a", visible=("scout-id",)), mob("b", world=NETHER)]
        self.assertEqual(
            agent.decide(snapshot(1, mobs=mobs, emergency={"world": NETHER})),
            [{"mob": "b", "action": "emergency"}],
        )
        self.assertEqual(
            agent.decide(snapshot(2, mobs=mobs)),
            [{"mob": "a", "action": "target", "player": "scout-id"}],
        )

    def test_patrol_uses_only_sightings_and_spreads_mobs_deterministically(self):
        mobs = [mob("b"), mob("a"), mob("c", world=NETHER)]
        first, second = Hivemind(self.policy), Hivemind(self.policy)
        for agent in (first, second):
            self.assertEqual(agent.decide(snapshot(1, mobs=mobs)), [])
            seen = [mob("a", visible=("scout-id",))]
            agent.decide(snapshot(2, mobs=seen, x=-2, z=-1))
            agent.decide(snapshot(3, mobs=seen, x=-1, z=-1))
        orders = first.decide(snapshot(4, mobs=mobs, x=100, z=200))
        self.assertEqual(orders, second.decide(snapshot(4, mobs=list(reversed(mobs)))))
        self.assertEqual([order["mob"] for order in orders], ["a", "b"])
        self.assertEqual([order["action"] for order in orders], ["patrol", "patrol"])
        self.assertEqual((orders[0]["chunkX"], orders[0]["chunkZ"]), (-1, -1))
        self.assertGreaterEqual(orders[1]["chunkX"], 0)
        self.assertEqual(first.sighting.heading, (1, 0))
        self.assertEqual(first.visits[(WORLD, -1, -1)], 1)

    def test_repeated_visits_rank_a_chunk_and_expired_sightings_release_it(self):
        policy = replace(self.policy, last_seen_bonus=0, heading_weight=0, distance_weight=0)
        agent = Hivemind(policy)
        seen = [mob("a", visible=("scout-id",))]
        for sequence, x in enumerate((1, 2, 17, 1, 17, 1, 33), start=1):
            agent.decide(snapshot(sequence, mobs=seen, x=x))
        self.assertEqual(agent.visits[(WORLD, 0, 0)], 3)
        order, = agent.decide(snapshot(8, mobs=[mob("a")]))
        self.assertEqual((order["chunkX"], order["chunkZ"]), (0, 0))
        expired = snapshot(8 + policy.last_seen_lifetime, mobs=[mob("a")])
        self.assertEqual(agent.decide(expired), [])

    def test_voice_only_uses_speaker_identity_without_tracking_players(self):
        features = Features(emergency=False, visual_targeting=False, proximity_hearing=False, patrol=False)
        agent = Hivemind(replace(self.policy, features=features))
        controlled = mob("a", visible=("scout-id",))
        controlled["audible"] = ["scout-id"]
        frame = snapshot(1, mobs=[controlled], emergency={"world": WORLD})
        frame["players"][0].update(x=None, z=None)
        self.assertEqual(agent.decide(frame), [])
        self.assertIsNone(agent.sighting)
        self.assertFalse(agent.visits)
        self.assertEqual(agent.player_id, "scout-id")

        frame["coordinateDestination"] = {"world": WORLD, "x": 120, "y": 64, "z": -30}
        with TemporaryDirectory() as folder:
            bridge = Path(folder)
            self.assertEqual(process_snapshot(bridge, agent, False, frame, None),
                             [{"mob": "a", "action": "coordinates"}])
            batch = json.loads((bridge / "orders.json").read_text(encoding="utf-8"))
        self.assertEqual(batch["voiceTarget"], "scout-id")
        self.assertEqual(batch["features"], {
            "voice_commands": True, "emergency": False, "visual_targeting": False,
            "proximity_hearing": False, "patrol": False,
        })

    def test_disabling_voice_commands_ignores_a_spoken_destination(self):
        agent = Hivemind(replace(self.policy, features=Features(voice_commands=False)))
        frame = snapshot(1, mobs=[mob("a", visible=("scout-id",))])
        frame["coordinateDestination"] = {"world": WORLD, "x": 120, "y": 64, "z": -30}
        with TemporaryDirectory() as folder:
            bridge = Path(folder)
            self.assertEqual(process_snapshot(bridge, agent, False, frame, None),
                             [{"mob": "a", "action": "target", "player": "scout-id"}])
            batch = json.loads((bridge / "orders.json").read_text(encoding="utf-8"))
        self.assertNotIn("voiceTarget", batch)

    def test_spoken_movement_overrides_tracking_and_limits_one_shot_recipients(self):
        agent = Hivemind(self.policy)
        frame = snapshot(1, mobs=[mob("a", visible=("scout-id",)), mob("b"), mob("nether", world=NETHER)],
                         emergency={"world": WORLD})
        for action in ("follow", "stop", "turn_around", "move_forward", "move_backward", "move_left", "move_right", "explode"):
            with self.subTest(action=action):
                recipients = None if action in {"follow", "stop"} else ["a"]
                frame["voiceCommand"] = {"action": action, "world": WORLD, "recipients": recipients}
                expected = [{"mob": "a", "action": action}]
                if recipients is None:
                    expected.append({"mob": "b", "action": action})
                self.assertEqual(agent.decide(frame), expected)

    def test_spoken_coordinates_override_emergency_visual_and_audible_orders(self):
        agent = Hivemind(self.policy)
        seeing = mob("a", visible=("scout-id",))
        hearing = mob("b")
        hearing["audible"] = ["scout-id"]
        frame = snapshot(1, mobs=[seeing, hearing, mob("other-world", world=NETHER)],
                         emergency={"world": WORLD})
        frame["coordinateDestination"] = {"world": WORLD, "x": 120, "y": 64, "z": -30}
        report = {}
        with TemporaryDirectory() as folder:
            bridge = Path(folder)
            orders = process_snapshot(bridge, agent, False, frame, None)
            batch = json.loads((bridge / "orders.json").read_text(encoding="utf-8"))
        self.assertEqual(batch["voiceTarget"], "scout-id")
        self.assertEqual(batch["orders"], orders)
        self.assertEqual(orders, [
            {"mob": "a", "action": "coordinates"}, {"mob": "b", "action": "coordinates"},
        ])
        agent.decide(frame, report=report)
        self.assertEqual(report["decisions"][0]["action"], "coordinates")
        frame["coordinateDestination"] = None
        self.assertEqual(agent.decide(frame), [
            {"mob": "a", "action": "emergency"}, {"mob": "b", "action": "emergency"},
        ])

    def test_voice_takes_priority_over_patrol_after_four_seconds_out_of_sight(self):
        agent = Hivemind(self.policy)
        listener = mob("listener")
        listener["audible"] = ["scout-id"]
        watcher = mob("watcher", visible=("scout-id",))
        first = snapshot(1, mobs=[listener, watcher])
        first["publishedAt"] = 1_000
        agent.decide(first)

        def heard(sequence, published_at, mobs, *, emergency=None):
            report = {}
            state = snapshot(sequence, mobs=mobs, x=50, emergency=emergency)
            state["publishedAt"] = published_at
            return agent.decide(state, report=report), report

        quiet_watcher = mob("watcher")
        orders, before = heard(2, 4_999, [listener, quiet_watcher])
        self.assertEqual(orders[0]["chunkX"], 0)
        self.assertEqual(before["decisions"][0]["action"], "patrol")

        orders, heard_target = heard(3, 5_000, [listener, quiet_watcher])
        self.assertEqual(orders[0], {"mob": "listener", "action": "patrol", "world": WORLD, "chunkX": 3, "chunkZ": 0})
        self.assertEqual(heard_target["decisions"][0]["action"], "investigate_sound")
        self.assertEqual(heard_target["decisions"][1]["action"], "patrol")
        self.assertEqual(heard_target["last_sighting"]["chunk"], [0, 0])
        self.assertEqual(heard_target["mobs_that_hear_target"], 1)
        self.assertEqual(heard_target["milliseconds_without_sight"], 4_000)

        orders, confirmed = heard(4, 6_000, [listener, watcher])
        self.assertEqual(confirmed["decisions"][0]["action"], "patrol")
        self.assertEqual(orders[1]["action"], "target")
        orders, _ = heard(5, 10_000, [listener, quiet_watcher], emergency={"world": WORLD})
        self.assertEqual([order["action"] for order in orders], ["emergency", "emergency"])

    def test_voice_respects_target_world_and_resets_the_delay_on_a_new_session(self):
        agent = Hivemind(self.policy)
        listener = mob("listener")
        listener["audible"] = ["scout-id"]
        wrong_world = mob("elsewhere", world=NETHER)
        wrong_world["audible"] = ["scout-id"]
        wrong_speaker = mob("bystander")
        wrong_speaker["audible"] = ["other-player"]
        state = snapshot(1, mobs=[listener, wrong_world, wrong_speaker])
        state["publishedAt"] = 1_000
        self.assertEqual(agent.decide(state), [])

        state.update(sequence=2, publishedAt=5_000)
        self.assertEqual([order["mob"] for order in agent.decide(state)], ["listener"])
        self.assertIsNone(agent.sighting)
        self.assertFalse(agent.visits)

        state.update(sequence=1, session="next", publishedAt=10_000)
        self.assertEqual(agent.decide(state), [])

    def test_patrol_reuses_ranking_until_heading_changes(self):
        agent = Hivemind(replace(self.policy, patrol_hold=2))
        mobs = [mob("observer", visible=("scout-id",)), mob("patroller")]

        with patch.object(agent, "_rank_patrol", wraps=agent._rank_patrol) as rank:
            start = {}
            agent.decide(snapshot(1, mobs=mobs), report=start)
            agent.decide(snapshot(2, mobs=mobs))
            rotated = {}
            agent.decide(snapshot(3, mobs=mobs), report=rotated)
            self.assertEqual(rank.call_count, 1)
            self.assertEqual(start["patrol_rotation_start_rank"], 1)
            self.assertEqual(rotated["patrol_rotation_start_rank"], 2)
            scores = {}
            chunks = agent.patrol_chunks(3, scores=scores)
            self.assertEqual(scores[chunks[0]]["rank"], 2)
            self.assertEqual(rank.call_count, 1)

            redirected = {}
            agent.decide(snapshot(4, mobs=mobs, x=4), report=redirected)
            self.assertEqual(rank.call_count, 2)
            self.assertEqual(redirected["patrol_rotation_start_rank"], 1)
            self.assertEqual(redirected["last_sighting"]["heading_xz"], [1, 0])

    def test_new_server_session_drops_old_sightings(self):
        agent = Hivemind(self.policy)
        agent.decide(snapshot(1, mobs=[mob("a", visible=("scout-id",))]))
        self.assertEqual(agent.decide(snapshot(1, session="new", mobs=[mob("a")])), [])

    def test_bridge_order_carries_the_exact_snapshot_identity(self):
        with TemporaryDirectory() as folder:
            folder = Path(folder)
            frame = snapshot(17)
            (folder / "snapshot.json").write_text(json.dumps(frame), encoding="utf-8")
            write_orders(folder, read_snapshot(folder), [])
            self.assertEqual(
                json.loads((folder / "orders.json").read_text(encoding="utf-8")),
                {"protocol": 1, "session": "first", "sequence": 17, "emergencyRevision": 0, "orders": []},
            )
            frame["publishedAt"] = 0
            (folder / "snapshot.json").write_text(json.dumps(frame), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "stale"):
                read_snapshot(folder)

    def test_snapshot_read_retries_a_brief_permission_error(self):
        frame = snapshot(17)
        with patch.object(Path, "read_text", side_effect=[PermissionError(), json.dumps(frame)]) as read:
            self.assertEqual(read_snapshot(Path("bridge"))["sequence"], 17)
        self.assertEqual(read.call_count, 2)

    def test_snapshot_read_surfaces_persistent_permission_errors(self):
        with patch.object(Path, "read_text", side_effect=PermissionError()) as read:
            with self.assertRaises(PermissionError):
                read_snapshot(Path("bridge"))
        self.assertEqual(read.call_count, 4)

    def test_traces_explain_orders_and_omit_player_identifiers(self):
        run_tree = Mock()
        trace = LangSmithTrace(Mock(), run_tree, self.policy, {"project_name": "Test"})
        agent = Hivemind(self.policy)
        visible = [mob("a", visible=("scout-id",)), mob("b")]
        first = snapshot(1, mobs=visible, x=17.125)
        orders = process_snapshot(None, agent, True, first, trace)
        self.assertEqual(orders, Hivemind(self.policy).decide(first))
        args = run_tree.call_args.kwargs
        outputs = run_tree.return_value.end.call_args.kwargs["outputs"]
        report = outputs["policy_evaluation"]
        target, patrol = report["decisions"]
        self.assertEqual(target["action"], "target")
        self.assertIn("line of sight", target["reason"])
        self.assertEqual(patrol["chunk"], [1, 0])
        self.assertEqual(patrol["score"]["total"], 11)
        self.assertEqual(report["last_sighting"]["chunk"], [1, 0])
        self.assertEqual(outputs["dispatch"], "dry run")
        run_tree.return_value.create_child.assert_called_once()
        self.assertEqual(run_tree.return_value.create_child.call_args.args, ("Evaluate policy",))
        evaluation_inputs = run_tree.return_value.create_child.call_args.kwargs["inputs"]
        self.assertEqual(evaluation_inputs["snapshot"], 1)
        self.assertEqual(evaluation_inputs["controlled_mobs"], 2)
        self.assertEqual(evaluation_inputs["mobs_with_line_of_sight"], 1)
        self.assertEqual(evaluation_inputs["last_sighting"]["chunk"], [1, 0])
        self.assertEqual(evaluation_inputs["policy"], args["inputs"]["policy"])
        run_tree.return_value.post.assert_called_once_with(exclude_child_runs=False)
        payload = json.dumps([args["inputs"], evaluation_inputs, outputs])
        self.assertNotIn("Scout", payload)
        self.assertNotIn("scout", payload)
        self.assertNotIn("17.125", payload)

        second = snapshot(2, mobs=visible, x=17.125)
        process_snapshot(None, agent, True, second, trace)
        self.assertEqual(run_tree.call_count, 1)
        third = snapshot(3, mobs=[mob("a"), mob("b")])
        third["mobs"][1]["navigation"] = "unreachable"
        third["results"] = {"a": "target no longer visible"}
        process_snapshot(None, agent, True, third, trace)
        self.assertEqual(run_tree.call_count, 2)
        outputs = run_tree.return_value.end.call_args.kwargs["outputs"]
        self.assertEqual(
            outputs["previous_bridge_acknowledgement"],
            {"snapshot": 2, "results": {"a": "target no longer visible"}},
        )
        self.assertEqual(outputs["navigation_at_snapshot"], {"b": "unreachable"})
        evaluation_inputs = run_tree.return_value.create_child.call_args.kwargs["inputs"]
        self.assertEqual(evaluation_inputs["mobs_with_line_of_sight"], 0)
        self.assertEqual(evaluation_inputs["last_sighting"]["age_snapshots"], 1)

    def test_langsmith_defaults_route_to_the_worldshell_manager(self):
        sdk = SimpleNamespace(Client=Mock(), RunTree=Mock(), agent_address=Mock())
        with patch.dict(os.environ, {"LANGSMITH_API_KEY": "local-test-key"}, clear=True):
            with patch.dict(sys.modules, {"langsmith": sdk, "worldshell.langsmith_local": SimpleNamespace()}):
                trace = LangSmithTrace.from_settings(self.policy)
        self.assertIsNotNone(trace)
        self.assertEqual(trace.destination, {"address": sdk.agent_address.return_value})
        sdk.Client.assert_called_once()
        client_args = sdk.Client.call_args.kwargs
        self.assertEqual(client_args["api_url"], "https://api.smith.langchain.com")
        self.assertEqual(client_args['api_key'], 'local-test-key')
        sdk.agent_address.assert_called_once_with("worldshellhivemind-manager", "local")

    def test_local_langsmith_settings_take_precedence_over_a_stale_environment(self):
        sdk = SimpleNamespace(Client=Mock(), RunTree=Mock(), agent_address=Mock())
        local = SimpleNamespace(
            LANGSMITH_API_KEY="local-test-key",
            LANGSMITH_WORKSPACE_ID="",
            LANGSMITH_ENDPOINT="https://eu.api.smith.langchain.com",
        )
        env = {"LANGSMITH_API_KEY": "stale-test-key", "LANGSMITH_WORKSPACE_ID": "stale-id",
               "LANGSMITH_PROJECT": "previous-project"}
        with patch.dict(os.environ, env, clear=True), patch.dict(sys.modules, {
            "langsmith": sdk, "worldshell.langsmith_local": local,
        }):
            trace = LangSmithTrace.from_settings(self.policy)
        sdk.Client.assert_called_once_with(
            api_key="local-test-key", workspace_id="", api_url="https://eu.api.smith.langchain.com",
        )
        self.assertEqual(trace.destination, {"address": sdk.agent_address.return_value})

    def test_langsmith_rejects_a_placeholder_workspace_before_connecting(self):
        sdk = SimpleNamespace(Client=Mock(), RunTree=Mock(), agent_address=Mock())
        env = {"LANGSMITH_API_KEY": "local-test-key", "LANGSMITH_WORKSPACE_ID": "<your-workspace-id>"}
        with patch.dict(os.environ, env, clear=True), patch.dict(sys.modules, {
            "langsmith": sdk, "worldshell.langsmith_local": SimpleNamespace(),
        }):
            with self.assertLogs("worldshell.tracing", "WARNING") as logs:
                self.assertIsNone(LangSmithTrace.from_settings(self.policy))
        self.assertIn("LANGSMITH_WORKSPACE_ID must be a UUID", logs.output[0])
        sdk.Client.assert_not_called()

    def test_trace_all_records_refreshes_and_export_failure_keeps_orders(self):
        run_tree = Mock()
        run_tree.return_value.post.side_effect = RuntimeError("export unavailable")
        trace = LangSmithTrace(Mock(), run_tree, self.policy, {"project_name": "Test"}, trace_all=True)
        agent = Hivemind(self.policy)
        mobs = [mob("a", visible=("scout-id",))]
        with TemporaryDirectory() as directory, self.assertLogs("worldshell.tracing", "WARNING"):
            bridge = Path(directory)
            first = snapshot(1, mobs=mobs)
            expected = process_snapshot(bridge, agent, False, first, trace)
            run_tree.return_value.post.side_effect = None
            for sequence in (2, 3):
                self.assertEqual(process_snapshot(bridge, agent, False, snapshot(sequence, mobs=mobs), trace), expected)
            payload = json.loads((bridge / "orders.json").read_text(encoding="utf-8"))
        self.assertEqual(payload["sequence"], 3)
        self.assertEqual(run_tree.call_count, 3)
        self.assertEqual(
            [call.args[0] for call in run_tree.return_value.create_child.call_args_list[-2:]],
            ["Evaluate policy", "Write bridge orders"],
        )
        trace.close()
        trace.client.flush.assert_called_once_with(timeout=3)


if __name__ == "__main__":
    unittest.main()
