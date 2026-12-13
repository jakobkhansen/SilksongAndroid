"""Generate scenery.sha256 from a reviewed Linux player data directory.

Run with Python and UnityPy 1.25.4. Review the sprite contents before adding
a name or updating a fingerprint. The launcher never matches on names alone.
"""
import hashlib
import sys
from pathlib import Path

import UnityPy

# Area/environment sprite atlases only. Exclude UI, characters, effects,
# gradients, masks and the generically named tk2d animation collections.
SCENERY = """
abyss ant antbg bay bay_deep_caves bay_lab bay_mansion bay_room bay_ship
bay_treasure_island bell bellhouse bellshrine black_thread_bg blue_plants
bonetown caravan_interior caravan_spa catacombs chapel church city city_spa
city_station cliffs clover clover_extras cog conductor_room coral coral_bg
coral_crust_walls core cradle dock dock_dial_room enclave furnace furniture
gallery grey grey_clover grey_grave grey_waterwheel grey_windmill hang hbone
jail library mausoleum mausoleumwall memory memory_cradle memory_deepnest
organ peak pilgrims_rest pilgrims_rest_interior pinstress_hut restaurant
rock_bg room_doctor room_pinsmith room_pinstress_interior room_relic sauna
shellwood silk_abyss skull_cave slab song song_shrine song_station stone
surface swamp swamp_hut theatre under understore vents ward weave weave_bg
web widow_forum witch_hut
""".split()


def generate(data):
    UnityPy.config.FALLBACK_UNITY_VERSION = "6000.0.61f1"
    bundles = {p.name: p for p in (data / "StreamingAssets/aa").rglob("*.spriteatlas.bundle")}
    for area in SCENERY:
        path = bundles[area + ".spriteatlas.bundle"]
        for obj in UnityPy.load(str(path)).objects:
            if obj.type.name != "Texture2D":
                continue
            texture = obj.read()
            if (texture.m_TextureFormat == 25 and texture.m_ColorSpace == 1
                    and texture.m_MipCount == 1 and not texture.m_IsReadable):
                digest = hashlib.sha256(texture.get_image_data()).hexdigest()
                yield f"{digest} {texture.m_Name}"


if __name__ == "__main__":
    Path(__file__).with_name("scenery.sha256").write_text(
        "".join(line + "\n" for line in generate(Path(sys.argv[1]))),
        encoding="utf-8", newline="\n")
