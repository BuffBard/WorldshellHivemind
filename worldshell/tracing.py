from dataclasses import asdict
from datetime import UTC, datetime
from importlib import import_module
import logging
import os
from uuid import UUID


LOGGER = logging.getLogger("worldshell.tracing")
DEFAULT_ENDPOINT = "https://api.smith.langchain.com"
DEFAULT_AGENT_ID = "worldshellhivemind-manager"
DEFAULT_AGENT_ENVIRONMENT = "local"
LOCAL_SETTINGS = "worldshell.langsmith_local"


class LangSmithTrace:
    @classmethod
    def from_settings(cls, policy, *, trace_all=False, api_key=None):
        if os.getenv("LANGSMITH_TRACING", "true").strip().lower() not in {"true", "1"}:
            LOGGER.info("LangSmith tracing is disabled by LANGSMITH_TRACING.")
            return None

        try:
            local = import_module(LOCAL_SETTINGS)
        except ModuleNotFoundError as error:
            if error.name != LOCAL_SETTINGS:
                LOGGER.warning("Could not load LangSmith settings (%s).", type(error).__name__)
                return None
            local = None
        except Exception as error:
            LOGGER.warning("Could not load LangSmith settings (%s).", type(error).__name__)
            return None

        def setting(name, default=""):
            if local_key:
                return getattr(local, name, default).strip()
            return os.getenv(name, default).strip()

        try:
            local_key = getattr(local, "LANGSMITH_API_KEY", "").strip()
            configured_key = api_key if api_key is not None else local_key or os.getenv("LANGSMITH_API_KEY", "")
            if not configured_key.strip():
                LOGGER.info("Paste your token into worldshell/langsmith_local.py to enable LangSmith tracing.")
                return None
            endpoint = setting("LANGSMITH_ENDPOINT") or DEFAULT_ENDPOINT
            workspace = setting("LANGSMITH_WORKSPACE_ID")
            agent_id = setting("LANGSMITH_AGENT_ID")
            environment = setting("LANGSMITH_AGENT_ENVIRONMENT") or DEFAULT_AGENT_ENVIRONMENT
            project = "" if local_key else setting("LANGSMITH_PROJECT")
            workspace = str(UUID(workspace)) if workspace else ""
        except (AttributeError, TypeError):
            LOGGER.warning("Use quoted strings for the settings in worldshell/langsmith_local.py.")
            return None
        except ValueError:
            LOGGER.warning("LANGSMITH_WORKSPACE_ID must be a UUID. Copy the Workspace ID from LangSmith Settings > General.")
            return None

        try:
            from langsmith import Client, RunTree, agent_address
        except ImportError:
            LOGGER.warning("Install requirements-tracing.txt to enable LangSmith tracing.")
            return None

        try:
            if agent_id or not project:
                agent_id = agent_id or DEFAULT_AGENT_ID
                destination = {"address": agent_address(agent_id, environment)}
                label = f"{agent_id} ({environment})"
            else:
                destination = {"project_name": project}
                label = project
            client = Client(api_url=endpoint, api_key=configured_key.strip(), workspace_id=workspace)
            trace = cls(client, RunTree, policy, destination, trace_all=trace_all)
        except Exception as error:
            LOGGER.warning("Could not start LangSmith tracing (%s).", type(error).__name__)
            return None

        LOGGER.info("LangSmith tracing configured for %s.", label)
        return trace

    def __init__(self, client, run_tree, policy, destination, *, trace_all=False):
        self.client = client
        self.run_tree = run_tree
        self.destination = destination
        self.trace_all = trace_all
        self.policy = asdict(policy)
        self.policy["target_configured"] = bool(self.policy.pop("target_player"))
        self.previous_state = None
        self.send_failed = False

    def record(self, snapshot, report, dispatch, start_time, *, policy_finished, error=None):
        finished = datetime.now(UTC)
        try:
            self._post(snapshot, report, dispatch, start_time, policy_finished, finished, error)
        except Exception as failure:
            if not self.send_failed:
                LOGGER.warning("Could not queue a LangSmith trace (%s).", type(failure).__name__)
            self.send_failed = True
        else:
            self.send_failed = False

    def _post(self, snapshot, report, dispatch, started, policy_finished, finished, error):
        decisions = report.get("decisions", ())
        navigation = {
            mob["id"]: mob["navigation"]
            for mob in snapshot["mobs"]
            if mob.get("navigation") is not None
        }
        results = snapshot["results"]
        assignments = [
            (step["mob"], step["world"], step["action"], step["reason"], step.get("chunk"))
            for step in decisions
        ]
        state = (
            snapshot["session"], snapshot["emergencyRevision"], report.get("target_available"),
            report.get("sighting_status"), report.get("mobs_that_hear_target"),
            assignments, results, navigation, dispatch, error,
        )
        if state == self.previous_state and not self.trace_all:
            return

        emergency = snapshot["emergency"]
        snapshot_inputs = {
            "server_session": snapshot["session"],
            "snapshot": snapshot["sequence"],
            "controlled_mobs": len(snapshot["mobs"]),
            "emergency_world": None if emergency is None else emergency["world"],
            "emergency_revision": snapshot["emergencyRevision"],
            "policy": self.policy,
        }
        root = self.run_tree(
            name="Worldshell decision",
            run_type="chain",
            ls_client=self.client,
            start_time=started,
            extra={"metadata": {
                "server_session": snapshot["session"],
                "snapshot_sequence": snapshot["sequence"],
                "dispatch_status": dispatch,
            }},
            inputs=snapshot_inputs,
            **self.destination,
        )
        evaluation = root.create_child(
            "Evaluate policy",
            start_time=started,
            inputs={
                **snapshot_inputs,
                "eligible_players": len(snapshot["players"]),
                "mobs": [{"id": mob.get("id"), "world": mob.get("world")} for mob in snapshot["mobs"]],
                "target_available": report.get("target_available"),
                "mobs_with_line_of_sight": report.get("mobs_with_line_of_sight"),
                "mobs_that_hear_target": report.get("mobs_that_hear_target"),
                "milliseconds_without_sight": report.get("milliseconds_without_sight"),
                "sighting_status": report.get("sighting_status"),
                "last_sighting": report.get("last_sighting"),
            },
        )
        evaluation.end(
            outputs={"planned_orders": sum(step["action"] != "idle" for step in decisions)},
            error=error if policy_finished is None else None,
            end_time=policy_finished or finished,
        )
        if policy_finished is not None and dispatch != "dry run":
            writer = root.create_child("Write bridge orders", run_type="tool", start_time=policy_finished)
            writer.end(outputs={"status": dispatch}, error=error, end_time=finished)

        root.end(
            outputs={
                "policy_evaluation": report,
                "dispatch": dispatch,
                "previous_bridge_acknowledgement": {"snapshot": snapshot.get("appliedSequence"), "results": results},
                "navigation_at_snapshot": navigation,
            },
            error=error,
            end_time=finished,
        )
        root.post(exclude_child_runs=False)
        self.previous_state = state

    def check_destination(self):
        address = self.destination.get("address")
        if address is None:
            LOGGER.error("Set LANGSMITH_AGENT_ID to check a LangSmith agent destination.")
            return False
        agent_id, environment = address["id"], address["environment"]
        try:
            agent = self.client.agents.retrieve(agent_id, timeout=10)
        except Exception as error:
            status = getattr(error, "status_code", None)
            if status in {401, 403}:
                LOGGER.error("LangSmith returned HTTP %s. Check the token, workspace ID, and regional endpoint.", status)
            elif status == 404:
                LOGGER.error("LangSmith could not find %s in this workspace.", agent_id)
            elif status is not None:
                LOGGER.error("LangSmith agent lookup returned HTTP %s.", status)
            else:
                LOGGER.error("LangSmith agent lookup failed (%s).", type(error).__name__)
            return False

        if any(item.environment == environment for item in agent.environments):
            print(f"LangSmith can read {agent_id} ({environment}).")
            return True
        LOGGER.error("LangSmith agent %s has no %s environment available to this token.", agent_id, environment)
        return False

    def close(self):
        try:
            self.client.flush(timeout=3)
        except Exception as error:
            LOGGER.warning("Could not flush LangSmith traces (%s).", type(error).__name__)
