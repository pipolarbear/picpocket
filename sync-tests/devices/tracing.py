import json
import logging
import re
import time
from typing import Optional

from .adb import AdbDevice

logger = logging.getLogger(__name__)

SYNC_COMPLETE = re.compile(r"performSync:\s*complete")
SYNC_STARTED = re.compile(r"performSync:\s*starting")
SYNC_ERROR = re.compile(r"performSync:\s*error")
# Logged only after the mutex acquire succeeded (gating checks follow), so its
# presence proves the device holds the lock.
SYNC_GATING = re.compile(r"performSync:\s*gating")
MUTEX_LOCKED = re.compile(r"mutex locked by another device")
LOCK_ENOENT = re.compile(r"performSync:\s*error open failed: ENOENT")
DOWNLOAD_ERR = re.compile(r"performSync:\s*error Error downloading file:")
UPLOAD_ABORT = re.compile(r"performSync:\s*upload.*(?:failed|threw) for doc=")
# The current SyncManager logs upload/download aborts under the reconcile tag
# (not "performSync: ..."), e.g. "reconcile: uploadNew failed for doc=..., aborting sync".
RECONCILE_ABORT = re.compile(
    r"reconcile: (?:uploadNew|push|reEncrypt|pull|download)\s+(?:threw|failed) for doc="
)
WRONG_PASSPHRASE = re.compile(r"performSync:\s*stale passphrase generation")
ENCRYPTION_GATING = re.compile(r"Drive encrypted, passphrase required")
NO_NETWORK = re.compile(r"performSync:\s*no network")
# Right after a process restart the Drive auth state can still be loading; the
# first trigger then returns immediately. Retrying after a short settle is
# enough, so treat it as a retryable terminal failure instead of waiting for
# the next scheduled sync (which can be many minutes away under backoff).
NOT_CONNECTED = re.compile(r"performSync:\s*not connected")
REGISTRY_CORRUPT = re.compile(r"devices\.json.*(?:corrupt|could not be read)")

# Any of these patterns means the current sync did NOT end in
# "performSync: complete" and must not be reported as success.
_TERMINAL_FAILURES = (
    SYNC_ERROR,
    RECONCILE_ABORT,
    MUTEX_LOCKED,
    LOCK_ENOENT,
    DOWNLOAD_ERR,
    UPLOAD_ABORT,
    WRONG_PASSPHRASE,
    NOT_CONNECTED,
    NO_NETWORK,
    REGISTRY_CORRUPT,
)

APP_PACKAGE = "com.picpocket.app"


class NetworkUnavailableError(RuntimeError):
    """The emulator's own network stayed unavailable; an environment outage."""


def _get_last_seen(device: AdbDevice) -> Optional[int]:
    raw = device.shell(
        f"run-as {APP_PACKAGE} cat files/drive_index.json 2>/dev/null || true",
        timeout=5,
    )
    if not raw:
        return None
    try:
        data = json.loads(raw)
        return data.get("devices", {}).get(
            data.get("localDeviceId", ""), {}
        ).get("lastSeen")
    except (json.JSONDecodeError, KeyError):
        return None


def _get_sync_status(device: AdbDevice) -> Optional[dict]:
    """Read the app's persisted sync outcome journal.

    lastSeen in drive_index.json can advance from a previous sync or mid-sync
    registry write, so it is not a completion signal on its own. The app writes
    sync_status.xml at attempt start/end; prefer it over guessing.
    """
    raw = device.shell(
        f"run-as {APP_PACKAGE} cat shared_prefs/sync_status.xml 2>/dev/null || true",
        timeout=5,
    )
    if not raw:
        return None
    try:
        in_progress_match = re.search(
            r'name="sync_attempt_in_progress"\s+value="(true|false)"', raw,
        )
        outcome_match = re.search(
            r'name="last_sync_outcome">([^<]*)</string>', raw,
        )
        reason_match = re.search(
            r'name="last_sync_reason">([^<]*)</string>', raw,
        )
        if not in_progress_match and not outcome_match:
            return None
        return {
            "in_progress": (
                in_progress_match.group(1) == "true" if in_progress_match else False
            ),
            "outcome": outcome_match.group(1) if outcome_match else None,
            "reason": reason_match.group(1) if reason_match else None,
        }
    except Exception:  # noqa: BLE001 - malformed prefs must not break the wait
        return None


