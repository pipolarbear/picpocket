import logging
import os
import re
import subprocess
import time
from pathlib import Path

import pytest

from devices.adb import AdbDevice
from devices.ui import UiDevice
from devices.tracing import NetworkUnavailableError, SyncWatcher
from infra import nextcloud

logging.basicConfig(
    level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s"
)
logger = logging.getLogger(__name__)

_project_root = Path(__file__).resolve().parent.parent
APK_PATH = str(_project_root / "app/build/outputs/apk/debug/app-debug.apk")

_SERIALS = ("emulator-5554", "emulator-5556")


_FAILURE_DIR = _project_root / "tmp" / "test-logs" / "failures"


def _failure_dir() -> Path:
    _FAILURE_DIR.mkdir(parents=True, exist_ok=True)
    return _FAILURE_DIR


def _shell_run_as(serial: str, command: str, timeout: int = 10) -> str:
    try:
        return subprocess.run(
            [
                "adb", "-s", serial, "shell",
                f"run-as com.picpocket.app {command} 2>/dev/null",
            ],
            capture_output=True, text=True, timeout=timeout,
        ).stdout or ""
    except Exception:  # noqa: BLE001 - diagnostics must never fail the run
        return ""


def _dump_failure_diagnostics() -> str:
    """Capture the live app/UI/remote state at the moment a test fails.

    Returns the text so the per-failure artifact can be written immediately;
    the same text is also logged for the end-of-session report. A flaky test
    often passes on rerun, so the state at failure time is the only reliable
    evidence.
    """
    lines: list[str] = []

    def emit(text: str = "") -> None:
        lines.append(text)
        logger.info(text)

    online: set[str] = set()
    try:
        devices_out = subprocess.run(
            ["adb", "devices"], capture_output=True, text=True, timeout=10,
        ).stdout or ""
        for line in devices_out.splitlines()[1:]:
            if "\tdevice" in line:
                online.add(line.split("\t")[0])
    except Exception as e:  # noqa: BLE001 - diagnostics must never fail the run
        emit(f"adb devices failed: {e}")

    stamp = time.strftime("%Y%m%d-%H%M%S")
    for serial in [s for s in _SERIALS if s in online]:
        emit(f"===== {serial} =====")

        try:
            out = subprocess.run(
                ["adb", "-s", serial, "logcat", "-d"],
                capture_output=True, text=True, timeout=30,
            ).stdout or ""
        except Exception as e:  # noqa: BLE001 - diagnostic must never fail the run
            emit(f"logcat dump failed: {e}")
            out = ""
        relevant = [
            l for l in out.splitlines()
            if any(t in l for t in (
                "SyncManager", "DownloadEngine", "DriveFileManager", "UploadEngine",
                "DeviceRegistry", "SAFProbe", "DocumentsStorageProvider",
                "ReadFolderRemoteOperation", "OwnCloudClient", "SynchronizeFileOperation",
                # import + store tags: an offline-sync failure often boils down
                # to whether the imported doc actually landed in the local store
                "HomeViewModel", "DocumentRepository", "DocumentStore",
                "PdfPageImporter", "ScannerViewModel", "importPdf",
            ))
        ]
        emit(f"===== {serial} logcat ({len(relevant)} relevant lines) =====")
        for line in relevant[-160:]:
            emit(f"  {line}")

        for label, command in (
            ("sync_status", "cat shared_prefs/sync_status.xml"),
            ("sync_settings", "cat shared_prefs/sync_settings.xml"),
            ("drive_index", "cat files/drive_index.json"),
            ("local_docs", "ls files/documents/"),
        ):
            value = _shell_run_as(serial, command).strip()
            emit(f"--- {serial} {label} ---")
            emit(value[:6000])

        try:
            activity = subprocess.run(
                [
                    "adb", "-s", serial, "shell",
                    "dumpsys activity activities | grep -E "
                    "'topResumedActivity|mResumedActivity'",
                ],
                capture_output=True, text=True, timeout=15,
            ).stdout.strip()
        except Exception as e:  # noqa: BLE001
            activity = f"dumpsys failed: {e}"
        emit(f"--- {serial} activity ---")
        emit(activity[:2000])

        try:
            network = subprocess.run(
                [
                    "adb", "-s", serial, "shell",
                    "dumpsys connectivity 2>/dev/null | "
                    "grep 'Active default network'",
                ],
                capture_output=True, text=True, timeout=15,
            ).stdout.strip()
        except Exception as e:  # noqa: BLE001
            network = f"dumpsys connectivity failed: {e}"
        emit(f"--- {serial} active network ---")
        emit(network[:2000])

        try:
            ping = subprocess.run(
                [
                    "adb", "-s", serial, "shell",
                    "ping -c 1 -W 1 10.0.2.2 2>/dev/null || true",
                ],
                capture_output=True, text=True, timeout=15,
            ).stdout.strip()
        except Exception as e:  # noqa: BLE001
            ping = f"ping failed: {e}"
        emit(f"--- {serial} ping 10.0.2.2 ---")
        emit(ping[:1000])

        try:
            subprocess.run(
                ["adb", "-s", serial, "shell",
                 "uiautomator dump /sdcard/failure-ui.xml"],
                capture_output=True, text=True, timeout=20,
            )
            hierarchy = subprocess.run(
                ["adb", "-s", serial, "shell", "cat /sdcard/failure-ui.xml"],
                capture_output=True, text=True, timeout=15,
            ).stdout.strip()
            emit(f"--- {serial} ui hierarchy (truncated) ---")
            emit(hierarchy[:12000])
        except Exception as e:  # noqa: BLE001
            emit(f"ui hierarchy failed: {e}")

        try:
            screenshot = _failure_dir() / f"{stamp}-{serial}.png"
            with screenshot.open("wb") as handle:
                subprocess.run(
                    ["adb", "-s", serial, "exec-out", "screencap", "-p"],
                    stdout=handle, stderr=subprocess.DEVNULL, timeout=20,
                )
            emit(f"--- {serial} screenshot: {screenshot} ---")
        except Exception as e:  # noqa: BLE001
            emit(f"screenshot failed: {e}")

    try:
        from oracle.nextcloud_oracle import NextcloudOracle

        oracle = NextcloudOracle(subdir=os.environ.get("NEXTCLOUD_SUBDIR", ""))
        emit("===== remote state =====")
        for name, is_collection in oracle._list_entries("/PicPocketTest"):
            emit(f"  {name} dir={is_collection}")
        emit(
            "  .sync-lock dir="
            f"{oracle.file_exists('/PicPocketTest/.sync-lock')} token="
            f"{oracle.file_exists('/PicPocketTest/.sync-lock/lock.json')}",
        )
    except Exception as e:  # noqa: BLE001
        emit(f"remote state failed: {e}")

    try:
        out = subprocess.run(
            ["docker", "logs", "--tail", "120", "sync-tests-nextcloud-1"],
            capture_output=True, text=True, timeout=30,
        ).stdout or ""
        emit("===== nextcloud container logs (tail 120) =====")
        for line in out.splitlines()[-120:]:
            emit(f"  {line}")
    except Exception as e:  # noqa: BLE001
        emit(f"nextcloud container log dump failed: {e}")

    return "\n".join(lines)


