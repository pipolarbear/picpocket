import json
import logging
import os
import re
import time
import xml.etree.ElementTree as ET
from typing import Optional

import uiautomator2 as u2

from .adb import AdbDevice
from .tracing import NetworkUnavailableError, SyncWatcher

logger = logging.getLogger(__name__)

APP_PACKAGE = "com.picpocket.app"

_BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def worker_root_folder() -> str:
    """The sync root folder the app selects in the SAF picker.

    Default worker roots at PicPocketTest itself; a parallel worker
    (NEXTCLOUD_SUBDIR=w1) roots at PicPocketTest/w1, which keeps its
    devices.json + sync-lock.json in a private subfolder of the shared Drive
    root.
    """
    subdir = os.environ.get("NEXTCLOUD_SUBDIR", "").strip()
    return f"PicPocketTest/{subdir}" if subdir else "PicPocketTest"


class UiDevice:
    def __init__(self, serial: str):
        self.d = u2.connect(serial)
        self.serial = serial
        self.adb = AdbDevice(serial)

    def open_app(self):
        current = {}
        for attempt in range(2):
            current = self.d.app_current()
            if current.get("package") == "com.google.android.permissioncontroller":
                # A permission dialog from a just-installed/reset app covers
                # PicPocket. Dismiss it; permissions are granted by conftest.
                logger.info("Dismissing system permission dialog on %s", self.serial)
                self.d.press("back")
                time.sleep(0.5)
                continue
            if current.get("package") == APP_PACKAGE:
                # Already foreground — skip the stop/start churn (saves ~3-5s
                # per call; open_app is invoked many times per test).
                self._go_home(timeout=10.0)
            else:
                self.d.app_stop(APP_PACKAGE)
                self.wait_for_process_exit()
                self.d.app_start(APP_PACKAGE)
                deadline = time.time() + 15.0
                while time.time() < deadline:
                    current = self.d.app_current()
                    if current.get("package") == APP_PACKAGE:
                        break
                    time.sleep(1)
                self._go_home(timeout=15.0)
            current = self.d.app_current()
            if current.get("package") == APP_PACKAGE:
                logger.info("App opened on %s", self.serial)
                return
            logger.error(
                "App not in foreground after open_app attempt %d (current=%s) on %s",
                attempt + 1, current, self.serial,
            )
            self.d.app_start(APP_PACKAGE)
            time.sleep(1)
        raise RuntimeError(
            f"PicPocket did not reach the foreground after open_app "
            f"(current={current}) on {self.serial}"
        )

    def open_settings(self, timeout: float = 20.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.tap_text_by_bounds("Settings", timeout=5.0):
                if self.hierarchy_contains("Settings", timeout=0.2, kind="text", exact=True):
                    logger.debug("Settings opened on %s", self.serial)
                    return True
            self._go_home(timeout=8.0)
        # The Settings icon lives on the app's home screen. Get back there and
        # try once more. Use _go_home (not open_app): it only relaunches if the
        # app is genuinely not running, so a transient in-memory SyncState
        # error (e.g. "Wrong passphrase") set by a gating sync survives.
        self._go_home(timeout=15.0)
        if self.tap_text_by_bounds("Settings", timeout=5.0):
            if self.hierarchy_contains("Settings", timeout=0.5, kind="text", exact=True):
                logger.debug("Settings opened after returning home on %s", self.serial)
                return True
        logger.error("Settings screen did not open on %s", self.serial)
        return False

    def _adb_tap(self, text: str, timeout: float = 10.0) -> bool:
        """Tap a text element via `adb shell input tap` (more reliable than
        uiautomator2 .click(), which can hit stale/non-rendered nodes).

        Mirrors test_saf_to_drive._adb_tap, which provisioned the reliable
        sync-trigger path.
        """
        return self._adb_tap_selector("text", text, timeout)

    def _adb_tap_desc(self, description: str, timeout: float = 10.0) -> bool:
        return self._adb_tap_selector("description", description, timeout)

    def tap_text_by_bounds(self, text: str, timeout: float = 10.0) -> bool:
        """Tap a visible, enabled node by reading the hierarchy dump directly.

        uiautomator's text/description selectors can miss Compose nodes that
        are present in the latest accessibility tree. Reading the dump and
        tapping the node's bounds avoids that selector race.
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                root = ET.fromstring(self.d.dump_hierarchy())
                width, height = self.d.window_size()
            except Exception:  # noqa: BLE001 - snapshot may be transient
                time.sleep(0.5)
                continue
            for node in root.iter("node"):
                if text not in (node.get("text"), node.get("content-desc")):
                    continue
                if node.get("visible-to-user") != "true" or node.get("enabled") != "true":
                    continue
                match = _BOUNDS_RE.match(node.get("bounds") or "")
                if not match:
                    continue
                x1, y1, x2, y2 = map(int, match.groups())
                if x2 <= x1 or y2 <= y1:
                    continue
                cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
                if not (0 <= cx < width and 0 <= cy < height):
                    continue
                self.adb.shell(f"input tap {cx} {cy}")
                time.sleep(0.5)
                return True
            time.sleep(0.5)
        return False

    def hierarchy_contains(self, text: str, timeout: float = 10.0, kind: str = "text",
                           exact: bool = False) -> bool:
        """Wait for a text or content-description node in the hierarchy dump.

        Selectors can miss Compose nodes that are present in the latest
        accessibility tree; the dump is the source of truth. Set exact=True
        when a substring would match a different screen (e.g. the folder
        "PicPocketTest" on the Sync screen matches a substring "PicPocket").
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                root = ET.fromstring(self.d.dump_hierarchy())
            except Exception:  # noqa: BLE001 - snapshot may be transient
                time.sleep(0.5)
                continue
            for node in root.iter("node"):
                value = node.get("text") if kind == "text" else node.get("content-desc")
                if value and ((value == text) if exact else (text in value)):
                    return True
            time.sleep(0.5)
        return False

    def hierarchy_text_starting_with(self, prefix: str, timeout: float = 10.0) -> Optional[str]:
        """Return the first text node starting with [prefix], or None."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                root = ET.fromstring(self.d.dump_hierarchy())
            except Exception:  # noqa: BLE001 - snapshot may be transient
                time.sleep(0.5)
                continue
            for node in root.iter("node"):
                value = node.get("text") or ""
                if value.startswith(prefix):
                    return value
            time.sleep(0.5)
        return None

    def _adb_tap_selector(self, key: str, value: str, timeout: float = 10.0) -> bool:
        deadline = time.time() + timeout
        while time.time() < deadline:
            el = self.d(**{key: value})
            if el.exists:
                try:
                    info = self.d.jsonrpc.objInfo(el.selector)
                except Exception:  # noqa: BLE001 - selector may be stale
                    time.sleep(0.5)
                    continue
                b = info["bounds"]
                cx = (b["left"] + b["right"]) // 2
                cy = (b["top"] + b["bottom"]) // 2
                self.adb.shell(f"input tap {cx} {cy}")
                time.sleep(0.5)
                return True
            time.sleep(0.5)
        return False

    def trigger_sync(self) -> bool:
        """Trigger a sync, preferring the debug broadcast receiver.

        Sends `am broadcast -a com.picpocket.app.action.SYNC_NOW` (Phase B
        receiver in the debug build) and waits ~8s for a real
        "performSync: starting" logcat line. Returns True when the broadcast
        path worked; otherwise falls back to the UI dance and returns False.
        The broadcast path skips the stop/start + settings navigation that
        cost ~15-25s per sync on older tests.
        """
        # Explicit component (-n), not an implicit broadcast: on Android 8+ a
        # manifest-declared receiver in a targetSdk 34 app is never delivered
        # an implicit broadcast, but an explicit-component broadcast always is.
        watcher = SyncWatcher(self.adb)
        for attempt in range(3):
            self.adb.shell(
                "am broadcast -n com.picpocket.app/.debug.TestSyncTriggerReceiver "
                "-a com.picpocket.app.action.SYNC_NOW"
            )
            try:
                watcher.wait_for_start(timeout=8.0)
                logger.info("Sync triggered via broadcast on %s", self.serial)
                return True
            except TimeoutError:
                # wait_for_start raises when the app refused to start a sync.
                # The common cause is "already syncing": the isSyncing guard
                # rejected the broadcast because another sync is in flight
                # (active reconcile, or a retry-backoff sleep that holds the
                # guard while sleeping). Wait that sync out (the debug
                # receiver resets the backoff, so a re-broadcast runs fresh),
                # then re-broadcast. Any other cause falls through to the UI
                # dance below.
                if watcher.had_sync_denied_but_running():
                    logger.warning(
                        "Sync already in progress on %s (attempt %d); waiting it out and re-triggering",
                        self.serial, attempt + 1,
                    )
                    try:
                        watcher.wait_for_sync(timeout=90.0)
                    except TimeoutError:
                        logger.warning(
                            "In-flight sync did not complete within 90s on %s", self.serial
                        )
                    continue
                break
        logger.warning("Broadcast did not start a sync on %s; falling back to UI", self.serial)
        if not self.open_sync_screen():
            logger.warning("Sync screen not reachable on %s", self.serial)
            return False
        if self.hierarchy_contains("Enable sync to start syncing", timeout=0.5, kind="text"):
            if self.tap_text_by_bounds("Toggle sync", timeout=3.0):
                deadline = time.time() + 5.0
                while (time.time() < deadline
                       and self.hierarchy_contains("Enable sync to start syncing",
                                                   timeout=0.2, kind="text")):
                    time.sleep(0.5)
        if self._adb_tap("Sync Now", timeout=5.0):
            try:
                SyncWatcher(self.adb).wait_for_start(timeout=10.0)
                logger.info("Sync Now tapped (adb) on %s", self.serial)
            except TimeoutError:
                logger.warning("Sync Now tapped but no sync start on %s", self.serial)
        else:
            logger.warning("Sync Now button not found on %s", self.serial)
        return False

    def import_pdf(self, pdf_name: str, timeout: float = 30.0):
        # open_app guarantees PicPocket is in front (relaunching if a previous
        # import left it backgrounded); otherwise the Import button lookup
        # silently no-ops and the doc never lands.
        self.open_app()
        if not self.tap_text_by_bounds("Import PDF", timeout=10.0):
            logger.warning(
                "Import PDF button not found on %s (current=%s); retrying after home",
                self.serial, self.d.app_current(),
            )
            self._go_home(timeout=5.0)
            if not self.tap_text_by_bounds("Import PDF", timeout=5.0):
                raise RuntimeError(
                    f"Import PDF button not found on {self.serial} "
                    f"(current={self.d.app_current()})"
                )
        # Wait for the SAF picker to come up instead of sleeping a fixed 3s
        # (fast when the picker is warm, and no worse when it is cold).
        if not self.d(description="Show roots").wait(timeout=10.0):
            logger.info("SAF picker did not surface 'Show roots' (may already be open)")
        current = self.d.app_current()
        if current.get("package") != "com.google.android.documentsui":
            logger.error(
                "SAF picker not foreground on %s (current=%s); reopening import",
                self.serial, current,
            )
            self.open_app()
            if not self.tap_text_by_bounds("Import PDF", timeout=10.0):
                raise RuntimeError(
                    f"Import PDF button not found after reopen on {self.serial} "
                    f"(current={self.d.app_current()})"
                )
            if not self.d(description="Show roots").wait(timeout=10.0):
                logger.info("SAF picker did not surface 'Show roots' after reopen")
            current = self.d.app_current()
            if current.get("package") != "com.google.android.documentsui":
                raise RuntimeError(
                    f"SAF picker not foreground on {self.serial} "
                    f"(current={current})"
                )
        self._navigate_saf(pdf_name, timeout)
        logger.info("PDF '%s' imported on %s", pdf_name, self.serial)

    def debug_set_access(self, doc_id: str, at_ms: int) -> None:
        self.adb.shell(
            "am broadcast -n com.picpocket.app/.debug.TestSyncTriggerReceiver "
            "-a com.picpocket.app.action.TEST_SET_ACCESS "
            f"--es document_id {doc_id} --el at {int(at_ms)}",
            timeout=10,
        )

    def debug_set_retention(self, days: int) -> None:
        self.adb.shell(
            "am broadcast -n com.picpocket.app/.debug.TestSyncTriggerReceiver "
            "-a com.picpocket.app.action.TEST_SET_RETENTION "
            f"--ei days {int(days)}",
            timeout=10,
        )

    def debug_set_policy(self, doc_id: str, policy: str) -> None:
        self.adb.shell(
            "am broadcast -n com.picpocket.app/.debug.TestSyncTriggerReceiver "
            "-a com.picpocket.app.action.TEST_SET_POLICY "
            f"--es document_id {doc_id} --es policy {policy}",
            timeout=10,
        )

    def open_sync_screen(self, timeout: float = 15.0) -> bool:
        """Open Settings -> Sync, retrying until the Sync screen is up.

        The Sync row is tapped from the hierarchy bounds because the text
        selector can miss it; the top status card confirms the screen.
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.open_settings() and self.tap_text_by_bounds("Sync", timeout=3.0):
                check = time.time() + 5.0
                while time.time() < check:
                    if (self.hierarchy_contains("Sync setup", timeout=0.5, kind="text", exact=True)
                            or self.hierarchy_contains("Set up sync", timeout=0.5, kind="text", exact=True)):
                        return True
                    time.sleep(0.5)
            self._go_home(timeout=8.0)
        return False

    def ensure_drive_configured(self, timeout: float = 120.0):
        self.open_app()
        if not self.open_sync_screen():
            logger.warning("Sync screen did not open on %s", self.serial)
            return
        if self.tap_text_by_bounds("Configure manually", timeout=5.0):
            pass
        elif self.tap_text_by_bounds("Select Folder", timeout=2.0):
            pass
        else:
            logger.info("Drive sync already configured on %s", self.serial)
            self.d.press("back")
            return
        watcher = SyncWatcher(self.adb)
        watcher.arm()
        try:
            self._select_nextcloud_root(timeout)
        except TimeoutError:
            # A stray back/tap can cancel DocumentsUI. The app then shows
            # "Folder selection cancelled" with Try Again; retry once, exactly
            # what a user would do. If the picker returned to a different
            # foreground app (custom launchers do this), reopen the app and
            # the manual setup flow instead of failing on the wrong screen.
            if self.tap_text_by_bounds("Try Again", timeout=3.0):
                logger.warning(
                    "Folder selection was cancelled on %s; retrying after Try Again",
                    self.serial,
                )
            else:
                logger.warning(
                    "SAF picker disappeared on %s; reopening sync setup",
                    self.serial,
                )
                self.open_app()
                if not self.open_sync_screen():
                    raise
                if not (
                    self.tap_text_by_bounds("Configure manually", timeout=5.0)
                    or self.tap_text_by_bounds("Select Folder", timeout=2.0)
                    or self.tap_text_by_bounds("Try Again", timeout=2.0)
                ):
                    raise
            self._select_nextcloud_root(timeout)
        self.tap_text_by_bounds("ALLOW", timeout=15.0)
        if self.hierarchy_contains("Enable sync to start syncing", timeout=0.5, kind="text"):
            # Current builds enable sync as soon as the folder is picked;
            # only toggle when the app is still showing the OFF hint.
            self.tap_text_by_bounds("Toggle sync", timeout=5.0)
        # Folder selection auto-enables and starts a sync. Wait for it to
        # finish so the test's own sync does not collide with the auto-sync.
        try:
            watcher.wait_for_sync(timeout=60.0)
        except TimeoutError:
            logger.warning(
                "Auto-sync after folder selection did not complete on %s",
                self.serial,
            )
        self._go_home(timeout=10.0)
        logger.info("Drive configured on %s", self.serial)

    def assert_doc_exists(self, title: str, timeout: float = 5.0) -> bool:
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.d(text=title).exists:
                logger.info("Document '%s' visible on %s", title, self.serial)
                return True
            time.sleep(0.5)
        logger.warning("Document '%s' not found on %s after %.1fs", title, self.serial, timeout)
        return False

    def page_file_exists(self, doc_id: str, filename: str, timeout: float = 20.0) -> bool:
        deadline = time.time() + timeout
        while time.time() < deadline:
            out = self.adb.shell(
                f"run-as {APP_PACKAGE} ls files/documents/{doc_id}/ 2>/dev/null || true",
                timeout=5,
            )
            if filename in (out or "").split():
                logger.info("Page file '%s' present on %s", filename, self.serial)
                return True
            time.sleep(2)
        logger.warning(
            "Page file '%s' not found for doc %s on %s", filename, doc_id, self.serial
        )
        return False

    def page_file_size(self, doc_id: str, filename: str) -> Optional[int]:
        """Return the local size in bytes of a page file, or None if missing.

        Uses `wc -c <file>` (argument form), NOT `wc -c < <file>`: the shell
        redirection is resolved by the outer adb shell (the `shell` user),
        which cannot open the app's private data dir, so run-as never even
        runs. As an argument, the path is resolved under run-as as the app
        user and works.
        """
        out = self.adb.shell(
            f"run-as {APP_PACKAGE} wc -c files/documents/{doc_id}/{filename} 2>/dev/null || true",
            timeout=5,
        )
        out = (out or "").strip()
        if not out:
            return None
        parts = out.split()
        if not parts or not parts[0].isdigit():
            return None
        return int(parts[0])

    def local_page_sizes(self, doc_id: str) -> dict[str, int]:
        """Return {filename: size} for the files in a document directory."""
        # The glob must be expanded by a shell running as the app user; the
        # outer adb shell cannot read the app's private data directory.
        out = self.adb.shell(
            f"run-as {APP_PACKAGE} sh -c 'wc -c files/documents/{doc_id}/* 2>/dev/null || true'",
            timeout=10,
        )
        sizes: dict[str, int] = {}
        for line in (out or "").splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[0].isdigit():
                sizes[parts[-1].split("/")[-1]] = int(parts[0])
        return sizes

    def wait_for_local_pages(self, doc_id: str, timeout: float = 60.0) -> bool:
        """Wait until every page in the newest metadata has a non-empty file.

        The import writes page metadata one page at a time; a force-stop must
        only interrupt the upload, not a page that is still being written.
        """
        deadline = time.time() + timeout
        last: Optional[tuple] = None
        while time.time() < deadline:
            meta = self.read_device_metadata(doc_id)
            pages = [
                page for page in (meta or {}).get("pages") or []
                if page.get("filename")
            ]
            if pages:
                sizes = self.local_page_sizes(doc_id)
                seen: set[str] = set()
                missing: list[str] = []
                mismatched: list[tuple] = []
                for page in pages:
                    name = page["filename"]
                    if name in seen:
                        continue
                    seen.add(name)
                    actual = sizes.get(name, 0)
                    if actual <= 0:
                        missing.append(name)
                        continue
                    expected = page.get("fileSizeBytes") or 0
                    if expected > 0 and actual != expected:
                        mismatched.append((name, actual, expected))
                last = (len(seen), missing, mismatched)
                if not missing and not mismatched:
                    return True
            time.sleep(2)
        logger.warning(
            "Local pages incomplete for %s on %s: %s", doc_id, self.serial, last
        )
        return False

    def read_device_metadata(self, doc_id: str) -> Optional[dict]:
        """Read the newest metadata.{V}.{P}.json for a doc from device storage."""
        out = self.adb.shell(
            f"run-as {APP_PACKAGE} ls files/documents/{doc_id}/ 2>/dev/null || true",
            timeout=5,
        )
        names = [
            n for n in (out or "").split()
            if re.match(r"metadata\.\d+\.\d+\.json$", n)
        ]
        if not names:
            logger.warning("No versioned metadata for doc %s on %s", doc_id, self.serial)
            return None
        newest = max(names, key=lambda n: int(n.split(".")[1]))
        content = self.adb.shell(
            f"run-as {APP_PACKAGE} cat files/documents/{doc_id}/{newest} 2>/dev/null || true",
            timeout=5,
        )
        if not content:
            logger.warning(
                "Device metadata %s empty for doc %s on %s", newest, doc_id, self.serial
            )
            return None
        try:
            return json.loads(content)
        except json.JSONDecodeError as e:
            logger.warning(
                "Device metadata %s unparseable for %s: %s", newest, doc_id, e
            )
            return None

    def list_local_docs(self) -> list[tuple[str, str]]:
        """Return [(name, doc_id)] for every document in local storage.

        Doc ids are the UUID directory names under files/documents; each
        newest metadata file carries the doc's `name`. Confirms the doc
        really landed in the store, independent of what the home UI renders.
        """
        out = self.adb.shell(
            f"run-as {APP_PACKAGE} ls files/documents/ 2>/dev/null || true",
            timeout=5,
        )
        result = []
        for did in (out or "").split():
            meta = self.read_device_metadata(did)
            if meta and meta.get("name"):
                result.append((meta["name"], did))
        return result

    def find_local_doc(self, name: str) -> Optional[str]:
        """Return the local doc id whose stored name matches, or None."""
        for stored_name, doc_id in self.list_local_docs():
            if stored_name == name:
                return doc_id
        logger.warning("Local doc '%s' not found on %s", name, self.serial)
        return None

    def wait_for_local_doc(self, needle: str, timeout: float = 120.0,
                           expected_pages: Optional[int] = None) -> Optional[str]:
        """Wait until a document whose stored name contains [needle] exists.

        The import creates the document record before the first page and bumps
        the metadata version once per page. Waiting only for the record is
        therefore enough for a sync trigger, but not for a test that kills the
        app: the import is still running and its remaining pages are lost on a
        force-stop. Pass expected_pages to wait until the newest metadata lists
        that many pages, i.e. the import has finished.
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            for stored_name, doc_id in self.list_local_docs():
                if needle not in stored_name:
                    continue
                if expected_pages is None:
                    return doc_id
                meta = self.read_device_metadata(doc_id)
                if len((meta or {}).get("pages") or []) >= expected_pages:
                    return doc_id
            time.sleep(2)
        logger.warning(
            "Local doc containing '%s' not found on %s%s",
            needle, self.serial,
            f" with {expected_pages} pages" if expected_pages is not None else "",
        )
        return None

    def wait_for_network(self, up: bool, host: str = "10.0.2.2", timeout: float = 30.0) -> bool:
        """Wait until [host] is reachable/unreachable via ICMP."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            out = self.adb.shell(f"ping -c 1 -W 1 {host} 2>/dev/null || true", timeout=5) or ""
            reachable = "1 received" in out
            if reachable == up:
                return True
            time.sleep(1)
        return False

    def app_network_state(self) -> Optional[bool]:
        """True when Android has an active default network; None when unknown.

        This is the state the app's DriveConnectivityChecker sees. ICMP alone
        is not enough: `svc data disable` can kill the route while the active
        network (and NET_CAPABILITY_INTERNET) remains visible to the app.
        """
        try:
            out = self.adb.shell(
                "dumpsys connectivity 2>/dev/null | "
                "grep 'Active default network'",
                timeout=10,
            )
        except Exception:  # noqa: BLE001 - unknown is safer than claiming offline
            return None
        if not out:
            return None
        return "Active default network: none" not in out

    def is_app_network_offline(self) -> bool:
        return self.app_network_state() is False

    def wait_for_app_network(self, online: bool, timeout: float = 300.0) -> bool:
        """Wait for the app-visible network state, with ICMP for the online case."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            state = self.app_network_state()
            if state is not None and state == online:
                if not online:
                    return True
                # Online also needs the route the sync server uses.
                out = self.adb.shell(
                    "ping -c 1 -W 1 10.0.2.2 2>/dev/null || true", timeout=5,
                ) or ""
                if "1 received" in out:
                    return True
            time.sleep(1)
        return False

    def set_app_network(self, online: bool, timeout: float = 90.0) -> None:
        """Put the emulator into the app-visible online/offline state.

        Uses airplane mode, which removes the active default network instead of
        only breaking the ICMP route. Airplane mode off then restores the
        stabilized cellular/eth0 path.
        """
        if online:
            self.adb.shell("cmd connectivity airplane-mode disable", timeout=15)
            self.adb.shell("svc data enable", timeout=15)
            self.adb.shell("svc wifi disable", timeout=15)
        else:
            self.adb.shell("cmd connectivity airplane-mode enable", timeout=15)
        if not self.wait_for_app_network(online, timeout=timeout):
            raise NetworkUnavailableError(
                f"Could not set app network online={online} on {self.serial}; "
                f"active state={self.app_network_state()}",
            )

    def wait_for_process_exit(self, package: str = APP_PACKAGE, timeout: float = 10.0) -> bool:
        """Wait until [package] has no running process."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            if not (self.adb.shell(f"pidof {package} 2>/dev/null || true", timeout=5) or "").strip():
                return True
            time.sleep(0.5)
        return False

    def _go_home(self, timeout: float = 10.0):
        deadline = time.time() + timeout
        back_presses = 0
        while time.time() < deadline:
            current = self.d.app_current()
            if current.get("package") != APP_PACKAGE:
                # Not our app in front. Press back a couple of times to dismiss
                # any system picker/dialog covering it; if it still isn't
                # foreground, relaunch it — it may have been backgrounded or
                # killed between steps (e.g. across the SAF picker), and
                # pressing back into the launcher never recovers.
                if back_presses < 2:
                    self.d.press("back")
                    back_presses += 1
                    time.sleep(0.5)
                    continue
                logger.warning(
                    "App not foreground in _go_home (current=%s); relaunching on %s",
                    current, self.serial,
                )
                self.d.app_start(APP_PACKAGE)
                deadline = time.time() + 10.0
                back_presses = 0
                continue
            back_presses = 0
            if (self.hierarchy_contains("PicPocket", timeout=0.2, kind="text", exact=True)
                    or self.hierarchy_contains("No documents yet", timeout=0.2, kind="text", exact=True)):
                return
            if self.hierarchy_contains("PicPocket", timeout=3.0, kind="text", exact=True):
                return
            self.d.press("back")
            time.sleep(0.5)

    def _navigate_saf(self, target_file: str, timeout: float):
        """Select one file in the SAF picker.

        Every tap goes through _tap_retry: the picker re-renders its roots list
        while the drawer animates, so a node located by `.exists` can be stale
        by the time `.click()` reads its bounds (StaleObjectException).
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self._tap_retry(lambda: self.d(text=target_file), target_file, timeout=5.0):
                logger.info("SAF: selected file '%s' on %s", target_file, self.serial)
                return

            # Downloads is either already on screen or inside the roots drawer.
            if self._tap_retry(lambda: self.d(text="Downloads"), "Downloads", timeout=5.0):
                continue
            if self._tap_retry(
                lambda: self.d(description="Show roots"), "Show roots", timeout=5.0,
            ):
                self._tap_retry(lambda: self.d(text="Downloads"), "Downloads", timeout=5.0)
            time.sleep(1)
        raise TimeoutError(f"Could not find '{target_file}' in SAF picker")

    def _tap_retry(self, find, description: str, timeout: float = 15.0):
        """Find and tap an element, retrying while the SAF picker UI settles.

        uiautomator2 raises RPCUnknownError/StaleObjectException when a node
        is re-rendered between lookup and tap (e.g. the roots drawer is still
        animating). Re-locate the node each attempt until it settles.
        """
        deadline = time.time() + timeout
        last_err = None
        while time.time() < deadline:
            try:
                el = find()
                if el.exists:
                    el.click(timeout=5)
                    return True
            except Exception as exc:  # noqa: BLE001 - uiautomator stale/RPC variants
                last_err = exc
                time.sleep(0.5)
                continue
            time.sleep(0.5)
        logger.error("SAF: could not tap '%s' on %s: %s", description, self.serial, last_err)
        return False

    def _saf_breadcrumbs(self) -> Optional[list[str]]:
        """Return the SAF picker breadcrumb titles, root first.

        None means the picker hierarchy could not be read this second (for
        example while DocumentsUI is loading a provider); an empty list means
        it was read successfully and has no breadcrumbs.
        """
        breadcrumb_id = "com.google.android.documentsui:id/breadcrumb_text"
        try:
            root = ET.fromstring(self.d.dump_hierarchy())
        except Exception:  # noqa: BLE001 - a dump can race a provider load
            root = None
        if root is not None:
            crumbs = []
            for node in root.iter("node"):
                if node.get("resource-id") != breadcrumb_id:
                    continue
                text = (node.get("text") or "").strip()
                if text:
                    crumbs.append(text)
            return crumbs
        # The dump RPC waits for an idle window and can time out while
        # DocumentsUI is loading a provider; the accessibility selectors still
        # answer, so read the breadcrumb nodes through them instead.
        try:
            count = len(self.d(resourceId=breadcrumb_id))
            crumbs = []
            for i in range(count):
                el = self.d(resourceId=breadcrumb_id, instance=i)
                if el.exists:
                    text = (el.get_text() or "").strip()
                    if text:
                        crumbs.append(text)
            return crumbs
        except Exception:  # noqa: BLE001 - picker not responsive
            return None

    def select_saf_folder(self, folder_path: str, timeout: float = 90.0,
                          provider: str = "Nextcloud"):
        """Select a folder in the SAF picker without trusting a name alone.

        The device and the cloud provider can both expose a folder with the
        same name (the test fixtures create /sdcard/PicPocketTest as well as
        the Nextcloud PicPocketTest). DocumentsUI keeps the previous folder
        list visible for a moment after the provider is tapped, so tapping by
        name at that point selects the local folder. Wait until the provider's
        breadcrumb is on screen, and only tap "USE THIS FOLDER" once the
        breadcrumbs show the exact requested path.

        folder_path may be nested ("PicPocketTest/w1"): each segment is entered
        in turn and "USE THIS FOLDER" is only tapped once the breadcrumb shows
        the final segment, so the provider root itself is never selected.
        """
        if not self.wait_for_app_network(True, timeout=60.0):
            raise NetworkUnavailableError(
                f"Emulator network is offline; cannot select '{folder_path}' "
                f"on {self.serial}",
            )
        segments = [s for s in folder_path.split("/") if s]
        deadline = time.time() + timeout
        # Give the provider time to load its listing before retrying the tap;
        # re-tapping while it is loading can restart the load indefinitely.
        provider_wait_until = 0.0
        saw_provider = False
        unreadable = 0
        while time.time() < deadline:
            current_app = self.d.app_current()
            if current_app.get("package") != "com.google.android.documentsui":
                # The picker returned without a URI (a stray back/tap can
                # cancel it). The app shows "Folder selection cancelled" with
                # a Try Again button; behave like the user and reopen it.
                if self.tap_text_by_bounds("Try Again", timeout=2.0):
                    logger.warning(
                        "SAF: folder picker was cancelled; tapped Try Again on %s",
                        self.serial,
                    )
                    provider_wait_until = 0.0
                    saw_provider = False
                    time.sleep(1)
                    continue
                logger.error(
                    "SAF: picker is not foreground and no Try Again is visible "
                    "on %s; current=%s", self.serial, current_app,
                )
                raise TimeoutError(
                    f"SAF picker disappeared while selecting '{folder_path}'",
                )

            crumbs = self._saf_breadcrumbs()
            if not crumbs:
                # A slow provider can make DocumentsUI's main thread trip an
                # ANR dialog. Keep it alive with "Wait" instead of timing out
                # against a window that is no longer the picker.
                try:
                    wait_btn = self.d(resourceId="android:id/aerr_wait")
                    if wait_btn.exists:
                        wait_btn.click()
                        logger.warning(
                            "SAF: tapped 'Wait' on an unresponsive-app dialog on %s",
                            self.serial,
                        )
                        time.sleep(1)
                        continue
                except Exception:  # noqa: BLE001 - dialog may be closing
                    pass
            if crumbs is None:
                # Neither the dump nor the selectors could read the picker.
                # Keep waiting, but leave a trace: a persistent unreadable
                # state (e.g. an ANR dialog) used to look like a silent
                # 120-second timeout with no clue why.
                unreadable += 1
                if unreadable in (5, 30):
                    logger.warning(
                        "SAF: picker hierarchy unreadable on %s (current=%s)",
                        self.serial, self.d.app_current(),
                    )
                time.sleep(1)
                continue
            unreadable = 0

            if provider not in crumbs:
                if saw_provider:
                    # A same-named folder from the stale local listing was
                    # tapped; we are no longer under the provider. Retry the
                    # provider immediately instead of waiting out the load.
                    saw_provider = False
                    provider_wait_until = 0.0
                    continue
                if time.time() < provider_wait_until:
                    time.sleep(1)
                    continue
                if not self.d(text="Open from").exists:
                    if self._tap_retry(lambda: self.d(description="Show roots"),
                                       "Show roots"):
                        logger.info("SAF: roots shown on %s", self.serial)
                if self._tap_retry(lambda: self.d(text=provider), provider):
                    logger.info("SAF: tapped %s provider on %s", provider, self.serial)
                    provider_wait_until = time.time() + 45.0
                time.sleep(1)
                continue

            saw_provider = True
            current = crumbs[crumbs.index(provider) + 1:]
            if current == segments:
                if self._tap_retry(lambda: self.d(text="USE THIS FOLDER"),
                                   "USE THIS FOLDER"):
                    logger.info("SAF: inside '%s', tapped USE THIS FOLDER on %s",
                                "/".join(segments), self.serial)
                    return
                time.sleep(1)
                continue

            if current and current != segments[:len(current)]:
                # Deeper than, or in a different branch from, the requested
                # folder (the picker can remember the last location). Go up
                # one level instead of selecting the wrong folder.
                logger.info(
                    "SAF: backing up from %s to reach %s on %s",
                    "/".join(current), "/".join(segments), self.serial,
                )
                self.d.press("back")
                time.sleep(1)
                continue

            next_segment = segments[len(current)]
            if self._tap_retry(lambda: self.d(text=next_segment), next_segment):
                logger.info("SAF: tapped folder '%s' in %s on %s",
                            next_segment, provider, self.serial)
            time.sleep(1)
        try:
            current = self.d.app_current()
            texts = [
                tv.get_text() for tv in self.d(className="android.widget.TextView")
                if tv.get_text()
            ]
        except Exception:  # noqa: BLE001 - diagnostics only
            current, texts = None, []
        logger.error(
            "SAF: could not select '%s' on %s; current=%s texts=%s",
            folder_path, self.serial, current, texts,
        )
        raise TimeoutError(f"Could not select folder '{folder_path}' in SAF picker")

    def _select_nextcloud_root(self, timeout: float):
        self.select_saf_folder(worker_root_folder(), timeout)
