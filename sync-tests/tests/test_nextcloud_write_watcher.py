"""Unit tests for the server-side WebDAV write barrier."""

import pytest

from infra.nextcloud_log import NextcloudWriteWatcher

PATH = "/remote.php/dav/files/testuser/PicPocketTest/w1/devices.json"
LINE = (
    '127.0.0.1 - testuser [10/Dec/2026:21:19:14 +0000] '
    f'"PUT {PATH} HTTP/1.1" 204 604 "-" "Mozilla/5.0 (Android)"'
)


def watcher() -> NextcloudWriteWatcher:
    return NextcloudWriteWatcher(PATH)


def test_matches_the_server_acknowledged_put():
    w = watcher()
    w._consume([LINE])

    assert w.wait(0.01) == LINE


def test_fails_when_the_stream_ends_without_a_successful_put():
    w = watcher()
    w._consume([LINE.replace('" 204 ', '" 500 ')])
    # _run sets the event in its finally block when the stream ends.
    w._event.set()

    with pytest.raises(RuntimeError, match="stream ended"):
        w.wait(0.01)


def test_ignores_other_methods_paths_and_workers():
    w = watcher()
    w._consume([
        LINE.replace('"PUT ', '"GET '),
        LINE.replace("/PicPocketTest/w1/", "/PicPocketTest/w2/"),
        LINE.replace("/devices.json", "/devices.json.bak"),
    ])

    assert not w._event.is_set()


def test_times_out_without_a_write():
    with pytest.raises(TimeoutError):
        watcher().wait(0.01)


def test_returns_the_matching_line():
    w = watcher()
    w._consume([
        LINE.replace('" 204 ', '" 404 '),
        LINE,
    ])

    assert "204" in w.wait(0.01)