def _write_failure_artifact(item, report, diagnostics: str) -> None:
    """Write a failed test's report + live diagnostics before the session ends."""
    try:
        worker = os.environ.get("NEXTCLOUD_SUBDIR", "serial") or "serial"
        serial = os.environ.get("EMULATOR_SERIAL", "") or "unknown"
        slug = re.sub(r"[^A-Za-z0-9_.-]+", "_", item.nodeid)[:160]
        path = _failure_dir() / (
            f"{time.strftime('%Y%m%d-%H%M%S')}-{worker}-{serial}-"
            f"{report.when}-{slug}.txt"
        )
        sections = [
            f"nodeid: {item.nodeid}",
            f"phase: {report.when}",
            f"worker: {worker}",
            f"emulator: {serial}",
            "",
            "===== failure =====",
            getattr(report, "longreprtext", "") or "",
            "",
            "===== captured stdout =====",
            (getattr(report, "capstdout", "") or "")[:50000],
            "===== captured stderr =====",
            (getattr(report, "capstderr", "") or "")[:50000],
            "===== captured log =====",
            (getattr(report, "caplog", "") or "")[:50000],
            "===== live diagnostics =====",
            diagnostics or "",
        ]
        path.write_text("\n".join(sections), encoding="utf-8")
        (_failure_dir() / "LATEST.txt").write_text(f"{path}\n", encoding="utf-8")
        logger.error("Failure artifact written to %s", path)
    except Exception as e:  # noqa: BLE001 - diagnostics must never hide the failure
        logger.warning("Could not write failure artifact: %s", e)


