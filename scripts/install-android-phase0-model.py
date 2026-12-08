#!/usr/bin/env python3
"""Copy the pinned offline speech model into the installed debug app."""

import argparse
import hashlib
from pathlib import Path
import subprocess
import tarfile
import tempfile
import zipfile


MODEL_DIR = "vosk-model-small-en-us-0.15"
MODEL_SHA256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498"
APP_ID = "com.barrandfarm.podwash"
STAGING_DIR = "files/.model-import"
STAGING_ARCHIVE = f"{STAGING_DIR}/model.tar"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help=f"Path to {MODEL_DIR}.zip")
    parser.add_argument("--adb", default="adb", help="ADB executable (defaults to adb on PATH)")
    args = parser.parse_args()
    shell = [args.adb, "shell", "-T", "run-as", APP_ID]
    if subprocess.run([*shell, "test", "-f", f"files/{MODEL_DIR}/am/final.mdl"]).returncode == 0:
        print(f"{MODEL_DIR} is already installed for {APP_ID}")
        return

    with args.archive.open("rb") as source, tempfile.TemporaryFile() as archive_file:
        if hashlib.file_digest(source, "sha256").hexdigest() != MODEL_SHA256:
            raise SystemExit("Model checksum mismatch")
        source.seek(0)
        with zipfile.ZipFile(source) as archive, tarfile.open(fileobj=archive_file, mode="w") as output:
            for entry in archive.infolist():
                if not entry.is_dir():
                    record = tarfile.TarInfo(entry.filename)
                    record.size = entry.file_size
                    record.mode = 0o644
                    with archive.open(entry) as stream:
                        output.addfile(record, stream)
        archive_file.seek(0)
        subprocess.run([*shell, "mkdir", "-p", STAGING_DIR], check=True)
        transfer = f"run-as {APP_ID} sh -c 'cat > {STAGING_ARCHIVE}'"
        try:
            subprocess.run([args.adb, "exec-in", transfer], stdin=archive_file, check=True)
            subprocess.run([*shell, "tar", "-xf", STAGING_ARCHIVE, "-C", STAGING_DIR], check=True)
        finally:
            subprocess.run([*shell, "rm", "-f", STAGING_ARCHIVE], check=False)
    subprocess.run([*shell, "mv", f"{STAGING_DIR}/{MODEL_DIR}", f"files/{MODEL_DIR}"], check=True)
    print(f"Installed {MODEL_DIR} for {APP_ID}")


if __name__ == "__main__":
    main()
