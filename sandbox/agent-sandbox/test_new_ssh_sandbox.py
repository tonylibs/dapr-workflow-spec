"""Offline regression checks; no Docker, credentials, or cluster access required."""

import contextlib
import io
import re
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

import new_ssh_sandbox as helper


class CodexAuthTests(unittest.TestCase):
    def test_copies_host_auth_file_and_secures_it(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            auth = home / ".codex" / "auth.json"
            auth.parent.mkdir()
            auth.write_text('{"tokens":{"access_token":"test-secret"}}', encoding="utf-8")
            with patch.object(helper, "run", return_value=subprocess.CompletedProcess([], 0)) as docker:
                helper.copy_codex_auth("sandbox-test", home)
            commands = [call.args[0] for call in docker.call_args_list]
            self.assertEqual(commands, [
                ["docker", "exec", "sandbox-test", "sh", "-c",
                 "umask 077; mkdir -p /root/.codex && chmod 700 /root/.codex"],
                ["docker", "cp", str(auth), "sandbox-test:/root/.codex/auth.json"],
                ["docker", "exec", "sandbox-test", "chmod", "600", "/root/.codex/auth.json"],
            ])
            self.assertNotIn("test-secret", repr(commands))

    def test_missing_auth_file_keeps_manual_login(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(helper, "run") as docker:
            with contextlib.redirect_stdout(io.StringIO()) as output:
                helper.copy_codex_auth("sandbox-test", Path(directory))
            docker.assert_not_called()
            self.assertIn("manual", output.getvalue())

    def test_copy_or_permission_failure_stops_setup_without_printing_credentials(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            auth = home / ".codex" / "auth.json"
            auth.parent.mkdir()
            auth.write_text('{"tokens":{"access_token":"test-secret"}}', encoding="utf-8")
            for failed_step in range(3):
                results = [subprocess.CompletedProcess([], 0)] * failed_step
                results.append(subprocess.CompletedProcess([], 1, stderr="test-secret"))
                with self.subTest(step=failed_step), patch.object(helper, "run", side_effect=results):
                    with self.assertRaisesRegex(RuntimeError, "Codex auth") as caught:
                        helper.copy_codex_auth("sandbox-test", home)
                    self.assertNotIn("test-secret", str(caught.exception))


class CredentialSetupTests(unittest.TestCase):
    def test_forwards_context7_api_key(self):
        result = subprocess.CompletedProcess([], 0, stdout="ok", stderr="")
        with patch.dict(helper.os.environ, {"CONTEXT7_API_KEY": "context7-test-key"}, clear=True), patch.object(
            helper.shutil, "which", return_value=None
        ), patch.object(helper.subprocess, "run", return_value=result) as docker_run:
            helper.forward_agent_tokens("sandbox-test")
        self.assertEqual(
            docker_run.call_args.kwargs["input"].splitlines(),
            ["CONTEXT7_API_KEY=context7-test-key"],
        )

    def test_forwards_exa_api_key(self):
        result = subprocess.CompletedProcess([], 0, stdout="ok", stderr="")
        with patch.dict(helper.os.environ, {"EXA_API_KEY": "exa-test-key"}, clear=True), patch.object(
            helper.shutil, "which", return_value=None
        ), patch.object(helper.subprocess, "run", return_value=result) as docker_run:
            helper.forward_agent_tokens("sandbox-test")
        self.assertEqual(
            docker_run.call_args.kwargs["input"].splitlines(),
            ["EXA_API_KEY=exa-test-key"],
        )

    def test_forwards_ghcr_pat(self):
        result = subprocess.CompletedProcess([], 0, stdout="ok", stderr="")
        with patch.dict(helper.os.environ, {"CR_PAT": "ghcr-test-pat"}, clear=True), patch.object(
            helper.shutil, "which", return_value=None
        ), patch.object(helper.subprocess, "run", return_value=result) as docker_run:
            helper.forward_agent_tokens("sandbox-test")
        self.assertEqual(
            docker_run.call_args.kwargs["input"].splitlines(),
            ["CR_PAT=ghcr-test-pat"],
        )

    def test_token_name_lists_match_across_sandbox_files(self):
        # Each list is hand-maintained; a name missing from one is dropped silently at runtime.
        expected = set(helper.AGENT_TOKEN_NAMES)
        auth_setup = (helper.SCRIPT_DIR / "agent-auth-setup.sh").read_text(encoding="utf-8")
        allowed = re.search(r'^ALLOWED_NAMES="([^"]*)"', auth_setup, re.MULTILINE).group(1).split()
        agent_env = (helper.SCRIPT_DIR / "agent-env.sh").read_text(encoding="utf-8")
        loaded = re.search(r"^\s*(CLAUDE_CODE_OAUTH_TOKEN\|[A-Z0-9_|]+)\)", agent_env, re.MULTILINE).group(1)
        dockerfile = (helper.SCRIPT_DIR / "Dockerfile").read_text(encoding="utf-8")
        permitted = re.search(r"'PermitUserEnvironment ([A-Z0-9_,]+)'", dockerfile).group(1)
        self.assertEqual(set(allowed) - {"GIT_USER_NAME", "GIT_USER_EMAIL"}, expected)
        self.assertEqual(set(loaded.split("|")), expected)
        self.assertEqual(set(permitted.split(",")), expected)

    def test_forwards_host_gh_login_and_git_identity(self):
        def host_run(command, *, check=True):
            values = {
                ("gh", "auth", "token"): "github-token\n",
                ("git", "config", "--global", "--get", "user.name"): "Jane Doe\n",
                ("git", "config", "--global", "--get", "user.email"): "jane@example.com\n",
            }
            return subprocess.CompletedProcess(command, 0, stdout=values[tuple(command)], stderr="")

        with patch.dict(helper.os.environ, {}, clear=True), patch.object(
            helper.shutil, "which", return_value="gh"
        ), patch.object(helper, "run", side_effect=host_run), patch.object(
            helper.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, stdout="ok", stderr="")
        ) as docker_run:
            helper.forward_agent_tokens("sandbox-test")
        self.assertEqual(
            docker_run.call_args.kwargs["input"].splitlines(),
            ["GH_TOKEN=github-token", "GIT_USER_NAME=Jane Doe", "GIT_USER_EMAIL=jane@example.com"],
        )

    def test_reports_docker_stdout_when_stderr_is_empty(self):
        result = subprocess.CompletedProcess([], 127, stdout="exec: agent-auth-setup: not found", stderr="")
        with patch.dict(helper.os.environ, {"CLAUDE_CODE_OAUTH_TOKEN": "test-secret"}, clear=True), patch.object(
            helper.subprocess, "run", return_value=result
        ):
            with self.assertRaisesRegex(RuntimeError, "agent-auth-setup: not found") as caught:
                helper.forward_agent_tokens("sandbox-test")
            self.assertIn("--pull-image", str(caught.exception))

    def test_reports_exit_code_without_output(self):
        result = subprocess.CompletedProcess([], 137, stdout="", stderr="")
        with patch.dict(helper.os.environ, {"CLAUDE_CODE_OAUTH_TOKEN": "test-secret"}, clear=True), patch.object(
            helper.subprocess, "run", return_value=result
        ):
            with self.assertRaisesRegex(RuntimeError, "exit code 137"):
                helper.forward_agent_tokens("sandbox-test")

    def test_does_not_expose_tokens_in_failure_output(self):
        result = subprocess.CompletedProcess([], 1, stdout="", stderr="rejected test-secret")
        with patch.dict(helper.os.environ, {"CLAUDE_CODE_OAUTH_TOKEN": "test-secret"}, clear=True), patch.object(
            helper.subprocess, "run", return_value=result
        ):
            with self.assertRaises(RuntimeError) as caught:
                helper.forward_agent_tokens("sandbox-test")
            self.assertNotIn("test-secret", str(caught.exception))

    def test_openai_api_key_does_not_configure_codex(self):
        with patch.dict(helper.os.environ, {"OPENAI_API_KEY": "test-secret"}, clear=True), patch.object(
            helper.shutil, "which", return_value=None
        ), patch.object(helper.subprocess, "run") as docker:
            with contextlib.redirect_stdout(io.StringIO()):
                helper.forward_agent_tokens("sandbox-test")
            docker.assert_not_called()


def fake_docker(containers):
    """Stand-in for helper.run over a {name: (running, published ports)} Docker state."""
    removed = []

    def run(command, *, check=True):
        args = command[1:]
        if args[:2] == ["ps", "--all"]:
            pattern = args[args.index("--filter") + 1].removeprefix("name=")
            names = [name for name in containers if pattern in name]
            return subprocess.CompletedProcess(command, 0, "\n".join(names), "")
        if args[0] == "ps" and "--filter" in args:
            port = args[args.index("--filter") + 1].removeprefix("publish=").removesuffix("/tcp")
            names = [name for name, (_, ports) in containers.items() if int(port) in ports]
            return subprocess.CompletedProcess(command, 0, "\n".join(names), "")
        if args[0] == "inspect":
            name = args[-1]
            if name not in containers:
                # Docker CLI 28's wording; older CLIs capitalise it.
                return subprocess.CompletedProcess(command, 1, "\n", f"error: no such object: {name}\n")
            running = "true" if containers[name][0] else "false"
            return subprocess.CompletedProcess(command, 0, running + "\n", "")
        if args[:2] == ["rm", "--force"]:
            removed.append(args[2])
            containers.pop(args[2], None)
            return subprocess.CompletedProcess(command, 0, args[2], "")
        raise AssertionError(f"unexpected docker call: {command}")

    return run, removed


class BridgeCleanupTests(unittest.TestCase):
    def test_removes_bridges_whose_sandbox_was_killed_or_stopped(self):
        run, removed = fake_docker({
            "dws-ssh-forward-killed": (True, [40001]),
            "dws-ssh-forward-stopped": (True, [40002]),
            "sandbox-stopped": (False, []),
            "dws-ssh-forward-live": (True, [40003]),
            "sandbox-live": (True, []),
        })
        with patch.object(helper, "run", side_effect=run):
            self.assertEqual(
                helper.remove_orphan_bridges(),
                ["dws-ssh-forward-killed", "dws-ssh-forward-stopped"],
            )
        self.assertEqual(removed, ["dws-ssh-forward-killed", "dws-ssh-forward-stopped"])

    def test_keeps_bridge_when_sandbox_state_is_unknown(self):
        def run(command, *, check=True):
            if command[1:3] == ["ps", "--all"]:
                return subprocess.CompletedProcess(command, 0, "dws-ssh-forward-x\n", "")
            if command[1] == "inspect":
                return subprocess.CompletedProcess(command, 1, "", "Cannot connect to the Docker daemon")
            raise AssertionError(f"unexpected docker call: {command}")

        with patch.object(helper, "run", side_effect=run):
            self.assertEqual(helper.remove_orphan_bridges(), [])

    def test_fixed_port_held_by_active_bridge_or_other_container_is_rejected(self):
        run, _ = fake_docker({
            "dws-ssh-forward-live": (True, [2222]),
            "sandbox-live": (True, []),
            "unrelated": (True, [2223]),
        })
        with patch.object(helper, "run", side_effect=run):
            with self.assertRaisesRegex(RuntimeError, "active bridge dws-ssh-forward-live"):
                helper.ensure_ssh_port_free(2222)
            with self.assertRaisesRegex(RuntimeError, "in use by unrelated"):
                helper.ensure_ssh_port_free(2223)
            helper.ensure_ssh_port_free(2224)


class StartupTests(unittest.TestCase):
    def test_waits_for_execd_before_provisioning_keys(self):
        ready = False

        def create(*args, **kwargs):
            nonlocal ready
            # SandboxSync.create only waits for execd when health checks are enabled.
            ready = not kwargs.get("skip_health_check", False)
            return sandbox

        def command_run(command):
            if not ready:
                raise ConnectionError("execd is still starting")
            return SimpleNamespace(exit_code=0)

        sandbox = SimpleNamespace(
            id="test-startup",
            commands=SimpleNamespace(run=command_run),
            files=SimpleNamespace(write_file=Mock()),
            kill=Mock(),
            close=Mock(),
        )
        with contextlib.ExitStack() as stack:
            stack.enter_context(patch.object(helper.sys, "argv", ["new_ssh_sandbox.py"]))
            stack.enter_context(patch.object(helper, "ensure_key_pair"))
            sweep = stack.enter_context(patch.object(helper, "remove_orphan_bridges", return_value=[]))
            stack.enter_context(patch.object(helper.Path, "read_text", side_effect=[
                helper.DEFAULT_CONFIG.read_text(encoding="utf-8"),
                "ssh-ed25519 test-public-key",
            ]))
            stack.enter_context(patch.object(helper.SandboxSync, "create", side_effect=create))
            stack.enter_context(patch.object(helper, "forward_agent_tokens"))
            stack.enter_context(patch.object(helper, "copy_codex_auth"))
            stack.enter_context(patch.object(helper, "allocate_ssh_port", return_value=22222))
            stack.enter_context(patch.object(helper, "docker_ip", return_value="172.17.0.2"))
            stack.enter_context(patch.object(helper, "run"))
            stack.enter_context(patch.object(helper, "wait_for_ssh"))
            output = stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
            self.assertEqual(helper.main(), 0)
            self.assertIn("Sandbox created: test-startup", output.getvalue())
            # Random-port runs sweep too, not only fixed-port ones.
            sweep.assert_called_once_with()


if __name__ == "__main__":
    unittest.main()
