from importlib.metadata import version
from pathlib import Path


def test_installed_version_matches_repository_version():
    version_file = Path(__file__).resolve().parents[2] / "VERSION"
    if version_file.is_file():
        assert version("androidctl") == version_file.read_text(encoding="utf-8").strip()