@pytest.fixture(scope="session", autouse=True)
def nextcloud_infra():
    """Session-scoped Nextcloud infrastructure (start/teardown).

    start() is idempotent on a warm stack, and the bring-up is serialized with
    a file lock (_start_stack in infra/nextcloud.py): docker compose up -d races
    between parallel workers on a cold start and one exits non-zero. Teardown
    skips docker compose down for a parallel worker (NEXTCLOUD_SUBDIR set): the
    stack is shared, and a worker finishing first must not tear it down under a
    sibling; the serial full-gate session owns the stop.
    """
    nextcloud.start()
    yield
    nextcloud.empty_drive_trash()
    if not os.environ.get("NEXTCLOUD_SUBDIR", "").strip():
        nextcloud.stop()


@pytest.fixture(scope="session")
def oracle():
    from oracle.nextcloud_oracle import NextcloudOracle
    return NextcloudOracle(subdir=os.environ.get("NEXTCLOUD_SUBDIR", ""))


@pytest.fixture(scope="session")
def device_serials():
    from scripts.ensure_emulator import boot_from_snapshot
    serial = boot_from_snapshot()
    # The emulator boots fresh from its snapshot, so any APK-install markers a
    # previous session left are stale (the reboot reverted the app to the
    # snapshot build). Clear them so this session installs the current APK
    # exactly once per device.
    for marker in _APK_HASH_FILE.parent.glob(".apk_hash_*"):
        marker.unlink()
    _stabilize_network(AdbDevice(serial))
    _disable_play_updates(AdbDevice(serial))
    return [serial]


@pytest.fixture
def serial_a(device_serials):
    return device_serials[0]


@pytest.fixture(scope="session")
def serial_b():
    """Serial for device B, booted lazily on the first request.

    Only tests that actually use device B pull this fixture, so single-device
    tests never boot (or reset) a second emulator. Booted once per session.
    """
    from scripts.ensure_emulator import boot_device_b
    serial = boot_device_b()
    _stabilize_network(AdbDevice(serial))
    _disable_play_updates(AdbDevice(serial))
    return serial


@pytest.fixture
def emu_a(serial_a, request):
    adb = AdbDevice(serial_a)
    _ensure_apk(adb)
    yield UiDevice(serial_a)


@pytest.fixture
def emu_b(serial_b, request):
    adb = AdbDevice(serial_b)
    _ensure_apk(adb)
    yield UiDevice(serial_b)


@pytest.fixture
def two_devices(request, serial_b):
    """Marker fixture: ensures device B is booted for tests that need it.

    Forces the shared PicPocketTest root for the duration of the test so
    w1/w2 isolation cannot split the lock. Single-device parallel (w1/w2)
    stays isolated; two-device always uses the shared repo.
    """
    old = os.environ.pop("NEXTCLOUD_SUBDIR", None)
    old_drive = os.environ.pop("DRIVE_SUBDIR", None)
    try:
        yield serial_b
    finally:
        if old is not None:
            os.environ["NEXTCLOUD_SUBDIR"] = old
        if old_drive is not None:
            os.environ["DRIVE_SUBDIR"] = old_drive


@pytest.fixture
def watcher_a(serial_a):
    return SyncWatcher(AdbDevice(serial_a))


@pytest.fixture
def watcher_b(serial_b):
    return SyncWatcher(AdbDevice(serial_b))


@pytest.fixture
def ensure_drive_configured(emu_a, reset_state):
    emu_a.ensure_drive_configured()


NEXTCLOUD_APP_PACKAGE = "com.nextcloud.client"
APP_PACKAGE = "com.picpocket.app"
NEXTCLOUD_USER = "testuser"
NEXTCLOUD_PASS = "testpass123"

_APK_HASH_FILE = Path(__file__).resolve().parent / "tmp" / ".apk_hash"


