#!/usr/bin/env python3
"""Puts a build into the releases of the fork, where the app finds it (tw.nekomimi.nekogram.update.AppUpdater).

release.py describe <sealed file> <build> <abi>  writes update.json next to the file, without the changes
release.py previous <directory>                  downloads the latest published build, prints its file and its number
release.py publish <directory> <build>           adds the changes, makes the release, deletes the old ones

previous needs GITHUB_REPOSITORY, publish also the gh tool with GH_TOKEN and GITHUB_SHA. All use nothing but the
standard library.
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.request
from pathlib import Path

# the app may still be downloading the previous one
KEPT_RELEASES = 3
KEPT_CHANGES = 20
MAX_LINES = 30


def read_gradle_property(name):
    text = Path("gradle.properties").read_text()
    return re.search(rf"^{name}=(\S+)$", text, re.M)[1]


def describe(file, build, abi):
    digest = hashlib.sha256()
    with file.open("rb") as stream:
        while part := stream.read(1 << 20):
            digest.update(part)
    min_sdk = re.search(r"minSdkVersion (\d+)", Path("build.gradle").read_text())[1]
    return {
        "build": build,
        "version": read_gradle_property("APP_VERSION_NAME"),
        "version_code": int(read_gradle_property("APP_VERSION_CODE")),
        "min_sdk": int(min_sdk),
        "abi": abi,
        "file": file.name,
        "size": file.stat().st_size,
        "sha256": digest.hexdigest(),
    }


def get_lines(messages):
    """What the commits change for the user, the newest first, without merges and repetitions.

    A commit tells it in lines "Whats-new: ...", in the language of the user; without them its first line is taken.
    """
    lines = []
    for message in reversed(messages):
        title = message.strip().split("\n")[0].strip()
        told = re.findall(r"^Whats-new:[ \t]*(\S.*?)\s*$", message, re.M) or ([] if title.startswith("Merge ") else [title])
        lines += [line for line in dict.fromkeys(told) if line and line not in lines]
    return lines[:MAX_LINES]


def add_changes(info, messages, previous):
    old = [part for part in previous.get("changes", []) if part["build"] < info["build"]]
    info["changes"] = ([{"build": info["build"], "lines": get_lines(messages)}] + old)[:KEPT_CHANGES]


def get_old_tags(releases, build):
    """Releases of builds beyond the newest few. Others, made by hand, are never touched."""
    builds = {}
    for release in releases:
        match = re.fullmatch(r"build-(\d+)", release["tag_name"])
        if match and release["author"]["login"] == "github-actions[bot]":
            builds[int(match[1])] = release["tag_name"]
    builds.pop(build, None)
    return [builds[number] for number in sorted(builds, reverse=True)[KEPT_RELEASES - 1:]]


def gh(*args, check=True):
    result = subprocess.run(["gh", *args], capture_output=True, text=True)
    if check and result.returncode:
        raise SystemExit(f"gh {args[0]} {args[1]}: {result.stderr.strip()}")
    if result.returncode:
        print(f"gh {args[0]} {args[1]}: {result.stderr.strip()}")
        return None
    return result.stdout


def fetch_previous(directory):
    """Prints nothing if no build is published yet. The addresses are those the app uses, see UpdateInfo."""
    releases = f"https://github.com/{os.environ['GITHUB_REPOSITORY']}/releases"
    try:
        with urllib.request.urlopen(f"{releases}/latest/download/update.json", timeout=60) as response:
            info = json.load(response)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return
        raise
    build, name = int(info["build"]), info["file"]
    if not re.fullmatch(r"[A-Za-z0-9._-]+\.sealed", name):
        raise SystemExit(f"Not a name of a build: {name!r}")
    directory.mkdir(parents=True, exist_ok=True)
    file = directory / name
    with urllib.request.urlopen(f"{releases}/download/build-{build}/{name}", timeout=60) as response, file.open("wb") as output:
        shutil.copyfileobj(response, output)
    print(file)
    print(build)


def publish(directory, build):
    repository = os.environ["GITHUB_REPOSITORY"]
    commit = os.environ["GITHUB_SHA"]
    info_file = directory / "update.json"
    info = json.loads(info_file.read_text())
    tag = f"build-{build}"

    releases = json.loads(gh("api", f"repos/{repository}/releases?per_page=100"))
    # published in between by a build of another branch
    newer = [r["tag_name"] for r in releases if not r["draft"] and re.fullmatch(r"build-\d+", r["tag_name"]) and int(r["tag_name"][6:]) > build]
    if newer:
        print(f"::notice::{newer[0]} is published already, this older build is not needed.")
        return
    if any(r["tag_name"] == tag and not r["draft"] for r in releases):
        # the run was started again; phones can know the first files already
        print(f"::notice::{tag} is published already.")
        return
    # left by a run that was stopped
    for draft in [r for r in releases if r["draft"] and re.fullmatch(r"build-\d+", r["tag_name"]) and r["author"]["login"] == "github-actions[bot]"]:
        gh("api", "-X", "DELETE", f"repos/{repository}/releases/{draft['id']}")
        releases.remove(draft)

    previous = {}
    if text := gh("release", "download", "--repo", repository, "--pattern", "update.json", "--output", "-", check=False):
        previous = json.loads(text)
    messages = None
    if previous.get("commit"):
        compared = json.loads(gh("api", f"repos/{repository}/compare/{previous['commit']}...{commit}", check=False) or "{}")
        # "diverged": the history was rewritten, and changes of earlier builds would be told as new ones
        if compared.get("status") not in (None, "diverged"):
            messages = [c["commit"]["message"] for c in compared["commits"]]
    if messages is None:
        messages = [json.loads(gh("api", f"repos/{repository}/commits/{commit}"))["commit"]["message"]]

    info["commit"] = commit
    add_changes(info, messages, previous)
    info_file.write_text(json.dumps(info, ensure_ascii=False, indent=1))
    notes = directory / "notes.md"
    notes.write_text("\n".join(f"- {line}" for line in info["changes"][0]["lines"])
                     + f"\n\nBuilt from {commit}. The files are encrypted: the app updates itself from them, and the .7z opens with the password of the fork's owner.\n")
    files = sorted(str(f) for f in directory.iterdir() if f != notes)
    create = ["release", "create", tag, *files, "--repo", repository, "--latest",
              "--title", f"{info['version']} build {build}", "--notes-file", str(notes)]
    if gh(*create, "--target", commit, check=False) is None:
        # the token of a workflow may not tag a commit whose workflows differ from those of the main branch
        print("::notice::The commit cannot be tagged, the tag is put on the main branch.")
        gh("release", "delete", tag, "--repo", repository, "--yes", check=False)
        gh(*create)
    print(f"Published {tag}")
    for old in get_old_tags(releases, build):
        gh("release", "delete", old, "--repo", repository, "--cleanup-tag", "--yes")
        print(f"Deleted {old}")


def main(args):
    if len(args) == 4 and args[0] == "describe":
        file = Path(args[1])
        info = describe(file, int(args[2]), args[3])
        (file.parent / "update.json").write_text(json.dumps(info, indent=1))
    elif len(args) == 2 and args[0] == "previous":
        fetch_previous(Path(args[1]))
    elif len(args) == 3 and args[0] == "publish":
        publish(Path(args[1]), int(args[2]))
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
