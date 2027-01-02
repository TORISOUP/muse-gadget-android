"""Explicitly authorized, one-shot GCE training. Default is an offline preview."""

import argparse
import hashlib
import json
import re
import secrets
import signal
import subprocess
import tarfile
import time
from contextlib import ExitStack
from datetime import date, datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ZONE = "us-central1-a"
REGION = "us-central1"
MACHINES = {"gpu": ("g2-standard-8", 600), "cpu": ("e2-standard-8", 1080)}
# Conservative ceiling used for the preflight estimate in this JPY billing account.
ESTIMATE_JPY = 1500
ARTIFACTS = {
    "status",
    "job.log",
    "hey_muse_ja_en.pte",
    "hey_muse_ja_en.json",
    "evaluation.json",
    "calibration.json",
    "run.json",
    "ATTRIBUTION.md",
}


def package(directory, name, mode):
    machine, minutes = MACHINES[mode]
    archive = directory / "input.tgz"
    with tarfile.open(archive, "w:gz") as tar:
        for rel in (
            "Dockerfile",
            "uv.lock",
            "pyproject.toml",
            "datasets_manifest.json",
            "run.py",
            "native.py",
            "mixednet.py",
            "export_model.py",
            "synthesis.py",
            "additional_speech.py",
            "refinement.py",
            "c_ext/build.py",
            "c_ext/bridge.c",
            "step1_fetch_and_audit.py",
            "step2_synthesize_and_features.py",
            "step3_train_and_export.py",
            "step4_evaluate_and_attribution.py",
        ):
            tar.add(ROOT / rel, arcname=rel, recursive=False)
    script = (ROOT / "gcp/startup.sh").read_text()
    for key, value in {
        "BUCKET": name,
        "MODE": mode,
        "SHA": hashlib.sha256(archive.read_bytes()).hexdigest(),
        "STOP": minutes - 3,
        "TIMEOUT": minutes - 15,
    }.items():
        script = script.replace(f"@{key}@", str(value))
    startup = directory / "startup.sh"
    startup.write_text(script)
    subprocess.run(["bash", "-n", startup], check=True)
    return machine, minutes


def recover(directory):
    with tarfile.open(directory / "results.tgz") as tar:
        members = [m for m in tar if m.isfile()]
        names = {Path(m.name).name for m in members}
        if len(members) != len(names) or not names <= ARTIFACTS | {"SHA256SUMS"}:
            raise ValueError("Unexpected output archive")
        for item in members:
            (directory / Path(item.name).name).write_bytes(tar.extractfile(item).read())
    hashes = {}
    for line in (directory / "SHA256SUMS").read_text().splitlines():
        sha, filename = line.split("  ", 1)
        hashes[filename] = sha
    if set(hashes) != names - {"SHA256SUMS"} or not {"status", "job.log"} <= names:
        raise ValueError("Incomplete checksums")
    for filename, sha in hashes.items():
        if hashlib.sha256((directory / filename).read_bytes()).hexdigest() != sha:
            raise ValueError(f"Invalid checksum: {filename}")
    if (directory / "status").read_text().strip() != "0" or not ARTIFACTS <= names:
        raise RuntimeError(f"Training failed. See {directory / 'job.log'}")


def preflight(gc, mode):
    if gc("billing", "projects", "describe", gc.project, "--format=value(billingEnabled)").lower() != "true":
        raise RuntimeError("Billing not enabled")
    if mode == "gpu":
        for command, metric in [
            (("regions", "describe", REGION), "NVIDIA_L4_GPUS"),
            (("project-info", "describe"), "GPUS_ALL_REGIONS"),
        ]:
            quotas = json.loads(gc("compute", *command, "--format=json(quotas)"))["quotas"]
            if not any(q["metric"] == metric and q["limit"] - q["usage"] >= 1 for q in quotas):
                raise RuntimeError(f"Missing available quota: {metric}")
        gc("compute", "accelerator-types", "describe", "nvidia-l4", f"--zone={ZONE}")
    gc("compute", "images", "describe-from-family", "cos-stable", "--project=cos-cloud")