def _apk_hash_file(device: AdbDevice) -> Path:
    """Per-device APK hash marker.

    The hash is per-serial because each emulator needs its own install: if A
    installs the APK and writes a single global marker, device B would then
    skip its own (required) install. Storing one marker per serial keeps the
    install skipped only for devices that already got this exact APK.
    """
    name = f".apk_hash_{device.serial.replace(':', '_')}"
    return _APK_HASH_FILE.parent / name


def _apk_hash() -> str:
    """Stable hash of the current debug APK; used to skip reinstalling when the
    APK hasn't changed since the last install.

    The APK is ~90 MB, so each `adb install -r` costs several seconds and runs
    twice per test (reset_state + emu_a). Within a session the APK is unchanged,
    so caching it removes that overhead without changing test behavior.
    """
    try:
        import hashlib

        return hashlib.sha256(Path(APK_PATH).read_bytes()).hexdigest()[:16]
    except OSError:
        return ""


def _mark_apk_installed(device: AdbDevice):
    marker = _apk_hash_file(device)
    marker.parent.mkdir(parents=True, exist_ok=True)
    marker.write_text(_apk_hash())


def pytest_configure(config):
    config.addinivalue_line(
        "markers",
        "drive_finality: assert full Google Drive MD5/non-partial finality "
        "(slower; only run on the few tests that need it)",
    )


def _enable_tracing(device: AdbDevice):
    """Enable Tracing in PicPocket via run-as."""
    tracing_xml = f"/data/data/{APP_PACKAGE}/shared_prefs/tracing.xml"
    xml_content = (
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
        "<map>"
        "<boolean name='tracing_enabled' value='true'/>"
        "<int name='tracing_override_DRIVE_API' value='1'/>"
        "<int name='tracing_override_DRIVE_FILES' value='1'/>"
        "<int name='tracing_override_STORE_STATE' value='1'/>"
        "</map>"
    )
    device.shell(f'echo "{xml_content}" > /data/local/tmp/tracing.xml')
    device.shell(
        f"run-as {APP_PACKAGE} mkdir -p shared_prefs files",
        timeout=10,
    )
    device.shell(
        f"run-as {APP_PACKAGE} sh -c 'cat /data/local/tmp/tracing.xml > {tracing_xml}'",
        timeout=10,
    )
    verify = ""
    deadline = time.time() + 5.0
    while time.time() < deadline:
        verify = device.shell(
            f"run-as {APP_PACKAGE} cat {tracing_xml} 2>/dev/null || true", timeout=10,
        )
        if "tracing_enabled" in (verify or ""):
            break
        time.sleep(0.5)
    if "tracing_enabled" in (verify or ""):
        logger.info("Tracing enabled on %s", device.serial)
    else:
        logger.error("Failed to enable Tracing on %s: %s", device.serial, verify.strip() or "empty")


def _stabilize_network(device: AdbDevice):
    """Make the emulator's network reliable for sync tests.

    The virtio virtual WiFi ("AndroidWifi") is flaky: wpa_supplicant reports
    beacon loss constantly and, when Android's internet-validation probe fails
    (DNS to Google is blocked on the test host), ConnectivityService tears the
    WiFi down and fails over to cellular, killing the app's in-flight WebDAV
    connections. The Nextcloud client then sits on its 60s socket read timeout
    and the sync aborts.

    Instead we ride the emulated cellular path (eth0 — a plain virtual
    ethernet NIC with no beacon logic) and disable network validation so no
    network is ever torn down or failed over. The account and the app talk to
    10.0.2.2:8080, which is reachable over eth0 identically.
    """
    for setting, value in [
        ("captive_portal_mode", "0"),
        ("captive_portal_detection_enabled", "0"),
        ("wifi_watchdog_on", "0"),
        ("wifi_watchdog_poor_network_test_enabled", "0"),
        ("network_validation_enabled", "0"),
        ("no_internet_expectation", "1"),
    ]:
        device.shell(f"settings put global {setting} {value}", timeout=10)
    device.shell("settings delete global captive_portal_server", timeout=10)
    # Switch to the stable ethernet-like data path (eth0) before tests run.
    device.shell("svc data enable", timeout=15)
    device.shell("svc wifi disable", timeout=15)
    deadline = time.time() + 30.0
    while time.time() < deadline:
        out = device.shell("ping -c 1 -W 1 10.0.2.2 2>/dev/null || true", timeout=5) or ""
        if "1 received" in out:
            break
        time.sleep(1)
    logger.info("Network stabilized on %s (wifi off, eth0/cellular default)", device.serial)