SYNC_TAG = "SyncManager"


class SyncWatcher:
    def __init__(self, device: AdbDevice):
        self.device = device
        # Set by arm(): the logcat was cleared and lastSeen snapshotted BEFORE
        # the sync was triggered, so wait_for_sync must not clear again.
        self._armed_since: Optional[int] = None

    def arm(self) -> int:
        """Clear logcat and snapshot lastSeen just before triggering a sync.

        Call this BEFORE the trigger. A fast sync can finish inside the few
        seconds between the tap and wait_for_sync. If wait_for_sync cleared the
        buffer and read lastSeen afterwards, both success signals (the
        "performSync: complete" line and the advanced index) would already be
        in the past and the wait would time out on a sync that succeeded.
        """
        self.device.logcat_clear()
        self._armed_since = _get_last_seen(self.device) or 0
        return self._armed_since

    def sync_status(self) -> Optional[dict]:
        """Current persisted sync status, or None when the app has not written it."""
        return _get_sync_status(self.device)

    def wait_for_sync(self, timeout: float = 60.0) -> str:
        since = self._armed_since
        self._armed_since = None
        if since is None:
            # Not armed by a caller that triggers the sync itself: preserve the
            # original behaviour (clear, then sample the index).
            self.device.logcat_clear()
            since = _get_last_seen(self.device) or 0
        # Poll the cheap drive_index.json lastSeen (a fast run-as cat) AND a
        # filtered SyncManager logcat every second. The filtered logcat scan
        # catches the real "performSync: complete" line and any terminal
        # failure. lastSeen alone is NOT completion: it can advance from an
        # older sync or a mid-sync registry write, so it is only accepted when
        # the app's own status journal says the attempt finished.
        deadline = time.time() + timeout
        while time.time() < deadline:
            output = self.device.logcat_filtered(SYNC_TAG)
            if output:
                for line in output.splitlines():
                    if SYNC_COMPLETE.search(line):
                        logger.info("wait_for_sync matched: %s", line)
                        return line
                    if any(p.search(line) for p in _TERMINAL_FAILURES):
                        raise TimeoutError(
                            f"Sync ended in failure before 'performSync: complete': {line}"
                        )
            last_seen = _get_last_seen(self.device)
            if last_seen is not None and last_seen > since:
                status = self.sync_status()
                if status is not None:
                    if status["in_progress"]:
                        logger.info(
                            "wait_for_sync: index advanced to %s but the app is "
                            "still syncing; continuing to wait", last_seen,
                        )
                        time.sleep(1)
                        continue
                    outcome = status.get("outcome")
                    if outcome == "COMPLETED":
                        logger.info(
                            "wait_for_sync matched via status COMPLETED "
                            "(index lastSeen=%s)", last_seen,
                        )
                        return (
                            "sync complete (status COMPLETED, "
                            f"index lastSeen: {last_seen})"
                        )
                    if outcome in ("FAILED", "SKIPPED", "INTERRUPTED"):
                        raise TimeoutError(
                            f"Sync ended {outcome} ({status.get('reason') or 'no reason'}) "
                            f"before 'performSync: complete' (index lastSeen: {last_seen})"
                        )
                # No usable status journal (old build or reset): fall back to
                # the logcat's last performSync line.
                if not self.had_sync_in_progress():
                    logger.info(
                        "wait_for_sync matched via index lastSeen=%s (no active sync)",
                        last_seen,
                    )
                    return f"sync complete (index lastSeen: {last_seen})"
                logger.info(
                    "wait_for_sync: index advanced to %s but logcat still shows "
                    "an active sync; continuing to wait", last_seen,
                )
            time.sleep(1)
        full_log = self.device.logcat()
        sync_lines = [l for l in full_log.splitlines() if "performSync" in l]
        raise TimeoutError(
            f"Sync not detected within {timeout}s "
            f"(no logcat pattern, no index update from {since}).\n"
            f"performSync logcat lines:\n" + "\n".join(sync_lines[-30:])
        )

    def wait_for_start(self, timeout: float = 30.0) -> str:
        return self.wait_for_pattern(SYNC_STARTED, timeout)

    def wait_for_client_refresh(self, doc_id: str, timeout: float = 30.0) -> bool:
        """Wait until the Nextcloud client saved a refreshed listing for a doc folder.

        The bridge (Nextcloud client DocumentsProvider) serves folder listings
        from its local DB, which lags out-of-band server writes by one refresh
        cycle. A PicPocket sync accesses the folder, which triggers the client's
        on-demand RefreshFolderOperation; this waits for it to persist the new
        children so the next sync sees them.
        """
        deadline = time.time() + timeout
        while time.time() < deadline:
            output = self.device.logcat()
            if output:
                for line in output.splitlines():
                    if "Saving folder" in line and doc_id in line:
                        logger.info("Client refreshed doc folder: %s", line.strip())
                        return True
            time.sleep(1)
        logger.warning("Client did not refresh doc folder %s within %.0fs", doc_id, timeout)
        return False

    def wait_for_pattern(self, pattern: re.Pattern, timeout: float = 60.0) -> str:
        deadline = time.time() + timeout
        last_lines = []
        while time.time() < deadline:
            output = self.device.logcat_filtered(SYNC_TAG)
            if output:
                lines = output.splitlines()
                last_lines = lines[-15:]
                # Scan the whole buffer (not just the tail): the event we are
                # waiting for may already have been emitted during trigger_sync
                # before this watcher started.
                for line in lines:
                    if pattern.search(line):
                        logger.info("Pattern matched: %s", line)
                        return line
            time.sleep(2)
        full_log = self.device.logcat()
        sync_lines = [l for l in full_log.splitlines() if "performSync" in l or "syncDisabled" in l or "syncEnabled" in l]
        raise TimeoutError(
            f"Pattern {pattern.pattern} not found within {timeout}s.\n"
            f"Last logcat lines:\n" + "\n".join(last_lines) + "\n"
            f"Sync-related logcat lines:\n" + "\n".join(sync_lines[-20:])
        )

    def _sync_failure_line(self) -> Optional[str]:
        """First logcat line proving the current sync aborted, or None.

        Scans the SyncManager tag buffer (not just "performSync:" lines) because
        the app logs reconcile upload/download aborts as
        "reconcile: <action> failed for doc=..., aborting sync".
        """
        output = self.device.logcat_filtered(SYNC_TAG) or ""
        for line in output.splitlines():
            if any(p.search(line) for p in _TERMINAL_FAILURES):
                return line
        return None

    def had_false_mutex_abort(self) -> bool:
        """True if the most recent sync aborted on a retryable failure.

        Covers the transient lock-file failures, the reconcile-level
        upload/download aborts ("reconcile: <action> failed for doc=...,
        aborting sync"), and a trigger that ran before the Drive auth state
        finished loading after a process restart ("performSync: not
        connected"). A re-triggered sync after a short settle usually
        succeeds.
        """
        return self._sync_failure_line() is not None

    def had_sync_never_started(self) -> bool:
        """True if the last wait window produced no performSync line at all.

        After a wait that clears logcat, a total absence of performSync lines
        means the "Sync Now" tap did not actually start a sync (uiautomator
        tap flakiness), rather than the sync running and failing.
        """
        output = self.device.logcat_filtered(SYNC_TAG) or ""
        return not any("performSync" in line for line in output.splitlines())

    def had_sync_denied_but_running(self) -> bool:
        """True if a sync was refused because another sync is already running.

        The app logs "performSync: already syncing" when the isSyncing guard
        rejects a broadcast: either a real reconcile is in flight, or a
        retry-backoff sleep is blocking (it holds isSyncing while sleeping).
        Either way the caller should wait out the running sync and re-trigger
        instead of assuming the broadcast failed.
        """
        output = self.device.logcat_filtered(SYNC_TAG) or ""
        return any(
            "performSync: already syncing" in line for line in output.splitlines()
        )

    def had_sync_in_progress(self) -> bool:
        """True if a performSync is currently running but not yet done.

        The most recent performSync line is a progress line (e.g. gating,
        uploading) rather than a terminal one (complete / error / mutex or
        lock abort / upload abort). Used to keep waiting on an app-initiated
        sync (e.g. the one launched by setEncryptionPassphrase) without
        re-triggering, since navigating away would cancel it via
        viewModelScope teardown.
        """
        output = self.device.logcat_filtered(SYNC_TAG) or ""
        lines = [l for l in output.splitlines() if "performSync" in l]
        if not lines:
            return False
        last = lines[-1]
        terminal = (
            SYNC_COMPLETE,
            SYNC_ERROR,
            MUTEX_LOCKED,
            LOCK_ENOENT,
            DOWNLOAD_ERR,
            UPLOAD_ABORT,
            RECONCILE_ABORT,
            WRONG_PASSPHRASE,
            NOT_CONNECTED,
            REGISTRY_CORRUPT,
        )
        return not any(p.search(last) for p in terminal)

    def sync_config_ok(self) -> bool:
        """True if the app still has sync enabled and a folder configured.

        Guards the "sync never started" retry so we don't spin uselessly when
        the app is in a genuinely unrecoverable state (sync disabled, no
        folder), which retrying the tap cannot fix.
        """
        try:
            prefs = self.device.shell(
                f"run-as {APP_PACKAGE} cat shared_prefs/sync_settings.xml 2>/dev/null || true",
                timeout=5,
            )
            index = self.device.shell(
                f"run-as {APP_PACKAGE} cat files/drive_index.json 2>/dev/null || true",
                timeout=5,
            )
        except Exception:  # noqa: BLE001 - treat probe failure as not-ok
            return False
        enabled = "sync_enabled" in (prefs or "") and 'value="true"' in (prefs or "")
        configured = '"rootTreeUri"' in (index or "") and '"localDeviceId"' in (index or "")
        return enabled and configured