def run(gc, directory, name, mode, machine, minutes):
    bucket = f"gs://{name}"
    account = f"{name}@{gc.project}.iam.gserviceaccount.com"
    zone = f"--zone={ZONE}"

    def instance_status():
        return gc("compute", "instances", "list", f"--filter=name={name}", "--format=value(status)")

    def delete_instance():
        # The server can already have deleted it at the runtime limit.
        if instance_status():
            gc("compute", "instances", "delete", name, zone, "--delete-disks=all")

    with ExitStack() as cleanup:
        gc(
            "storage",
            "buckets",
            "create",
            bucket,
            f"--location={REGION}",
            "--uniform-bucket-level-access",
            "--public-access-prevention",
            "--soft-delete-duration=0s",
        )
        cleanup.callback(gc, "storage", "rm", "--recursive", bucket)
        gc("iam", "service-accounts", "create", name)
        cleanup.callback(gc, "iam", "service-accounts", "delete", account)
        gc(
            "storage",
            "buckets",
            "add-iam-policy-binding",
            bucket,
            f"--member=serviceAccount:{account}",
            "--role=roles/storage.objectAdmin",
        )
        gc("storage", "cp", str(directory / "input.tgz"), f"{bucket}/input.tgz")
        # A client timeout during creation doesn't mean that the VM was never created.
        cleanup.callback(delete_instance)
        gc(
            "compute",
            "instances",
            "create",
            name,
            zone,
            f"--machine-type={machine}",
            "--image-family=cos-stable",
            "--image-project=cos-cloud",
            "--boot-disk-size=100GB",
            "--boot-disk-type=pd-balanced",
            "--boot-disk-auto-delete",
            "--maintenance-policy=TERMINATE",
            "--no-restart-on-failure",
            f"--max-run-duration={minutes}m",
            "--instance-termination-action=DELETE",
            f"--service-account={account}",
            "--scopes=storage-rw",
            "--metadata=block-project-ssh-keys=TRUE",
            f"--metadata-from-file=startup-script={directory / 'startup.sh'}",
        )
        deadline = time.monotonic() + 60 * (minutes + 5)
        while instance_status() not in ("", "TERMINATED"):
            if time.monotonic() > deadline:
                raise TimeoutError(name)
            time.sleep(60)
        gc("storage", "cp", f"{bucket}/results.tgz", str(directory / "results.tgz"))
        recover(directory)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--mode", choices=MACHINES, default="gpu")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--available-credit-jpy", type=int, help="Applicable unspent credit, rounded down")
    parser.add_argument("--credit-expiry", type=date.fromisoformat, help="Earliest expiry date, YYYY-MM-DD")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--check", action="store_true")
    action.add_argument(
        "--approved", action="store_true", help="Only after explicit owner approval of cost and limits"
    )
    args = parser.parse_args()
    if not re.fullmatch("[a-z][a-z0-9-]{4,28}[a-z0-9]", args.project):
        parser.error("Invalid Google Cloud project ID")

    def gc(*cmd):
        project = [] if any(s.startswith("--project=") for s in cmd) else [f"--project={args.project}"]
        return subprocess.check_output(["gcloud", "--quiet", *project, *cmd], text=True, timeout=600).strip()

    gc.project = args.project
    name = "ww-" + secrets.token_hex(10)
    directory = args.output.resolve() / name
    directory.mkdir(parents=True)
    machine, minutes = package(directory, name, args.mode)
    print(directory, args.project, ZONE, machine, "100GB pd-balanced", minutes, "minutes", flush=True)
    if args.approved:
        end = datetime.now(timezone(timedelta(hours=9))) + timedelta(minutes=minutes)
        if args.available_credit_jpy is None or args.available_credit_jpy < ESTIMATE_JPY:
            parser.error(f"Verify at least JPY {ESTIMATE_JPY} in applicable credit before launch")
        if not args.credit_expiry or args.credit_expiry <= end.date():
            parser.error("Verify that the credit remains valid for the entire run")
    if args.check or args.approved:
        preflight(gc, args.mode)
    if not args.approved:
        return
    # An output directory is reserved for one authorized attempt. Never retry implicitly.
    with (directory.parent / "launch.json").open("x") as marker:
        json.dump({"project": args.project, "mode": args.mode, "name": name, "minutes": minutes}, marker)
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        run(gc, directory, name, args.mode, machine, minutes)
    finally:
        for resource, key in (("instances", "name"), ("disks", "name"), ("buckets", "name")):
            group = "storage" if resource == "buckets" else "compute"
            remaining = gc(group, resource, "list", f"--filter={key}={name}", f"--format=value({key})")
            if remaining:
                raise RuntimeError(f"Cleanup incomplete: {resource} {remaining}")
            print(resource, name, "0 remaining")


if __name__ == "__main__":
    main()
