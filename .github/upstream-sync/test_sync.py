#!/usr/bin/env python3
"""Simulated end-to-end and unit tests for BitChord (Aria) upstream-sync."""

from __future__ import annotations

import json
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SYNC_DIR = Path(__file__).resolve().parent
REPO_ROOT = SYNC_DIR.parent.parent
CONFIG_PATH = SYNC_DIR / "config.json"

sys.path.insert(0, str(SYNC_DIR))
import sync  # noqa: E402


MOCK_GH_SCRIPT = """#!/usr/bin/env python3
import json
import os
import sys
from pathlib import Path

state_path = Path(os.environ["MOCK_GH_STATE"])
state = json.loads(state_path.read_text(encoding="utf-8"))
args = sys.argv[1:]
state["calls"].append(args)

def save():
    state_path.write_text(json.dumps(state, indent=2), encoding="utf-8")

def flag(name, default=""):
    if name in args:
        idx = args.index(name)
        if idx + 1 < len(args):
            return args[idx + 1]
    return default

cmd = args[:2]

if cmd == ["workflow", "run"]:
    if state.get("fail_workflow_run"):
        save()
        print("HTTP 403: workflow dispatch denied", file=sys.stderr)
        sys.exit(1)
    state["dispatches"].append(args)
    save()
    sys.exit(0)

if cmd == ["pr", "list"]:
    head = flag("--head")
    base = flag("--base")
    st = flag("--state", "open")
    matching = [
        pr for pr in state["prs"]
        if pr["state"] == st and (not head or pr["head"] == head) and (not base or pr["base"] == base)
    ]
    save()
    print(json.dumps(matching))
    sys.exit(0)

if cmd == ["pr", "create"]:
    if state.get("fail_pr_create"):
        save()
        print("GraphQL: GitHub Actions is not permitted to create or approve pull requests", file=sys.stderr)
        sys.exit(1)
    num = len(state["prs"]) + 1
    url = f"https://github.com/fiveclankers/BitChord/pull/{num}"
    state["prs"].append({
        "isCrossRepository": False, "author": {"login": "app/github-actions"},
        "number": num,
        "url": url,
        "head": flag("--head"),
        "base": flag("--base"),
        "title": flag("--title"),
        "body": flag("--body"),
        "state": "open",
    })
    save()
    print(url)
    sys.exit(0)

if cmd == ["pr", "edit"]:
    num = int(args[2])
    for pr in state["prs"]:
        if pr["number"] == num:
            pr["title"] = flag("--title", pr["title"])
            pr["body"] = flag("--body", pr["body"])
    save()
    sys.exit(0)

if cmd == ["pr", "close"]:
    num = int(args[2])
    for pr in state["prs"]:
        if pr["number"] == num:
            pr["state"] = "closed"
            pr["close_comment"] = flag("--comment")
    save()
    sys.exit(0)

if cmd == ["issue", "list"]:
    st = flag("--state", "open")
    matching = [i for i in state["issues"] if i["state"] == st]
    save()
    print(json.dumps(matching))
    sys.exit(0)

if cmd == ["issue", "create"]:
    if state.get("fail_issue_create"):
        save()
        print("HTTP 410: Issues are disabled for this repo", file=sys.stderr)
        sys.exit(1)
    num = len(state["issues"]) + 1
    url = f"https://github.com/fiveclankers/BitChord/issues/{num}"
    state["issues"].append({
        "number": num,
        "url": url,
        "title": flag("--title"),
        "body": flag("--body"),
        "state": "open",
    })
    save()
    print(url)
    sys.exit(0)

if cmd == ["issue", "edit"]:
    num = int(args[2])
    for issue in state["issues"]:
        if issue["number"] == num:
            issue["title"] = flag("--title", issue["title"])
            issue["body"] = flag("--body", issue["body"])
    save()
    sys.exit(0)

if cmd == ["issue", "close"]:
    num = int(args[2])
    for issue in state["issues"]:
        if issue["number"] == num:
            issue["state"] = "closed"
            issue["close_comment"] = flag("--comment")
    save()
    sys.exit(0)

save()
print(f"Unhandled mock gh command: {args}", file=sys.stderr)
sys.exit(2)
"""


