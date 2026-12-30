"""Prepare Android guest wallpapers with the desktop Teleport transform."""

import shutil
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

from harmony.paths import ProjectPaths
from harmony.wallpaper import WALLPAPER_FILES, prepare_wallpaper


def main(output: Path) -> None:
    sources = ProjectPaths.discover().wallpaper_assets
    destination = output / "wallpapers"
    destination.mkdir(parents=True, exist_ok=True)
    # Keep the desktop runtime and its cache markers out of the APK.
    with TemporaryDirectory() as work:
        paths = ProjectPaths(Path(work))
        for name in WALLPAPER_FILES:
            prepared, _ = prepare_wallpaper(paths, sources / name)
            shutil.copyfile(prepared, destination / name)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
