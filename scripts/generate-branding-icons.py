#!/usr/bin/env python3
"""Renders the web-client branding icons from the DarrenCode logo source.

The server ships resources/server/{code-192.png,code-512.png,favicon.ico} to the
browser as the PWA icon set. Upstream those are Microsoft's VS Code icon, which
is copyrighted and cannot travel with this app, so they are generated here from
our own artwork.

Source: branding/source/darrencode-1024.png, a square master image committed to
the tree. Run when the logo changes; the outputs are committed:

    python3 scripts/generate-branding-icons.py

Requires Pillow. The launcher icons themselves are vector drawables under
android/app/src/main/res/drawable, not derived from this file.
"""

import pathlib
import sys

try:
    from PIL import Image
except ImportError:
    sys.exit("Pillow is required: pip install Pillow")

ROOT = pathlib.Path(__file__).resolve().parent.parent
SOURCE = ROOT / "branding/source/darrencode-1024.png"
OUT_DIR = ROOT / "branding/server"


def load() -> Image.Image:
    if not SOURCE.exists():
        sys.exit(f"logo source not found: {SOURCE}")
    image = Image.open(SOURCE).convert("RGBA")
    if image.width != image.height:
        sys.exit(f"logo source must be square, got {image.width}x{image.height}")
    return image


def main() -> None:
    source = load()
    OUT_DIR.mkdir(parents=True, exist_ok=True)

    for size in (192, 512):
        path = OUT_DIR / f"code-{size}.png"
        source.resize((size, size), Image.Resampling.LANCZOS).save(path, "PNG", optimize=True)
        print(f"  {path.relative_to(ROOT)}  {size}x{size}  {path.stat().st_size} bytes")

    # Browsers pick the size they want out of the .ico, so ship the usual set.
    favicon = OUT_DIR / "favicon.ico"
    source.resize((256, 256), Image.Resampling.LANCZOS).save(
        favicon, "ICO", sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
    )
    print(f"  {favicon.relative_to(ROOT)}  multi-size  {favicon.stat().st_size} bytes")


if __name__ == "__main__":
    main()
