from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]


def test_native_client_status_matches_landed_modules() -> None:
    android = ROOT / "clients" / "kaliv-android-producer"
    quest = ROOT / "clients" / "kaliv-quest-producer"
    core_readme = (ROOT / "clients" / "kaliv-producer-core" / "README.md").read_text(
        encoding="utf-8"
    )
    producer_docs = (ROOT / "docs" / "PRODUCER.md").read_text(encoding="utf-8")

    assert android.is_dir()
    assert quest.is_dir()

    assert "Android CameraX binding in `clients/kaliv-android-producer`" in core_readme
    assert (
        "Meta Quest 3/3S passthrough Camera2 binding in "
        "`clients/kaliv-quest-producer`"
    ) in core_readme

    assert "future Kaliv Android and Quest capture adapters" not in producer_docs
    assert (
        "platform-specific camera/passthrough adapters remain separate follow-up slices"
        not in producer_docs
    )
    assert "`clients/kaliv-android-producer`" in producer_docs
    assert "Meta Quest 3/3S Camera2 passthrough adapter" in producer_docs


def test_producer_docs_no_longer_claim_the_redirect_limitation() -> None:
    """Issue #181 was fixed in #211; the client docs must not say otherwise."""
    docs = {
        path: path.read_text(encoding="utf-8")
        for path in (
            ROOT / "docs" / "PRODUCER.md",
            ROOT / "clients" / "kaliv-android-producer" / "README.md",
            ROOT / "clients" / "kaliv-quest-producer" / "README.md",
            ROOT / "clients" / "kaliv-producer-core" / "README.md",
        )
    }
    core_readme = docs[ROOT / "clients" / "kaliv-producer-core" / "README.md"]
    assert "## Transport and origin pinning (issue #181)" in core_readme
    for path, text in docs.items():
        assert "(follows redirects)" not in text, path
        assert "currently does by default" not in text, path
        assert "#known-limitation-redirects-issue-181" not in text, path

    # The Python producer accepts an injected httpx.Client, which may follow
    # redirects; only its default transport does not (review of #212).
    producer_docs = docs[ROOT / "docs" / "PRODUCER.md"]
    assert "Neither client follows HTTP redirects" not in producer_docs
    assert "default transport (`httpx.Client()`) does not follow HTTP redirects" in producer_docs

