import logging
import time

import pytest

from devices.pdf_utils import generate_and_push
from devices.tracing import sync_until, sync_with_false_mutex_retry
from scenarios._integrity import assert_drive_verified
from scenarios import test_04_encryption as enc

logger = logging.getLogger(__name__)


class TestSyncSetupCode:
    @pytest.fixture(autouse=True)
    def setup(self, reset_state, reset_state_b, ensure_drive_configured, emu_a, emu_b):
        self.emu_a = emu_a
        self.emu_b = emu_b

    def test_fresh_device_joins_after_rotation_via_setup_code(
        self, emu_a, emu_b, watcher_a, watcher_b, oracle, two_devices
    ):
        # Device A: import, sync, enable encryption (generation 1), then rotate
        # to generation 2. A fresh device entering the correct passphrase would
        # previously be rejected as if it were wrong; the setup code carries the
        # generation so it joins.
        generate_and_push(emu_a.adb, "setup-code", pages=1)
        emu_a.open_app()
        emu_a.import_pdf("setup-code.pdf")
        assert emu_a.wait_for_local_doc("setup-code"), "setup-code import did not finish"
        sync_with_false_mutex_retry(emu_a, watcher_a)
        assert_drive_verified(oracle, drive_finality=True)

        enc.TestEncryption._enable_encryption(emu_a, "test-passphrase-123")
        sync_with_false_mutex_retry(emu_a, watcher_a, trigger=False, timeout=150.0)

        enc.TestEncryption._change_passphrase(emu_a, "test-passphrase-456")
        sync_with_false_mutex_retry(emu_a, watcher_a, trigger=False, timeout=150.0)
        assert_drive_verified(oracle, drive_finality=True)

        # A shares its sync setup as a code.
        code = _open_share_and_read_code(emu_a)
        assert code.startswith("picpocket-sync:"), f"unexpected setup code: {code[:40]}"

        # B is a fresh device (no folder, no passphrase). Applying the pasted
        # setup code configures the folder and the passphrase+generation, then
        # syncs — it must succeed.
        _apply_setup_code(emu_b, code)

        emu_b._go_home(timeout=10.0)
        assert sync_until(
            emu_b, watcher_b,
            check=lambda: emu_b.find_local_doc("setup-code") is not None,
        ), "Doc not present on B after applying the setup code"


def _open_share_and_read_code(emu) -> str:
    enc.TestEncryption._open_sync_screen(emu)
    assert emu.tap_text_by_bounds("Share setup", timeout=10.0), "Share setup button not found"
    # The Sync screen opens the share setup screen. Its own "Share setup"
    # button opens the QR/text code sheet.
    assert emu.hierarchy_contains("This Device", timeout=10.0), "Share setup screen not shown"
    assert emu.tap_text_by_bounds("Share setup", timeout=10.0), (
        "Share setup screen button not found"
    )
    code = emu.hierarchy_text_starting_with("picpocket-sync:", timeout=10.0)
    assert code, "Setup code not shown"
    return code


def _apply_setup_code(emu, code: str) -> None:
    failures = []
    for attempt in range(1, 3):
        try:
            if _try_apply_setup_code(emu, code):
                logger.info("Applied setup code on %s (attempt %d)", emu.serial, attempt)
                return
        except Exception as exc:  # noqa: BLE001 - retry the whole join flow
            logger.warning("Setup attempt %d failed on %s: %s", attempt, emu.serial, exc)
        # Capture the real failure screen before _go_home walks back through
        # Settings; the final home screen says nothing about why it failed.
        failures.append(_visible_state(emu))
        emu._go_home(timeout=10.0)
    raise AssertionError(
        f"Setup was not applied on {emu.serial}; last state={failures[-1]}"
    )


def _visible_state(emu) -> str:
    try:
        texts = [
            tv.get_text()
            for tv in emu.d(className="android.widget.TextView")
            if tv.get_text()
        ]
    except Exception:  # noqa: BLE001 - diagnostics only
        texts = []
    return f"current={emu.d.app_current()} texts={texts}"


def _try_apply_setup_code(emu, code: str) -> bool:
    enc.TestEncryption._open_sync_screen(emu)
    if not emu.tap_text_by_bounds("Join existing setup", timeout=10.0):
        return False
    # Wait for the setup screen and its paste field to compose.
    if not emu.hierarchy_contains("Join existing sync", timeout=10.0):
        return False
    fields = None
    deadline = time.time() + 10.0
    while time.time() < deadline:
        els = emu.d(className="android.widget.EditText")
        if len(els) >= 1:
            fields = els
            break
        time.sleep(0.5)
    if not fields or len(fields) < 1:
        return False
    fields[0].set_text(code)
    if not emu.tap_text_by_bounds("Apply", timeout=5.0):
        return False

    # Applying launches the SAF picker (pre-navigated to the shared folder);
    # the user still confirms the folder to grant access.
    emu.select_saf_folder("PicPocketTest")
    # ALLOW is a system dialog and can appear late under full-suite load; when
    # the grant is already held the picker returns directly to the app. Poll
    # for either signal instead of spending a fixed wait on each.
    # The setup screen's own title is "Sync setup", so the connected card is
    # the only reliable sign the join was applied; only it has "Change setup".
    deadline = time.time() + 60.0
    allow_tapped = False
    while time.time() < deadline:
        if not allow_tapped and emu.tap_text_by_bounds("ALLOW", timeout=1.0):
            # The button can stay in the next accessibility snapshot for a
            # moment; only ever tap it once so the second tap cannot land on
            # whatever is underneath the dismissed dialog.
            allow_tapped = True
            continue
        if emu.hierarchy_contains("Change setup", timeout=1.0, kind="text", exact=True):
            return True
        time.sleep(0.5)
    return False