def _disable_play_updates(device: AdbDevice):
    """Stop Google Play from pushing background updates on the test emulator.

    Finsky (Play Store) kicks off large GMS/Play package downloads in the
    background. Mid-test that floods logcat — rotating out the app's tracing
    lines the SyncWatcher needs — and competes for the emulated network,
    aggravating the intermittent drops. The tests don't use Play Store, so
    disable it on boot.
    """
    device.shell("pm disable-user --user 0 com.android.vending 2>/dev/null || true", timeout=10)
    logger.info("Play Store disabled on %s", device.serial)


def _nextcloud_installed(device: AdbDevice) -> bool:
    out = device.shell("pm list packages com.nextcloud.client 2>/dev/null || true")
    return "com.nextcloud.client" in out


def _account_exists(device: AdbDevice) -> bool:
    """Check if a Nextcloud account exists on the device."""
    out = device.shell("dumpsys account 2>/dev/null | grep 'type=nextcloud' || true")
    return "nextcloud" in out


def _verify_nextcloud_account(device: AdbDevice):
    """Fail fast unless the snapshot-baked Nextcloud app + account are present.

    Every SAF/scenario test goes through the Nextcloud DocumentsProvider. If
    the app or account is missing, the picker silently falls back to local
    storage and the tier tests nothing while failing 15 minutes later. The
    account must NOT be cleared or re-created here — pm clear + deep-link
    re-auth was found to break the provider (empty root listing).
    """
    if not _nextcloud_installed(device):
        raise RuntimeError(
            f"Nextcloud client is not installed on {device.serial}. "
            f"The booted emulator is not the baked sync_test_ready snapshot "
            f"(or that snapshot is incomplete). Re-bake it:\n"
            f"  python sync-tests/scripts/create_snapshot.py "
            + ("--avd testPixel7b --port 5556" if device.serial == "emulator-5556"
               else "--avd testPixel7")
        )
    if _account_exists(device):
        logger.info("Nextcloud account present on %s (snapshot, no re-auth)", device.serial)
    else:
        raise RuntimeError(
            f"Nextcloud account NOT found on {device.serial}. "
            f"Re-bake the sync_test_ready snapshot with create_snapshot.py."
        )


@pytest.fixture
def fresh_sync_config(serial_a):
    """Wipe the device's folder selection + sync settings so SAF folder
    selection runs fresh.

    Opt-in for tests that exercise folder selection. The default reset keeps
    sync configured across tests so the slow SAF picker is skipped.
    """
    _clear_sync_state(AdbDevice(serial_a), keep_config=False)