def run_git(cwd: Path, *args: str, email: str = "dev@example.com", name: str = "Dev") -> str:
    proc = subprocess.run(
        [
            "git",
            "-C",
            str(cwd),
            "-c",
            f"user.name={name}",
            "-c",
            f"user.email={email}",
            *args,
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    return proc.stdout.strip()


def write_files(root: Path, files: dict[str, str]) -> None:
    for rel, content in files.items():
        target = root / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")


def seed_minimal_bitchord_tree(root: Path) -> None:
    """Create minimal file set satisfying all BitChord/Aria fork invariants."""
    write_files(
        root,
        {
            ".github/workflows/fork-release.yml": "name: Fork Release\n# fiveclankers/BitChord\n",
            "scripts/stage-aria.sh": (
                "#!/usr/bin/env bash\n"
                "signer=85c203f00e3475c8799bd302c335aec272242676a2f6fb03ecffd0873b78f9c1\n"
                "pkg=io.github.fiveclankers.aria\n"
            ),
            "app/build.gradle.kts": (
                'applicationId = "io.github.fiveclankers.aria"\n'
                'buildConfigField("String", "UPDATE_APK_PREFIX", "\\"Aria-\\"")\n'
                'val revision = providers.gradleProperty("ariaRevision").orNull?.toInt() ?: 0\n'
                "versionCode = 100000 + revision\n"
                'versionName = "1.0.$revision"\n'
                'resValue("string", "app_name", "Aria Dev")\n'
            ),
            "app/src/main/AndroidManifest.xml": (
                '<manifest><application android:icon="@mipmap/ic_launcher">'
                '<data android:scheme="bitchord-connect" android:host="pair" />'
                "</application></manifest>\n"
            ),
            "app/src/dev/AndroidManifest.xml": '<manifest><application android:label="Aria Dev" /></manifest>\n',
            "app/src/main/res/mipmap-anydpi/ic_launcher.xml": (
                "<adaptive-icon><background android:drawable=\"@drawable/ic_launcher_background\" />"
                "<foreground android:drawable=\"@drawable/ic_launcher_foreground\" /></adaptive-icon>\n"
            ),
            "app/src/main/res/mipmap-anydpi/ic_launcher_round.xml": (
                "<adaptive-icon><background android:drawable=\"@drawable/ic_launcher_background\" />"
                "<foreground android:drawable=\"@drawable/ic_launcher_foreground\" /></adaptive-icon>\n"
            ),
            "app/src/main/res/drawable/ic_launcher_foreground.xml": '<bitmap android:src="@drawable/ic_launcher_aria" />\n',
            "app/src/main/res/drawable/ic_launcher_background.xml": '<shape color="#120F20" />\n',
            "app/src/main/res/values/strings.xml": '<resources><string name="app_name">Aria</string></resources>\n',
            "app/src/main/res/values-de/strings.xml": '<resources><string name="app_name">Aria</string></resources>\n',
            "app/src/main/java/com/music/bitchord/data/AppUpdateChecker.kt": (
                'private const val RELEASE_REPO = "fiveclankers/BitChord"\n'
                'if (BuildConfig.APPLICATION_ID == "com.dev.bitchord") return\n'
            ),
            "app/src/main/java/com/music/bitchord/connect/DesktopMirror.kt": "class DesktopMirror\n",
            "app/src/main/java/com/music/bitchord/connect/LanConnect.kt": "class LanConnect\n",
            "app/src/main/java/com/music/bitchord/connect/PcSpeaker.kt": "class PcSpeaker\n",
            "app/src/main/java/com/music/bitchord/data/navidrome/NavidromeMatcher.kt": "class NavidromeMatcher\n",
            "app/src/main/java/com/music/bitchord/ui/network/NetworkScreen.kt": "class NetworkScreen\n",
            "app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 1 }\n",
            "README.md": "# BitChord\n",
        },
    )


class SyncHarness:
    def __init__(self, tmp: Path) -> None:
        self.tmp = tmp
        self.tmp.mkdir(parents=True, exist_ok=True)
        self.upstream_bare = tmp / "upstream.git"
        self.origin_bare = tmp / "origin.git"
        self.upstream_work = tmp / "upstream-work"
        self.fork_work = tmp / "fork-work"
        self.gh_state_path = tmp / "gh-state.json"
        self.gh_bin = tmp / "mock-gh"

        self.gh_bin.write_text(MOCK_GH_SCRIPT, encoding="utf-8")
        self.gh_bin.chmod(0o755)
        self.reset_gh_state()

        subprocess.run(["git", "init", "--bare", "-b", "main", str(self.upstream_bare)], check=True, capture_output=True)
        subprocess.run(["git", "init", "--bare", "-b", "main", str(self.origin_bare)], check=True, capture_output=True)

        # Create shared upstream base commit
        subprocess.run(["git", "clone", str(self.upstream_bare), str(self.upstream_work)], check=True, capture_output=True)
        run_git(self.upstream_work, "checkout", "-B", "main")
        seed_minimal_bitchord_tree(self.upstream_work)
        run_git(self.upstream_work, "add", "-A")
        run_git(self.upstream_work, "commit", "-m", "initial upstream base")
        run_git(self.upstream_work, "push", "-u", "origin", "main")

        # Fork starts from upstream base + one fork-only commit
        subprocess.run(["git", "clone", str(self.upstream_bare), str(self.fork_work)], check=True, capture_output=True)
        run_git(self.fork_work, "remote", "set-url", "origin", str(self.origin_bare))
        write_files(self.fork_work, {"app/src/main/java/com/music/bitchord/ForkMarker.kt": "const val FORK = true\n"})
        run_git(self.fork_work, "add", "-A")
        run_git(self.fork_work, "commit", "-m", "fork commit")
        run_git(self.fork_work, "push", "-u", "origin", "main")

    def reset_gh_state(self, **overrides: object) -> None:
        state: dict[str, object] = {
            "calls": [],
            "dispatches": [],
            "prs": [],
            "issues": [],
            "fail_pr_create": False,
            "fail_issue_create": False,
            "fail_workflow_run": False,
        }
        state.update(overrides)
        self.gh_state_path.write_text(json.dumps(state, indent=2), encoding="utf-8")

    def gh_state(self) -> dict[str, object]:
        return json.loads(self.gh_state_path.read_text(encoding="utf-8"))

    def commit_upstream(self, files: dict[str, str], msg: str, executable: list[str] | None = None) -> str:
        write_files(self.upstream_work, files)
        for rel in executable or []:
            (self.upstream_work / rel).chmod(0o755)
        run_git(self.upstream_work, "add", "-A")
        run_git(self.upstream_work, "commit", "-m", msg)
        run_git(self.upstream_work, "push", "origin", "main")
        return run_git(self.upstream_work, "rev-parse", "HEAD")

    def fresh_clone(self, name: str, ref: str = "main") -> Path:
        dest = self.tmp / name
        subprocess.run(["git", "clone", str(self.origin_bare), str(dest)], check=True, capture_output=True)
        run_git(dest, "checkout", ref)
        return dest

    def run_prepare(self, clone: Path) -> tuple[int, dict[str, object], dict[str, str]]:
        report_path = self.tmp / f"report-{clone.name}.json"
        out_path = self.tmp / f"out-{clone.name}.txt"
        out_path.write_text("", encoding="utf-8")
        rc = sync.main(
            [
                "prepare",
                "--config",
                str(CONFIG_PATH),
                "--repo-dir",
                str(clone),
                "--report-out",
                str(report_path),
                "--github-output",
                str(out_path),
                "--upstream-url",
                str(self.upstream_bare),
                "--allow-file-protocol",
            ]
        )
        outputs: dict[str, str] = {}
        for line in out_path.read_text(encoding="utf-8").splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                outputs[k] = v
        return rc, json.loads(report_path.read_text(encoding="utf-8")), outputs

    def run_finalize(
        self,
        clone: Path,
        report_path: Path,
        *,
        verify_result: str = "success",
        dry_run: str = "false",
        force_pr: str = "false",
        expected_base_sha: str | None = None,
        expected_upstream_sha: str | None = None,
        expected_merge_tree: str | None = None,
    ) -> tuple[int, str]:
        summary = self.tmp / f"summary-{clone.name}.md"
        summary.write_text("", encoding="utf-8")
        prev = os.environ.get("MOCK_GH_STATE")
        os.environ["MOCK_GH_STATE"] = str(self.gh_state_path)
        argv = [
            "finalize",
            "--config",
            str(CONFIG_PATH),
            "--repo-dir",
            str(clone),
            "--report",
            str(report_path),
            "--verify-result",
            verify_result,
            "--dry-run",
            dry_run,
            "--force-pr",
            force_pr,
            "--run-url",
            "https://github.com/fiveclankers/BitChord/actions/runs/123",
            "--summary-file",
            str(summary),
            "--upstream-url",
            str(self.upstream_bare),
            "--gh-bin",
            str(self.gh_bin),
            "--allow-file-protocol",
        ]
        if expected_base_sha is not None:
            argv += ["--expected-base-sha", expected_base_sha]
        if expected_upstream_sha is not None:
            argv += ["--expected-upstream-sha", expected_upstream_sha]
        if expected_merge_tree is not None:
            argv += ["--expected-merge-tree", expected_merge_tree]
        try:
            rc = sync.main(argv)
        finally:
            if prev is None:
                os.environ.pop("MOCK_GH_STATE", None)
            else:
                os.environ["MOCK_GH_STATE"] = prev
        return rc, summary.read_text(encoding="utf-8")


class BitChordUpstreamSyncTests(unittest.TestCase):
    def test_review_link_when_github_disables_both_pr_and_issue_creation(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            h.reset_gh_state(fail_pr_create=True, fail_issue_create=True)
            h.commit_upstream({"scripts/rebuild.sh": "exit 0"}, "change build script")
            rc, _, out = h.run_prepare(h.fresh_clone("prep"))
            self.assertEqual(rc, 0)
            self.assertEqual(out["should_verify"], "false")
            fin = h.fresh_clone("fin", ref=out["base_sha"])
            code, summary = h.run_finalize(fin, Path(td) / "report-prep.json", verify_result="skipped")
            self.assertEqual(code, 1)
            self.assertIn("/compare/main...sync/upstream-main?expand=1", summary)
            self.assertEqual(run_git(h.origin_bare, "rev-parse", "refs/heads/main"), out["base_sha"])
            self.assertFalse(h.gh_state()["dispatches"])

    def test_do_not_close_unrelated_pr_with_same_branch_name(self) -> None:
        bot = {"login": "app/github-actions"}
        self.assertFalse(sync.owned_pull({"isCrossRepository": True, "author": bot}))
        self.assertFalse(sync.owned_pull({"isCrossRepository": False, "author": {"login": "alice"}}))
        self.assertTrue(sync.owned_pull({"isCrossRepository": False, "author": bot}))

    def test_live_repo_invariants_pass(self) -> None:
        rc = sync.main(["check-invariants", "--config", str(CONFIG_PATH), "--repo-dir", str(REPO_ROOT)])
        self.assertEqual(rc, 0)

    def test_glob_matching_semantics(self) -> None:
        self.assertIsNotNone(sync.match_any_glob("build.gradle.kts", ["*.gradle.kts"]))
        self.assertIsNone(sync.match_any_glob("app/build.gradle.kts", ["*.gradle.kts"]))
        self.assertIsNotNone(sync.match_any_glob("app/build.gradle.kts", ["**/*.gradle.kts"]))
        self.assertIsNotNone(sync.match_any_glob("app/src/main/a.kt", ["app/**"]))
        self.assertIsNone(sync.match_any_glob("apple/a.kt", ["app/**"]))
        self.assertIsNotNone(
            sync.match_any_glob(
                "app/src/main/res/mipmap-hdpi/ic_launcher.webp",
                ["app/src/main/res/mipmap-*/ic_launcher*.webp"],
            )
        )

    def test_up_to_date_has_no_side_effects(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            prep = h.fresh_clone("prep")
            rc, report, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)
            self.assertTrue(report["up_to_date"])
            self.assertEqual(out["up_to_date"], "true")
            self.assertEqual(out["should_verify"], "false")

            fin = h.fresh_clone("fin")
            frc, _ = h.run_finalize(fin, Path(td) / "report-prep.json", verify_result="skipped")
            self.assertEqual(frc, 0)
            self.assertEqual(h.gh_state()["calls"], [])

    def test_clean_safe_update_auto_merges_and_dispatches_release_and_cleans_stale_pr(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            # Seed a stale review PR + bot branch + fallback issue to verify automatic cleanup.
            h.reset_gh_state(
                prs=[{"isCrossRepository": False, "author": {"login": "app/github-actions"}, "number": 7, "url": "https://github.com/fiveclankers/BitChord/pull/7", "head": "sync/upstream-main", "base": "main", "state": "open", "body": ""}],
                issues=[{"number": 9, "url": "https://github.com/fiveclankers/BitChord/issues/9", "state": "open", "body": sync.ISSUE_TRACKING_MARKER}],
            )
            stale = h.fresh_clone("stale")
            run_git(stale, "checkout", "-b", "sync/upstream-main")
            run_git(stale, "commit", "--allow-empty", "-m", "old bot sync", email=sync.BOT_EMAIL, name=sync.BOT_NAME)
            run_git(stale, "push", "origin", "sync/upstream-main")

            up_sha = h.commit_upstream(
                {"app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 2 }\n"},
                "fix(karaoke): improve timing",
            )
            prep = h.fresh_clone("prep")
            rc, report, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)
            self.assertEqual(out["merge_status"], "clean")
            self.assertEqual(out["sensitive"], "false")
            self.assertEqual(out["invariants_ok"], "true")
            self.assertEqual(out["should_verify"], "true")
            self.assertEqual(out["needs_release"], "true")

            # Reconstruct in isolated verify clone
            ver = h.fresh_clone("ver", ref=out["base_sha"])
            vrc = sync.main(
                [
                    "reconstruct",
                    "--config",
                    str(CONFIG_PATH),
                    "--repo-dir",
                    str(ver),
                    "--base-sha",
                    out["base_sha"],
                    "--upstream-sha",
                    out["upstream_sha"],
                    "--expected-tree",
                    out["merge_tree"],
                    "--upstream-url",
                    str(h.upstream_bare),
                    "--check-policy",
                    "--allow-file-protocol",
                ]
            )
            self.assertEqual(vrc, 0)

            fin = h.fresh_clone("fin", ref=out["base_sha"])
            frc, summary = h.run_finalize(
                fin,
                Path(td) / "report-prep.json",
                verify_result="success",
                expected_base_sha=out["base_sha"],
                expected_upstream_sha=out["upstream_sha"],
                expected_merge_tree=out["merge_tree"],
            )
            self.assertEqual(frc, 0, summary)
            new_main = run_git(h.origin_bare, "rev-parse", "refs/heads/main")
            self.assertNotEqual(new_main, out["base_sha"])
            self.assertEqual(run_git(h.origin_bare, "rev-parse", f"{new_main}^2"), up_sha)
            # fork-release.yml dispatched
            state = h.gh_state()
            self.assertEqual(len(state["dispatches"]), 1)
            self.assertIn("fork-release.yml", state["dispatches"][0])
            self.assertIn("publish_release=true", state["dispatches"][0])
            # Stale PR, issue, and bot branch cleaned up
            self.assertEqual(state["prs"][0]["state"], "closed")
            self.assertEqual(state["issues"][0]["state"], "closed")
            refs = run_git(h.origin_bare, "for-each-ref", "--format=%(refname)")
            self.assertNotIn("refs/heads/sync/upstream-main", refs)

    def test_clean_non_release_update_skips_release_dispatch(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            h.commit_upstream({"README.md": "# BitChord updated docs\n"}, "docs: update README")
            prep = h.fresh_clone("prep")
            rc, report, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)
            self.assertEqual(out["should_verify"], "true")
            self.assertEqual(out["needs_release"], "false")

            fin = h.fresh_clone("fin", ref=out["base_sha"])
            frc, _ = h.run_finalize(fin, Path(td) / "report-prep.json", verify_result="success")
            self.assertEqual(frc, 0)
            self.assertEqual(h.gh_state()["dispatches"], [])

    def test_race_on_main_fails_closed_without_force_push_or_dispatch(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            h.commit_upstream(
                {"app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 3 }\n"},
                "fix(karaoke): race test",
            )
            prep = h.fresh_clone("prep")
            rc, _, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)

            # Simulate concurrent push to origin/main while verify ran
            racer = h.fresh_clone("racer")
            write_files(racer, {"README.md": "concurrent human push\n"})
            run_git(racer, "add", "-A")
            run_git(racer, "commit", "-m", "human commit on main")
            run_git(racer, "push", "origin", "main")
            racer_sha = run_git(racer, "rev-parse", "HEAD")

            fin = h.fresh_clone("fin", ref=out["base_sha"])
            frc, summary = h.run_finalize(fin, Path(td) / "report-prep.json", verify_result="success")
            self.assertEqual(frc, 1)
            self.assertIn("Concurrent Push", summary)
            self.assertEqual(run_git(h.origin_bare, "rev-parse", "refs/heads/main"), racer_sha)
            self.assertEqual(h.gh_state()["dispatches"], [])

    def test_conflict_routes_to_single_idempotent_review_pr(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            # Fork modifies KaraokeDevice.kt on main, upstream modifies same line differently
            forker = h.fresh_clone("forker")
            write_files(forker, {"app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 99 }\n"})
            run_git(forker, "add", "-A")
            run_git(forker, "commit", "-m", "fork change")
            run_git(forker, "push", "origin", "main")

            up_sha = h.commit_upstream(
                {"app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 42 }\n"},
                "upstream conflicting change",
            )
            prep = h.fresh_clone("prep")
            rc, report, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)
            self.assertEqual(out["merge_status"], "conflict")
            self.assertEqual(out["should_verify"], "false")
            self.assertIn("app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt", report["conflict_files"])

            fin1 = h.fresh_clone("fin1", ref=out["base_sha"])
            frc1, _ = h.run_finalize(fin1, Path(td) / "report-prep.json", verify_result="skipped")
            self.assertEqual(frc1, 0)
            # Review branch points cleanly at upstream_sha (no conflict markers committed)
            self.assertEqual(run_git(h.origin_bare, "rev-parse", "refs/heads/sync/upstream-main"), up_sha)
            self.assertEqual(len(h.gh_state()["prs"]), 1)

            # Second run on same state is idempotent (no duplicate PR, no pr edit)
            calls_before = len(h.gh_state()["calls"])
            fin2 = h.fresh_clone("fin2", ref=out["base_sha"])
            frc2, summary2 = h.run_finalize(fin2, Path(td) / "report-prep.json", verify_result="skipped")
            self.assertEqual(frc2, 0)
            self.assertIn("unchanged", summary2)
            self.assertEqual(len(h.gh_state()["prs"]), 1)
            new_calls = h.gh_state()["calls"][calls_before:]
            self.assertFalse(any(c[:2] in (["pr", "create"], ["pr", "edit"]) for c in new_calls))

    def test_sensitive_changes_and_invariants_and_failed_verify_route_to_pr(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            # 1. Executable script -> sensitive, should_verify=false
            h = SyncHarness(Path(td) / "case1")
            h.commit_upstream({"tools/new_helper": "#!/bin/sh\necho hi\n"}, "add executable tool", executable=["tools/new_helper"])
            prep = h.fresh_clone("prep")
            rc, report, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)
            self.assertEqual(out["sensitive"], "true")
            self.assertEqual(out["should_verify"], "false")
            reasons = report["sensitive_findings"][0]["reasons"]
            self.assertTrue(any("executable-mode" in r for r in reasons))

            # 1b. Symlink addition + dynamic fork-overlap -> sensitive, should_verify=false
            h_sym = SyncHarness(Path(td) / "case1b")
            os.symlink("README.md", h_sym.upstream_work / "link_to_readme")
            run_git(h_sym.upstream_work, "add", "-A")
            run_git(h_sym.upstream_work, "commit", "-m", "add symlink")
            run_git(h_sym.upstream_work, "push", "origin", "main")
            prep_sym = h_sym.fresh_clone("prep")
            rc_sym, report_sym, out_sym = h_sym.run_prepare(prep_sym)
            self.assertEqual(rc_sym, 0)
            self.assertEqual(out_sym["sensitive"], "true")
            self.assertEqual(out_sym["should_verify"], "false")
            self.assertTrue(any("symlink-mode" in r for r in report_sym["sensitive_findings"][0]["reasons"]))

            # 1c. Dynamic fork-overlap on a non-listed file -> sensitive, should_verify=false
            h_ov = SyncHarness(Path(td) / "case1c")
            forker = h_ov.fresh_clone("forker")
            write_files(forker, {"README.md": "# BitChord\n\nFork section at bottom\n"})
            run_git(forker, "add", "-A")
            run_git(forker, "commit", "-m", "fork touches README")
            run_git(forker, "push", "origin", "main")
            h_ov.commit_upstream({"README.md": "# BitChord Upstream Title\n"}, "upstream touches README")
            # Ensure clean non-overlapping hunks in a multi-line file instead of conflict
            h_ov2 = SyncHarness(Path(td) / "case1d")
            write_files(h_ov2.upstream_work, {"notes.txt": "line1\nline2\nline3\nline4\nline5\nline6\nline7\nline8\n"})
            run_git(h_ov2.upstream_work, "add", "-A")
            run_git(h_ov2.upstream_work, "commit", "-m", "add notes")
            run_git(h_ov2.upstream_work, "push", "origin", "main")
            # Sync fork to include notes.txt, then both sides touch non-overlapping lines
            f_ov = h_ov2.fresh_clone("f_ov")
            run_git(f_ov, "fetch", str(h_ov2.upstream_bare), "main")
            run_git(f_ov, "merge", "--no-ff", "--no-edit", "FETCH_HEAD")
            write_files(f_ov, {"notes.txt": "line1\nline2\nline3\nline4\nline5\nline6\nline7\nfork-line8\n"})
            run_git(f_ov, "add", "-A")
            run_git(f_ov, "commit", "-m", "fork edits line 8")
            run_git(f_ov, "push", "origin", "main")
            h_ov2.commit_upstream({"notes.txt": "up-line1\nline2\nline3\nline4\nline5\nline6\nline7\nline8\n"}, "upstream edits line 1")
            prep_ov = h_ov2.fresh_clone("prep")
            rc_ov, report_ov, out_ov = h_ov2.run_prepare(prep_ov)
            self.assertEqual(rc_ov, 0)
            self.assertEqual(out_ov["merge_status"], "clean")
            self.assertEqual(out_ov["sensitive"], "true")
            self.assertEqual(out_ov["should_verify"], "false")
            self.assertTrue(any("fork-overlap" in r for r in report_ov["sensitive_findings"][0]["reasons"]))

            # 2. Aria branding drift (new locale strings.xml with BitChord + raster launcher webp)
            h2 = SyncHarness(Path(td) / "case2")
            h2.commit_upstream(
                {
                    "app/src/main/res/values-nl/strings.xml": '<resources><string name="app_name">BitChord</string></resources>\n',
                    "app/src/main/res/mipmap-hdpi/ic_launcher.webp": "fakewebp",
                },
                "upstream adds locale and raster icon",
            )
            prep2 = h2.fresh_clone("prep")
            rc2, report2, out2 = h2.run_prepare(prep2)
            self.assertEqual(rc2, 0)
            self.assertEqual(out2["invariants_ok"], "false")
            self.assertEqual(out2["should_verify"], "false")
            joined = "\n".join(report2["invariant_failures"])
            self.assertIn("Aria branding drift", joined)
            self.assertIn("Forbidden file present", joined)

            # 3. Failed verify -> routed to PR, NOT merged to main
            h3 = SyncHarness(Path(td) / "case3")
            h3.commit_upstream(
                {"app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 5 }\n"},
                "clean change whose tests fail",
            )
            prep3 = h3.fresh_clone("prep")
            rc3, _, out3 = h3.run_prepare(prep3)
            self.assertEqual(rc3, 0)
            self.assertEqual(out3["should_verify"], "true")
            fin3 = h3.fresh_clone("fin", ref=out3["base_sha"])
            frc3, _ = h3.run_finalize(fin3, Path(td) / "case3/report-prep.json", verify_result="failure")
            self.assertEqual(frc3, 0)
            self.assertEqual(run_git(h3.origin_bare, "rev-parse", "refs/heads/main"), out3["base_sha"])
            self.assertEqual(len(h3.gh_state()["prs"]), 1)
            self.assertIn("verification-failure", h3.gh_state()["prs"][0]["body"])

    def test_pr_403_fallback_and_workflow_push_rejection_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            # A. PR creation 403 -> actionable single tracking issue with compare URL
            h = SyncHarness(Path(td) / "pr403")
            h.reset_gh_state(fail_pr_create=True)
            h.commit_upstream({"app/build.gradle.kts": h.upstream_work.joinpath("app/build.gradle.kts").read_text() + "// dep bump\n"}, "bump dep")
            prep = h.fresh_clone("prep")
            rc, _, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)
            self.assertEqual(out["sensitive"], "true")

            fin = h.fresh_clone("fin", ref=out["base_sha"])
            frc, summary = h.run_finalize(fin, Path(td) / "pr403/report-prep.json", verify_result="skipped")
            self.assertEqual(frc, 0)
            self.assertEqual(len(h.gh_state()["issues"]), 1)
            self.assertIn("/compare/main...sync/upstream-main?expand=1", h.gh_state()["issues"][0]["body"])
            self.assertIn("Fallback Tracking Issue", summary)

            # Re-run does not create a second issue
            fin2 = h.fresh_clone("fin2", ref=out["base_sha"])
            frc2, _ = h.run_finalize(fin2, Path(td) / "pr403/report-prep.json", verify_result="skipped")
            self.assertEqual(frc2, 0)
            self.assertEqual(len(h.gh_state()["issues"]), 1)

            # B. Workflow push rejection by GitHub (GITHUB_TOKEN lacks workflows permission) -> graceful fallback issue
            h2 = SyncHarness(Path(td) / "wfpush")
            hook = h2.origin_bare / "hooks/pre-receive"
            hook.write_text(
                "#!/bin/sh\n"
                "echo \"refusing to allow a GitHub App to create or update workflow '.github/workflows/check.yml' without 'workflows' permission\" >&2\n"
                "exit 1\n",
                encoding="utf-8",
            )
            hook.chmod(0o755)
            h2.commit_upstream({".github/workflows/check.yml": "name: Check\n# updated\n"}, "ci: update workflow")
            prep2 = h2.fresh_clone("prep")
            rc2, _, out2 = h2.run_prepare(prep2)
            self.assertEqual(rc2, 0)
            self.assertEqual(out2["sensitive"], "true")
            fin_wf = h2.fresh_clone("fin", ref=out2["base_sha"])
            frc_wf, _ = h2.run_finalize(fin_wf, Path(td) / "wfpush/report-prep.json", verify_result="skipped")
            self.assertEqual(frc_wf, 0)
            self.assertEqual(len(h2.gh_state()["issues"]), 1)
            self.assertIn("cannot push commits modifying `.github/workflows/**`", h2.gh_state()["issues"][0]["body"])

    def test_human_review_branch_is_never_clobbered_and_dry_run_is_readonly(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            human = h.fresh_clone("human")
            run_git(human, "checkout", "-b", "sync/upstream-main")
            run_git(human, "commit", "--allow-empty", "-m", "manual resolution in progress", email="alice@example.com", name="Alice")
            run_git(human, "push", "origin", "sync/upstream-main")
            human_sha = run_git(human, "rev-parse", "HEAD")

            h.commit_upstream({"scripts/new.sh": "#!/bin/sh\n"}, "add script")
            prep = h.fresh_clone("prep")
            rc, _, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)

            # Dry run makes zero writes
            fin_dry = h.fresh_clone("fin-dry", ref=out["base_sha"])
            drc, dry_summary = h.run_finalize(fin_dry, Path(td) / "report-prep.json", verify_result="skipped", dry_run="true")
            self.assertEqual(drc, 0)
            self.assertIn("Dry Run", dry_summary)
            self.assertEqual(h.gh_state()["calls"], [])

            # Finalize does NOT overwrite human branch; creates fallback notice issue
            fin = h.fresh_clone("fin", ref=out["base_sha"])
            frc, _ = h.run_finalize(fin, Path(td) / "report-prep.json", verify_result="skipped")
            self.assertEqual(frc, 0)
            self.assertEqual(run_git(h.origin_bare, "rev-parse", "refs/heads/sync/upstream-main"), human_sha)
            self.assertEqual(len(h.gh_state()["issues"]), 1)
            self.assertIn("refusing to overwrite human work", h.gh_state()["issues"][0]["body"])

    def test_force_pr_and_tree_tamper_rejection(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            h = SyncHarness(Path(td))
            h.commit_upstream(
                {"app/src/main/java/com/music/bitchord/playback/karaoke/KaraokeDevice.kt": "object KaraokeDevice { val v = 7 }\n"},
                "clean safe change",
            )
            prep = h.fresh_clone("prep")
            rc, _, out = h.run_prepare(prep)
            self.assertEqual(rc, 0)

            # Tampered expected tree must fail closed
            ver = h.fresh_clone("ver", ref=out["base_sha"])
            vrc = sync.main(
                [
                    "reconstruct",
                    "--config",
                    str(CONFIG_PATH),
                    "--repo-dir",
                    str(ver),
                    "--base-sha",
                    out["base_sha"],
                    "--upstream-sha",
                    out["upstream_sha"],
                    "--expected-tree",
                    "0" * 40,
                    "--upstream-url",
                    str(h.upstream_bare),
                    "--allow-file-protocol",
                ]
            )
            self.assertEqual(vrc, 1)

            # force_pr routes clean verified change to review PR instead of main
            fin = h.fresh_clone("fin", ref=out["base_sha"])
            frc, _ = h.run_finalize(fin, Path(td) / "report-prep.json", verify_result="success", force_pr="true")
            self.assertEqual(frc, 0)
            self.assertEqual(run_git(h.origin_bare, "rev-parse", "refs/heads/main"), out["base_sha"])
            self.assertEqual(len(h.gh_state()["prs"]), 1)
            self.assertIn("manual-force-pr", h.gh_state()["prs"][0]["body"])


if __name__ == "__main__":
    unittest.main()