def _should_retry_sync(watcher: SyncWatcher) -> bool:
    """Whether an incomplete sync is worth a re-trigger.

    Retries when the sync aborted spuriously on the lock file (bridge lag /
    server slowness), never started at all (the "Sync Now" adb tap missed), or
    ran before the Drive auth state finished loading after an app restart. For
    those startup cases, require the app to still be in a syncing-ready state
    so we don't spin on a real config problem.
    """
    if watcher.had_false_mutex_abort():
        # had_false_mutex_abort() covers NOT_CONNECTED via _sync_failure_line.
        return True
    if watcher.had_sync_never_started():
        return watcher.sync_config_ok()
    status = watcher.sync_status()
    if status is not None and not status["in_progress"]:
        if status["outcome"] == "INTERRUPTED":
            return watcher.sync_config_ok()
        if status["outcome"] == "SKIPPED" and status.get("reason") in (
            "Not signed in",
            "No network connection",
            "Another device is syncing",
        ):
            return watcher.sync_config_ok()
    return False


def sync_with_false_mutex_retry(emu, watcher, timeout: float = 60.0,
                                retries: int = 5, settle: float = 12.0,
                                trigger: bool = True,
                                network_timeout: float = 300.0,
                                max_network_waits: int = 2) -> str:
    """Trigger a sync and wait, retrying when it aborts spuriously.

    The root lock file (sync-lock.json) lives behind the same laggy Nextcloud
    bridge that delays folder listings, so the app's mutex acquire can fail
    transiently with either "mutex locked by another device" (createFile null)
    or "error open failed: ENOENT" (read-back invisible) even though nothing
    else holds the lock. Each failed attempt triggers the client's on-demand
    root refresh, so a retry after a short settle succeeds.

    If the emulator itself is offline when a wait fails, behave like a user:
    wait for the app-level network to return and retry. The outage does not
    consume one of the sync retry attempts. If it never returns, raise
    NetworkUnavailableError so the suite records an environment skip, not an
    app failure.

    With trigger=False the first attempt does NOT tap "Sync Now": it waits for
    a sync the app already started on its own (setEncryptionPassphrase
    launches one in the SyncViewModel's viewModelScope). Triggering another
    one would navigate home and pop the Sync screen, destroying the ViewModel
    and cancelling the in-flight sync ("Job was cancelled"). Subsequent
    retries still trigger manually once the auto-sync has settled.
    """
    attempt = 0
    network_waits = 0
    while attempt < retries:
        attempt += 1
        if trigger or attempt > 1:
            # Arm BEFORE the trigger: a fast sync must not complete between
            # the tap and the watcher's initial logcat clear / lastSeen read.
            watcher.arm()
            emu.trigger_sync()
        try:
            return watcher.wait_for_sync(timeout=timeout)
        except TimeoutError as exc:
            if emu.is_app_network_offline():
                network_waits += 1
                if network_waits > max_network_waits:
                    raise NetworkUnavailableError(
                        "Emulator network is still offline after "
                        f"{max_network_waits} waits: {exc}"
                    ) from exc
                logger.warning(
                    "Sync failed while the emulator is offline (outage %d/%d); "
                    "waiting up to %.0fs for the network to return",
                    network_waits, max_network_waits, network_timeout,
                )
                if not emu.wait_for_app_network(True, timeout=network_timeout):
                    raise NetworkUnavailableError(
                        "Emulator network did not return within "
                        f"{network_timeout}s: {exc}"
                    ) from exc
                logger.warning(
                    "Emulator network returned; retrying sync (attempt %d/%d)",
                    attempt, retries,
                )
                # Do not spend one of the five lock/error attempts on an outage.
                attempt -= 1
                continue
            if _should_retry_sync(watcher):
                if attempt >= retries:
                    raise TimeoutError(
                        f"Sync did not complete after {retries} attempts: {exc}"
                    ) from exc
                logger.warning(
                    "Sync incomplete (spurious lock abort or missed tap, attempt %d/%d); settling %.0fs and retrying. Failure line: %s",
                    attempt, retries, settle, watcher._sync_failure_line(),
                )
                time.sleep(settle)
                continue
            if not trigger and watcher.had_sync_in_progress():
                if attempt >= retries:
                    raise TimeoutError(
                        f"App-initiated sync still not complete after {retries} waits: {exc}"
                    ) from exc
                logger.warning(
                    "App-initiated sync still in progress (attempt %d/%d); settling %.0fs and waiting more",
                    attempt, retries, settle,
                )
                time.sleep(settle)
                continue
            raise
    raise TimeoutError("unreachable")