@pytest.fixture
def reset_state(request, serial_a, oracle):
    """Reset device A and the shared Drive folder before and after a test.

    Setup wipes the worker-scoped Drive folder (w1/w2 for single-device
    parallel, shared PicPocketTest for >=2 devices) so each test starts with
    nothing on the remote. Cleanup wipes again after the test so the remote
    is left empty even if the next test never runs.

    Deliberately does NOT touch device B: single-device tests must not drag
    a second emulator into the session. Two-device tests additionally request
    reset_state_b to reset B.

    For >=2 devices the SAF folder selection (drive_index.json) is wiped so
    both devices re-pick the shared PicPocketTest root. Single-device keeps
    the selection to skip the slow picker.
    """
    is_two = "two_devices" in request.fixturenames or "reset_state_b" in request.fixturenames

    def _setup():
        nextcloud.reset_bruteforce()
        adb = AdbDevice(serial_a)
        _ensure_apk(adb)
        _enable_tracing(adb)
        adb.logcat_clear()
        _ensure_local_folder(adb)
        _clear_sync_state(adb, keep_config=not is_two)
        adb.shell("am force-stop com.google.android.documentsui || true")
        _verify_nextcloud_account(adb)
        nextcloud._occ(["files:scan", "--all"], check=False)
        try:
            oracle.clear_all()
            logger.info("Drive test folder cleared")
        except Exception as e:
            logger.warning("Failed to clear Drive: %s", e)
        nextcloud.purge_drive()
        logger.info("Test state reset complete (is_two=%s)", is_two)

    def _teardown():
        # Retry Drive wipe — a prior test that failed with LOCKED (423) can
        # leave a file locked; clear_all retries 3× but may still leave it.
        # Poll until the worker-scoped folder is empty and devices.json is
        # readable, so the next test does not see "devices.json … could not
        # be read".
        for attempt in range(3):
            try:
                oracle.clear_all()
                logger.info("Drive test folder cleaned up (attempt %d)", attempt + 1)
            except Exception as e:
                logger.warning("Failed to clean Drive after test (attempt %d): %s", attempt + 1, e)
            try:
                nextcloud.purge_drive()
            except Exception as e:
                logger.warning("purge_drive after test failed (attempt %d): %s", attempt + 1, e)
            # Verify the folder is empty and devices.json is not half-written
            try:
                remaining = oracle._list_entries("/PicPocketTest")
                if not remaining:
                    # Also verify devices.json is gone (404) or readable JSON —
                    # the App's next syncRegistryFromDrive does openInputStream
                    # and fails with "exists but could not be read" if the
                    # file is listed but 0 bytes.
                    try:
                        oracle.get_file_content("/PicPocketTest/devices.json")
                        logger.warning("devices.json still present after cleanup, retrying")
                    except Exception as ex:
                        # 404 is expected for empty folder; anything else retry
                        if "404" in str(ex):
                            break
                        logger.warning("devices.json not readable after cleanup: %s", ex)
                    else:
                        # Got content but folder should be empty — retry
                        time.sleep(2)
                        continue
                    break
                logger.warning("Drive not empty after cleanup %s, retrying", remaining)
            except Exception as e:
                logger.warning("Failed to list Drive after cleanup (attempt %d): %s", attempt + 1, e)
            time.sleep(10)
        # Always wipe local documents and retry state; keep folder selection
        # only for single-device (so next single-device test can skip picker).
        try:
            _clear_sync_state(AdbDevice(serial_a), keep_config=not is_two)
        except Exception as e:
            logger.warning("Failed to clear sync state after test: %s", e)

    _setup()
    yield
    _teardown()


@pytest.fixture
def reset_state_b(request, serial_b):
    """Reset device B only (used by two-device tests; boots B on demand)."""
    is_two = True  # reset_state_b is only requested by two-device tests

    def _setup():
        adb = AdbDevice(serial_b)
        _ensure_apk(adb)
        _enable_tracing(adb)
        adb.logcat_clear()
        _ensure_local_folder(adb)
        _clear_sync_state(adb, keep_config=False)
        adb.shell("am force-stop com.google.android.documentsui || true")
        _verify_nextcloud_account(adb)
        logger.info("Device B state reset complete")

    def _teardown():
        try:
            _clear_sync_state(AdbDevice(serial_b), keep_config=False)
        except Exception as e:
            logger.warning("Failed to clear sync state B after test: %s", e)
        try:
            AdbDevice(serial_b).shell("rm -rf /sdcard/PicPocketTest && mkdir -p /sdcard/PicPocketTest")
        except Exception:
            pass

    _setup()
    yield
    _teardown()


