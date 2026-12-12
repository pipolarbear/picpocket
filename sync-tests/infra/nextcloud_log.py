"""Server-side WebDAV write barrier for the Nextcloud test container.

The Android app writes through the Nextcloud DocumentsProvider. Its own
`verifySettled` can succeed against the provider cache before the Nextcloud
client has flushed the actual WebDAV PUT to the server. Tests that read the
file immediately can therefore see the previous version.

The Nextcloud access log is written when the server has processed the request
and sent its status. Waiting for the matching PUT line is a server-side
acknowledgment: an event, not a fixed sleep or a repeated GET.
"""

from __future__ import annotations

import logging
import re
import subprocess
import threading
import time
from typing import Iterable, Optional
from urllib.parse import unquote

from infra.nextcloud import NEXTCLOUD_CONTAINER

logger = logging.getLogger(__name__)

_ACCESS_RE = re.compile(
    r'"(?P<method>[A-Z]+) (?P<path>\S+) HTTP/[0-9.]+" (?P<status>\d{3})'
)


class NextcloudWriteWatcher:
    """Block until the Nextcloud access log shows a completed WebDAV write.

    Usage: start it before the action, then wait after the action. The docker
    log stream runs on a background thread and sets a ``threading.Event`` when
    the server acknowledges the write.
    """

    def __init__(
        self,
        path: str,
        method: str = "PUT",
        since: Optional[float] = None,
    ):
        self.path = unquote(path)
        self.method = method
        self.since = time.time() if since is None else since
        self._event = threading.Event()
        self._stopped = threading.Event()
        self._error: Optional[BaseException] = None
        self._matched: Optional[str] = None
        self._recent: list[str] = []
        self._lock = threading.Lock()
        self._proc: Optional[subprocess.Popen[str]] = None
        self._thread: Optional[threading.Thread] = None

    def __enter__(self) -> "NextcloudWriteWatcher":
        self.start()
        return self

    def __exit__(self, *exc_info) -> None:
        self.close()

    def start(self) -> None:
        if self._thread is not None:
            return
        # Docker accepts a Unix timestamp for --since. Subtract one second so a
        # write issued just before start() is still in the stream; the caller
        # is responsible for choosing a baseline after any earlier writes.
        since = str(max(0, int(self.since) - 1))
        cmd = [
            "docker",
            "logs",
            "-f",
            "--since",
            since,
            NEXTCLOUD_CONTAINER,
        ]
        self._proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
        )
        self._thread = threading.Thread(
            target=self._run,
            name="nextcloud-write-watcher",
            daemon=True,
        )
        self._thread.start()

    def wait(self, timeout: float = 30.0) -> str:
        """Block until the write is acknowledged, and return its log line."""
        if not self._event.wait(timeout):
            raise TimeoutError(
                f"timed out after {timeout:.0f}s waiting for "
                f"{self.method} {self.path} in the Nextcloud access log; "
                f"recent log:\n{self._recent_text()}"
            )
        with self._lock:
            error = self._error
            matched = self._matched
        if error is not None:
            raise RuntimeError(
                f"Nextcloud access-log watcher failed for "
                f"{self.method} {self.path}: {error}"
            ) from error
        if matched is None:
            raise RuntimeError(
                f"Nextcloud access-log stream ended before "
                f"{self.method} {self.path}; recent log:\n{self._recent_text()}"
            )
        return matched

    def close(self) -> None:
        self._stopped.set()
        proc = self._proc
        if proc is not None and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()
        thread = self._thread
        if thread is not None:
            thread.join(timeout=2)

    def _run(self) -> None:
        try:
            proc = self._proc
            if proc is None or proc.stdout is None:
                raise RuntimeError("docker logs process did not start")
            self._consume(proc.stdout)
        except BaseException as exc:  # noqa: BLE001 - surface it in wait()
            with self._lock:
                self._error = exc
        finally:
            self._event.set()

    def _consume(self, lines: Iterable[str]) -> None:
        """Parse log lines until the expected write is acknowledged."""
        for raw in lines:
            if self._stopped.is_set():
                return
            line = raw.rstrip()
            with self._lock:
                self._recent.append(line)
                if len(self._recent) > 50:
                    self._recent.pop(0)
            if not self._matches(line):
                continue
            with self._lock:
                self._matched = line
            self._event.set()
            return

    def _matches(self, line: str) -> bool:
        match = _ACCESS_RE.search(line)
        if match is None:
            return False
        if match.group("method") != self.method:
            return False
        if not match.group("status").startswith("2"):
            return False
        return unquote(match.group("path")) == self.path

    def _recent_text(self) -> str:
        with self._lock:
            lines = list(self._recent)
        return "\n".join(lines[-20:])