def sync_until(emu, watcher, check, timeout: float = 240.0,
               settle: float = 15.0) -> bool:
    """Trigger syncs until `check()` returns truthy.

    The Nextcloud bridge serves folder listings from its own DB, which lags
    out-of-band server writes by one refresh cycle. Each sync calls
    resolver.refresh() on the doc folders, which eventually propagates the
    new server state. This polls the observable state (via `check`) across
    repeated syncs until it converges, instead of depending on a
    client-internal logcat hook. Returns True once `check()` passes, False on
    timeout.
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        sync_with_false_mutex_retry(emu, watcher)
        if check():
            return True
        logger.info("sync_until: state not converged, settling %.0fs and re-syncing", settle)
        time.sleep(settle)
    return False


def wait_for_pattern_with_false_mutex_retry(
    emu, watcher, pattern: re.Pattern,
    timeout: float = 60.0,
    retries: int = 5,
    settle: float = 12.0,
    network_timeout: float = 300.0,
    max_network_waits: int = 2,
) -> str:
    """Trigger a sync and wait for a logcat pattern, retrying on spurious abort.

    Variant of sync_with_false_mutex_retry for syncs whose expected outcome is
    NOT "performSync: complete" (e.g. a gating error like encryption-blocked):
    the wait succeeds on `pattern` instead. Still retries when the sync aborts
    spuriously on the lock file so a transient bridge hiccup can't mask the
    expected result. An emulator network outage waits for the network like a
    user would and does not consume a retry.
    """
    attempt = 0
    network_waits = 0
    while attempt < retries:
        attempt += 1
        emu.trigger_sync()
        try:
            return watcher.wait_for_pattern(pattern, timeout=timeout)
        except TimeoutError as exc:
            if emu.is_app_network_offline():
                network_waits += 1
                if network_waits > max_network_waits:
                    raise NetworkUnavailableError(
                        "Emulator network is still offline after "
                        f"{max_network_waits} waits: {exc}"
                    ) from exc
                logger.warning(
                    "Sync failed while the emulator is offline (outage %d/%d); "
                    "waiting up to %.0fs for the network to return",
                    network_waits, max_network_waits, network_timeout,
                )
                if not emu.wait_for_app_network(True, timeout=network_timeout):
                    raise NetworkUnavailableError(
                        "Emulator network did not return within "
                        f"{network_timeout}s: {exc}"
                    ) from exc
                attempt -= 1
                continue
            if not _should_retry_sync(watcher):
                raise
            if attempt >= retries:
                raise TimeoutError(
                    f"Expected pattern {pattern.pattern} not seen after {retries} attempts: {exc}"
                ) from exc
            logger.warning(
                "Pattern %s not seen (spurious lock abort or missed tap, attempt %d/%d); settling %.0fs and retrying",
                pattern.pattern, attempt, retries, settle,
            )
            time.sleep(settle)
    raise TimeoutError("unreachable")


def pattern_with_convergence(emu, watcher, pattern: re.Pattern,
                             attempts: int = 4, timeout: float = 40.0,
                             settle: float = 10.0) -> str:
    """Trigger syncs until a logcat pattern appears, retrying for convergence.

    The Nextcloud client (SAF bridge) serves folder listings from its own DB,
    which lags server writes by one refresh cycle. A sync that reads the stale
    listing completes as a no-op without producing the expected gating pattern
    (e.g. WRONG_PASSPHRASE), and wait_for_pattern_with_false_mutex_retry treats
    a completed sync as final. This helper re-triggers after each timeout so
    the NEXT sync observes the freshly-refreshed listing — the same convergence
    philosophy as sync_until, keyed on a logcat pattern instead of a check().
    """
    attempt = 0
    while attempt < attempts:
        attempt += 1
        if emu.is_app_network_offline():
            if not emu.wait_for_app_network(True, timeout=300.0):
                raise NetworkUnavailableError(
                    "Emulator network did not return before pattern convergence",
                )
        emu.trigger_sync()
        try:
            return watcher.wait_for_pattern(pattern, timeout=timeout)
        except TimeoutError as exc:
            if emu.is_app_network_offline():
                if not emu.wait_for_app_network(True, timeout=300.0):
                    raise NetworkUnavailableError(
                        f"Emulator network did not return within 300s: {exc}"
                    ) from exc
                attempt -= 1
                continue
            if attempt >= attempts:
                raise TimeoutError(
                    f"Pattern {pattern.pattern} not seen after {attempts} "
                    f"syncs: {exc}"
                ) from exc
            logger.warning(
                "Pattern %s not seen (attempt %d/%d); settling %.0fs and re-syncing",
                pattern.pattern, attempt, attempts, settle,
            )
            time.sleep(settle)
    raise TimeoutError("unreachable")