def _clear_sync_state(device: AdbDevice, keep_config: bool = True):
    """Reset per-test app state.

    By default KEEPS the folder selection (drive_index.json) and sync settings
    (sync_settings.xml) so the app does not re-run the slow Nextcloud SAF folder
    picker on every test. Stale retry/checkpoint/journal artifacts, the
    encryption passphrase store, and downloaded documents are still removed.
    Pass keep_config=False (via the fresh_sync_config fixture) for tests that
    exercise folder selection itself.

    Force-stop happens FIRST on every reset, not just config wipes: app
    singletons (EncryptionManager, LocalDriveIndex, the PassphraseStore prefs)
    cache state in memory loaded once at process start, so a still-running app
    from a previous test keeps stale state even though its config files were
    kept, and file deletions only take effect once the process restarts.
    """
    device.shell(f"am force-stop {APP_PACKAGE} || true")
    state_files = (
        "files/sync_retry.xml "
        "shared_prefs/sync_checkpoint.xml "
        "files/sync_journal.json "
        # Attempt/outcome journal: always reset. A test that force-stops
        # mid-sync must not make the next test start with an interrupted
        # attempt or a stale "another device is syncing" reason.
        "shared_prefs/sync_status.xml"
    )
    if not keep_config:
        state_files += " files/drive_index.json shared_prefs/sync_settings.xml"
    # The encryption passphrase is persisted in an EncryptedSharedPreferences
    # file and auto-restored at process start (SyncViewModel.init), so a test
    # that enables encryption (test_04) would leak encrypted sync into every
    # later test no matter how often the app is force-stopped. Remove the store
    # so each test starts unencrypted unless it sets a passphrase itself.
    state_files += " shared_prefs/drive_passphrase_prefs.xml"
    device.shell(
        f"run-as {APP_PACKAGE} rm -f {state_files} 2>/dev/null; "
        f"run-as {APP_PACKAGE} rm -rf files/documents 2>/dev/null; true"
    )
    if keep_config:
        # drive_index.json is kept (it holds the folder selection); reset its
        # passphrase generation so a cleared passphrase can't leave a stale
        # count behind in the kept index.
        device.shell(
            f"run-as {APP_PACKAGE} sed -i 's/\"passphraseCount\": [0-9]*/\"passphraseCount\": 0/' "
            f"files/drive_index.json 2>/dev/null || true"
        )
    logger.info("Sync state cleared on %s (keep_config=%s)", device.serial, keep_config)


def _ensure_local_folder(device: AdbDevice):
    device.shell("rm -rf /sdcard/PicPocketTest && mkdir -p /sdcard/PicPocketTest")
    logger.info("Local PicPocketTest dir ensured on %s", device.serial)


def _grant_app_permissions(device: AdbDevice):
    """Grant runtime permissions so a reset/reinstall cannot leave a system
    permission dialog covering the app during a test."""
    if not device.is_installed():
        return
    for permission in (
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.CAMERA",
        "android.permission.READ_MEDIA_IMAGES",
    ):
        device.shell(
            f"pm grant {APP_PACKAGE} {permission} 2>/dev/null || true",
            timeout=10,
        )


def _ensure_apk(device: AdbDevice):
    if not Path(APK_PATH).exists():
        logger.info("APK missing, building with gradle...")
        _project_root.mkdir(exist_ok=True)
        result = subprocess.run(
            [str(_project_root / "gradlew"), "assembleDebug"],
            cwd=str(_project_root),
            capture_output=True,
            text=True,
            timeout=600,
        )
        if result.returncode != 0:
            raise RuntimeError(
                f"gradle assembleDebug failed:\n{result.stdout}\n{result.stderr}"
            )
        logger.info("APK built at %s", APK_PATH)
    # Skip the (expensive, ~90 MB) reinstall when the APK is unchanged since
    # the last install on THIS device. The marker files live in tmp/, which is
    # git-ignored, so the cache is per-session/per-machine only.
    if (
        _apk_hash_file(device).exists()
        and _apk_hash_file(device).read_text().strip() == _apk_hash()
        and device.is_installed()
    ):
        logger.info("APK unchanged on %s — skipping reinstall", device.serial)
        _grant_app_permissions(device)
        return
    device.install_apk(APK_PATH)
    _mark_apk_installed(device)
    _grant_app_permissions(device)
    logger.info("APK installed on %s", device.serial)


@pytest.hookimpl(tryfirst=True, hookwrapper=True)
def pytest_runtest_makereport(item, call):
    outcome = yield
    rep = outcome.get_result()
    setattr(item, "rep_" + rep.when, rep)
    if rep.failed:
        # Write the artifact before this session's teardown or a later test can
        # overwrite the app/remote state. Do it for setup/call/teardown errors.
        diagnostics = _dump_failure_diagnostics()
        _write_failure_artifact(item, rep, diagnostics)
        excinfo = getattr(call, "excinfo", None)
        if excinfo is not None and isinstance(excinfo.value, NetworkUnavailableError):
            reason = f"environment network unavailable: {excinfo.value}"
            logger.warning("SKIP %s — %s", item.nodeid, reason)
            rep.outcome = "skipped"
            rep.longrepr = (str(item.fspath), 0, reason)
