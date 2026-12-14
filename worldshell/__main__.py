import argparse
from dataclasses import asdict
from datetime import UTC, datetime
from getpass import GetPassWarning, getpass
import json
import logging
from pathlib import Path
import time
from uuid import uuid4
import warnings

from .policy import Hivemind, Policy
from .tracing import LangSmithTrace


PROTOCOL = 1
MAX_SNAPSHOT_AGE = 10
LOGGER = logging.getLogger("worldshell")


def retry_bridge_io(operation):
    # Windows can briefly deny access while the other process reads or replaces a bridge file.
    for delay in (0.02, 0.04, 0.08):
        try:
            return operation()
        except PermissionError:
            time.sleep(delay)
    return operation()


def read_snapshot(bridge):
    path = bridge / "snapshot.json"
    snapshot = json.loads(retry_bridge_io(lambda: path.read_text(encoding="utf-8")))
    if snapshot["protocol"] != PROTOCOL:
        raise ValueError(f'Unsupported bridge protocol {snapshot["protocol"]}')
    age = time.time() - snapshot["publishedAt"] / 1000
    if not -MAX_SNAPSHOT_AGE <= age <= MAX_SNAPSHOT_AGE:
        raise ValueError("Bridge snapshot is stale. Check that the Minecraft server is running and ticking.")
    return snapshot


def write_orders(bridge, snapshot, orders, *, voice_target=None, features=None):
    payload = {
        "protocol": PROTOCOL,
        "session": snapshot["session"],
        "sequence": snapshot["sequence"],
        "emergencyRevision": snapshot["emergencyRevision"],
        "orders": orders,
    }
    if voice_target is not None:
        payload["voiceTarget"] = voice_target
    if features is not None:
        payload["features"] = asdict(features)
    candidate = bridge / f".orders-{uuid4().hex}.tmp"
    destination = bridge / "orders.json"
    temp_path = None
    try:
        with candidate.open("x", encoding="utf-8") as file:
            temp_path = candidate
            json.dump(payload, file, separators=(",", ":"))
        retry_bridge_io(lambda: candidate.replace(destination))
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)


def process_snapshot(bridge, agent, dry_run, snapshot, trace):
    report = {} if trace is not None else None
    started = datetime.now(UTC) if trace is not None else None
    policy_finished = None
    dispatch = "evaluating policy"
    error = None
    try:
        orders = agent.decide(snapshot, report=report)
        if trace is not None:
            policy_finished = datetime.now(UTC)
        dispatch = "dry run"
        if not dry_run:
            dispatch = "writing orders"
            features = agent.policy.features
            write_orders(bridge, snapshot, orders,
                         voice_target=agent.player_id if features.voice_commands else None, features=features)
            dispatch = "orders written"
        return orders
    except (OSError, ValueError, KeyError, TypeError) as failure:
        error = f"{dispatch}: {type(failure).__name__}"
        dispatch = "failed"
        raise
    finally:
        if trace is not None:
            trace.record(snapshot, report, dispatch, started, policy_finished=policy_finished, error=error)


def run(bridge, agent, dry_run, trace=None):
    previous_key = None
    previous_orders = None
    previous_results = None
    problem = None
    while True:
        try:
            snapshot = read_snapshot(bridge)
            key = snapshot["session"], snapshot["sequence"]
            if previous_key is None or key[0] != previous_key[0]:
                LOGGER.info(
                    "Connected to the Minecraft bridge at %s (%d eligible players, %d controlled mobs).",
                    bridge, len(snapshot["players"]), len(snapshot["mobs"]),
                )
            if key != previous_key:
                orders = process_snapshot(bridge, agent, dry_run, snapshot, trace)
                previous_key = key
                if orders != previous_orders:
                    LOGGER.info("%s%s", "Dry run: " if dry_run else "Orders: ", orders)
                    previous_orders = orders
                results = {
                    mob: result for mob, result in snapshot["results"].items()
                    if result != "accepted"
                }
                if results and results != previous_results:
                    LOGGER.warning("Bridge declined orders: %s", results)
                previous_results = results
                problem = None
        except (OSError, ValueError, KeyError, TypeError) as error:
            if str(error) != problem:
                LOGGER.warning("%s", error)
            problem = str(error)
        time.sleep(0.25)


def main():
    parser = argparse.ArgumentParser(description="Control tagged mobs on a local Minecraft server.")
    parser.add_argument("--bridge", type=Path, help="Path to the bridge folder with snapshot.json")
    parser.add_argument("--policy", type=Path, default=Path("policy.toml"))
    parser.add_argument("--trace-all", action="store_true", help="Send every processed snapshot to LangSmith")
    parser.add_argument(
        "--prompt-langsmith-key", action="store_true", help="Enter a LangSmith token privately for this run"
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="Read one fresh snapshot and exit")
    mode.add_argument("--check-tracing", action="store_true", help="Check LangSmith access without sending any runs")
    mode.add_argument("--dry-run", action="store_true", help="Preview orders without writing to the server")
    args = parser.parse_args()
    if args.bridge is None and not args.check_tracing:
        parser.error("--bridge is required unless you use --check-tracing")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")

    trace = None
    try:
        if args.check:
            snapshot = read_snapshot(args.bridge)
            print(
                f'Connected to the Minecraft bridge. Snapshot {snapshot["sequence"]}, '
                f'{len(snapshot["players"])} eligible players, {len(snapshot["mobs"])} controlled mobs.'
            )
            return 0
        policy = Policy.load(args.policy)
        api_key = None
        if args.prompt_langsmith_key:
            try:
                with warnings.catch_warnings():
                    warnings.simplefilter("error", GetPassWarning)
                    api_key = getpass("LangSmith Personal Access Token: ").strip()
            except (EOFError, GetPassWarning):
                LOGGER.error("Open an interactive terminal to enter the LangSmith token privately.")
                return 1
            if not api_key:
                LOGGER.error("Enter the complete LangSmith token at the prompt.")
                return 1
        trace = LangSmithTrace.from_settings(policy, trace_all=args.trace_all, api_key=api_key)
        if args.check_tracing:
            return 0 if trace is not None and trace.check_destination() else 1
        run(args.bridge, Hivemind(policy), args.dry_run, trace)
    except KeyboardInterrupt:
        return 0
    except (OSError, ValueError, KeyError, TypeError) as error:
        LOGGER.error("%s", error)
        return 1
    finally:
        if trace is not None:
            trace.close()


if __name__ == "__main__":
    raise SystemExit(main())
