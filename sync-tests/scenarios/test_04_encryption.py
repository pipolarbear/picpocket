import json
import logging
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import pytest

from devices.pdf_utils import generate_and_push
from devices.tracing import (
    ENCRYPTION_GATING,
    WRONG_PASSPHRASE,
    pattern_with_convergence,
    sync_until,
    sync_with_false_mutex_retry,
    wait_for_pattern_with_false_mutex_retry,
)
from scenarios._integrity import assert_drive_verified

logger = logging.getLogger(__name__)


class TestEncryption:
    @pytest.fixture(autouse=True)
    def setup(self, reset_state, reset_state_b, ensure_drive_configured, emu_a, emu_b):
        self.emu_a = emu_a
        self.emu_b = emu_b

    def test_encrypted_drive_blocks_other_device(
        self, emu_a, emu_b, watcher_a, watcher_b, oracle, two_devices
    ):
        # Device A imports and enables encryption with a passphrase.
        generate_and_push(emu_a.adb, "test-enc", pages=1)
        emu_a.open_app()
        emu_a.import_pdf("test-enc.pdf")
        assert emu_a.wait_for_local_doc("test-enc"), "test-enc import did not finish"
        sync_with_false_mutex_retry(emu_a, watcher_a)
        assert_drive_verified(oracle, drive_finality=True)

        # The app's provider-side write verification can succeed before the
        # Nextcloud client flushes the WebDAV PUT. Wait for the server's own
        # access-log acknowledgment before reading the registry.
        since = time.time()
        with oracle.watch_write("/PicPocketTest/devices.json", since=since) as registry_write:
            self._enable_encryption(emu_a, "test-passphrase-123")
            # Enabling encryption launches a sync inside the SyncViewModel scope;
            # triggering another one would navigate home and cancel it ("Job was
            # cancelled"), so wait without re-triggering.
            sync_with_false_mutex_retry(emu_a, watcher_a, trigger=False, timeout=150.0)
            registry_write.wait(timeout=60.0)

        # The shared registry must now report the Drive as encrypted.
        reg = json.loads(oracle.get_file_content("/PicPocketTest/devices.json"))
        assert reg.get("encrypted") is True, (
            f"Server devices.json not marked encrypted: {reg}"
        )

        # Device B (fresh device, unencrypted local state) selects the folder
        # and tries to sync — it must be gated because the Drive is encrypted.
        emu_b.ensure_drive_configured()
        result = wait_for_pattern_with_false_mutex_retry(
            emu_b, watcher_b, ENCRYPTION_GATING
        )
        logger.info("Encryption gating on B: %s", result)

        # The gating error renders on the Sync screen; ensure_drive_configured
        # may leave B on Settings (kept-config fast path), so navigate there.
        self._open_sync_screen(emu_b)
        assert emu_b.hierarchy_contains("This Drive is encrypted", timeout=10.0), (
            "Encryption error not shown on B"
        )

        # Entering the correct passphrase restores sync (auto-sync again, so
        # wait without re-triggering to avoid cancelling it).
        self._enable_encryption(emu_b, "test-passphrase-123")
        sync_with_false_mutex_retry(emu_b, watcher_b, trigger=False, timeout=150.0)

        # B's first post-passphrase sync can read a stale listing and skip the
        # doc ("undecodable metadata"); re-sync until it actually lands in the
        # local store (ground truth; the home UI can lag a recomposition).
        emu_b._go_home(timeout=10.0)
        assert sync_until(
            emu_b, watcher_b,
            check=lambda: emu_b.find_local_doc("test-enc") is not None,
        ), "Doc not present on B after passphrase"

        # A rotates the passphrase: the re-encrypt sync writes generation 2 to
        # the Drive, which stales B out (B only knows generation 1).
        self._change_passphrase(emu_a, "test-passphrase-456")
        sync_with_false_mutex_retry(emu_a, watcher_a, trigger=False, timeout=150.0)
        assert_drive_verified(oracle, drive_finality=True)

        # B's client bridge lags A's re-encrypt writes by one refresh cycle, so
        # a single sync reads the stale listing (generation 1) and completes as
        # a no-op. Re-trigger until B observes generation 2 and is gated.
        stale = pattern_with_convergence(
            emu_b, watcher_b, WRONG_PASSPHRASE
        )
        logger.info("Stale passphrase gating on B: %s", stale)
        self._open_sync_screen(emu_b)
        # The wrong-passphrase error is a transient in-memory SyncState, not
        # persisted. If it isn't showing yet, trigger one more gating sync while
        # the Sync screen is visible so the error is freshly set.
        if not emu_b.hierarchy_contains("Wrong passphrase", timeout=5.0):
            emu_b.trigger_sync()
        assert emu_b.hierarchy_contains("Wrong passphrase", timeout=10.0), (
            "Wrong-passphrase error not shown on B"
        )

        # B adopts the new passphrase and syncs again.
        self._change_passphrase(emu_b, "test-passphrase-456")
        sync_with_false_mutex_retry(emu_b, watcher_b, trigger=False, timeout=150.0)
        emu_b._go_home(timeout=10.0)
        assert sync_until(
            emu_b, watcher_b,
            check=lambda: emu_b.find_local_doc("test-enc") is not None,
        ), "Doc not present on B after P2"

    @staticmethod
    def _visible_texts(emu) -> list[str]:
        try:
            return [
                tv.get_text()
                for tv in emu.d(className="android.widget.TextView")
                if tv.get_text()
            ]
        except Exception:  # noqa: BLE001 - diagnostics only
            return []

    @staticmethod
    def _open_sync_screen(emu):
        """Open the app's Settings -> Sync screen, retrying the navigation.

        open_settings() can fail silently and the Settings row can be missed by
        the text selector. Confirm the Sync screen is up by checking its
        top-of-screen status card, which is always visible.
        """
        if emu.open_sync_screen(timeout=15.0):
            return
        texts = TestEncryption._visible_texts(emu)
        raise AssertionError(
            f"Sync screen did not open on {emu.serial}; visible texts={texts}"
        )

    @staticmethod
    def _save_hierarchy(emu, slug: str) -> str:
        try:
            xml = emu.d.dump_hierarchy()
        except Exception as exc:  # noqa: BLE001 - diagnostics only
            return f"<hierarchy error: {exc}>"
        path = Path(__file__).resolve().parent.parent / "tmp" / f"encryption-{slug}-hierarchy.xml"
        try:
            path.write_text(xml)
        except Exception:  # noqa: BLE001 - diagnostics only
            pass
        return str(path)

    @staticmethod
    def _describe_nodes(xml_path: str, label: str) -> str:
        try:
            root = ET.parse(xml_path).getroot()
        except Exception as exc:  # noqa: BLE001 - diagnostics only
            return f"<xml error: {exc}>"
        matches = []
        for node in root.iter("node"):
            text = node.get("text") or ""
            desc = node.get("content-desc") or ""
            if label in text or label in desc:
                matches.append(
                    f"text={text!r} desc={desc!r} bounds={node.get('bounds')} "
                    f"visible={node.get('visible-to-user')} enabled={node.get('enabled')}"
                )
        return "; ".join(matches) if matches else "<no matching node>"

    @staticmethod
    def _open_passphrase_dialog(emu, label: str):
        # Read the node's bounds from the hierarchy: the text selector can
        # miss a visible Compose button, but the hierarchy dump has it.
        if emu.tap_text_by_bounds(label, timeout=2.0):
            return
        # The Sync screen has a vertical page scroll plus a horizontal
        # retention-chip row. Try each scrollable so we do not scroll the
        # horizontal row (or overshoot the encryption buttons) and miss them.
        for scrollable in emu.d(scrollable=True):
            try:
                scrollable.scroll.to(text=label)
            except Exception:  # noqa: BLE001 - wrong container, try the next
                continue
            if emu.tap_text_by_bounds(label, timeout=2.0):
                return
        # Fallback: short swipes, checking after each so we do not jump past
        # the encryption card to Sync Management.
        for _ in range(8):
            if emu.tap_text_by_bounds(label, timeout=1.0):
                return
            try:
                emu.d.swipe(0.5, 0.65, 0.5, 0.45, duration=0.2)
            except Exception:  # noqa: BLE001 - swipe is best-effort
                pass
            time.sleep(0.4)
        # The node can appear only after the final swipe; check once more.
        if emu.tap_text_by_bounds(label, timeout=3.0):
            return
        texts = TestEncryption._visible_texts(emu)
        failure_path = TestEncryption._save_hierarchy(
            emu, label.replace(" ", "-").lower() + "-failure"
        )
        raise AssertionError(
            f"{label} button not found on {emu.serial}; visible texts={texts}; "
            f"failure_hierarchy={failure_path}; "
            f"nodes={TestEncryption._describe_nodes(failure_path, label)}"
        )

    @staticmethod
    def _fill_passphrase_fields(emu, passphrase: str, label: str):
        """Wait for the dialog, fill both fields, and tap Save.

        The EditText selector can miss Compose fields; force a fresh hierarchy
        snapshot and retry before giving up.
        """
        marker = "Enter a new passphrase" if "Change" in label else "Set a passphrase"
        assert emu.hierarchy_contains(marker, timeout=10.0), (
            f"{label} dialog not shown on {emu.serial}"
        )
        fields = None
        deadline = time.time() + 10.0
        while time.time() < deadline:
            try:
                emu.d.dump_hierarchy()
            except Exception:  # noqa: BLE001 - snapshot may be transient
                pass
            fields = emu.d(className="android.widget.EditText")
            if len(fields) >= 2:
                break
            time.sleep(0.5)
        assert fields and len(fields) >= 2, "Passphrase dialog fields not found"
        fields[0].set_text(passphrase)
        fields[1].set_text(passphrase)
        assert emu.tap_text_by_bounds("Save", timeout=5.0), (
            "Save button not found in passphrase dialog"
        )

    @staticmethod
    def _enable_encryption(emu, passphrase: str):
        """Open Sync screen and enable encryption via the passphrase dialog.

        The "Enable Encryption" button lives in the Sync screen's Encryption
        section. It opens a "Set Encryption Passphrase" dialog with Passphrase
        + Confirm passphrase fields, confirmed with "Save".

        Fields are filled with set_text (not send_keys): the Compose
        OutlinedTextFields never receive IME keystrokes from uiautomator's
        send_keys, which left them empty and made Save a silent no-op.
        """
        TestEncryption._open_sync_screen(emu)
        TestEncryption._open_passphrase_dialog(emu, "Enable Encryption")
        TestEncryption._fill_passphrase_fields(emu, passphrase, "Enable Encryption")

        assert emu.hierarchy_contains("Drive files are encrypted at rest", timeout=10.0), (
            "Encryption did not enable on %s (passphrase fields not populated)" % emu.serial
        )

    @staticmethod
    def _change_passphrase(emu, passphrase: str):
        """Rotate the passphrase via the "Change Passphrase" dialog.

        Same two-field dialog as enabling, confirmed with Save; the dialog only
        opens while encryption is already enabled.
        """
        TestEncryption._open_sync_screen(emu)
        TestEncryption._open_passphrase_dialog(emu, "Change Passphrase")
        TestEncryption._fill_passphrase_fields(emu, passphrase, "Change Passphrase")

        assert emu.hierarchy_contains("Drive files are encrypted at rest", timeout=10.0), (
            "Encryption did not stay enabled on %s after change" % emu.serial
        )
