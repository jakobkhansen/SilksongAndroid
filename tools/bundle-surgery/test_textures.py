"""Desktop integration test using a local Linux depot. No game data is checked in.

Build BundleSurgery and the standalone texturecodec CMake project first.
Put texturecodec beside BundleSurgery.dll or on the native library search path.
Run python test_textures.py <path-to-game-Data> with UnityPy 1.25.4.
"""
import gc
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory

import UnityPy

UnityPy.config.FALLBACK_UNITY_VERSION = "6000.0.61f1"
TOOL = Path(__file__).parent / "bin/Release/net8.0/BundleSurgery.dll"


def run(*args):
    subprocess.run(["dotnet", TOOL, *args], check=True)


def textures(path):
    items = (o.read() for o in UnityPy.load(str(path)).objects if o.type.name == "Texture2D")
    return {t.m_Name: t for t in items}


def check(source, output, block):
    assert output.m_TextureFormat == {4: 48, 6: 50}[block]
    assert output.m_ColorSpace == source.m_ColorSpace
    assert output.m_MipCount == source.m_MipCount
    assert (output.m_Width, output.m_Height) == (source.m_Width, source.m_Height)
    size = 0
    for mip in range(source.m_MipCount):
        w, h = max(1, source.m_Width >> mip), max(1, source.m_Height >> mip)
        size += ((w + block - 1) // block) * ((h + block - 1) // block) * 16
    assert len(output.get_image_data()) == output.m_CompleteImageSize == size
    assert output.image.size == (source.m_Width, source.m_Height)


def check_depot(data, tmp):
    aa = data / "StreamingAssets/aa"
    atlas = next(aa.rglob("abyss.spriteatlas.bundle"))
    original, = textures(atlas).values()
    for mode, block in [("quality", 4), ("optimized", 6)]:
        result = tmp / (mode + ".bundle")
        run("extract-vulkan-android", atlas, result, mode)
        check(original, textures(result)[original.m_Name], block)
        before = result.read_bytes()
        run("extract-vulkan-android", result, result, mode)
        assert result.read_bytes() == before

    # Change the payload without changing the atlas name or dimensions.
    # The DDS path writes an uncompressed UnityFS bundle, so the original
    # BC7 bytes should be present verbatim.
    changed = tmp / "changed.bundle"
    run("extract-vulkan-android", atlas, changed, "dds")
    raw = bytearray(changed.read_bytes())
    offset = raw.index(original.get_image_data())
    raw[offset + 15] ^= 1
    changed.write_bytes(raw)
    run("extract-vulkan-android", changed, changed, "optimized")
    check(original, textures(changed)[original.m_Name], 4)

    normal = next(aa.rglob("utilitytextures_assets_all.bundle"))
    result = tmp / normal.name
    run("extract-vulkan-android", normal, result, "optimized")
    check(textures(normal)["water_normal"], textures(result)["water_normal"], 4)

    # Loose .resS and the small mip tail, down to 1x1.
    loose = data / "globalgamemanagers.assets"
    run("extract-vulkan-android", loose, tmp / loose.name, "quality")
    name = "Splash Screen Unity Logo"
    check(textures(loose)[name], textures(tmp / loose.name)[name], 4)


if __name__ == "__main__":
    with TemporaryDirectory() as work:
        check_depot(Path(sys.argv[1]), Path(work))
        # UnityPy readers form cycles. Release Windows file handles before cleanup.
        gc.collect()
