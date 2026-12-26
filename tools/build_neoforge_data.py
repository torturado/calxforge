#!/usr/bin/env python3
import json
from pathlib import Path
import shutil

def varint(n):
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)

def mc_str(s):
    b = s.encode("utf-8")
    return varint(len(b)) + b

d = json.load(open("neoforge-data/dump.json"))
out_dir = "neoforge-data"

# 1. neoforge_network.bin (NetworkPayloadSetup)
# ConnectionProtocol ordinals in MC 26.4.1: HANDSHAKING=0, PLAY=1, STATUS=2, LOGIN=3, CONFIGURATION=4
proto_map = {"configuration": 4, "play": 1}
buf = bytearray()
buf += varint(2)
for pname in ("configuration", "play"):
    channels = d["payload_registrations"][pname]
    buf += varint(proto_map[pname])
    buf += varint(len(channels))
    for ch in channels:
        buf += mc_str(ch["id"])
        buf += mc_str(ch["id"])
        buf += mc_str(ch["version"])
open(f"{out_dir}/neoforge_network.bin", "wb").write(buf)
print(f"neoforge_network.bin: {len(buf)} bytes")

# 2. c_register.bin (CommonRegisterPayload: version=1, protocol="play", optional channels with SERVERBOUND or empty flow)
common_play = [ch["id"] for ch in d["payload_registrations"]["play"]
               if ch["optional"] and ch["flow"] in ("Optional[SERVERBOUND]", "Optional.empty")]
cbuf = bytearray()
cbuf += varint(1)
cbuf += mc_str("play")
cbuf += varint(len(common_play))
for cid in common_play:
    cbuf += mc_str(cid)
open(f"{out_dir}/c_register.bin", "wb").write(cbuf)
print(f"c_register.bin: {len(cbuf)} bytes, channels={common_play}")

# 3. frozen_order.txt
open(f"{out_dir}/frozen_order.txt", "w").write(
    "\n".join(name.replace(":", "_").replace("/", "_") + ".bin" for name in d["frozen_registries"]) + "\n"
)
print(f"frozen_order.txt: {len(d['frozen_registries'])} entries")

# 4. config_file payloads (filename + varint len + bytes)
for cfg in ("neoforge-synced.toml", "securitycraft-synced.toml", "gravestone-synced.toml"):
    raw = (Path("reference/config") / cfg).read_bytes()
    pbuf = mc_str(cfg) + varint(len(raw)) + raw
    open(f"{out_dir}/cfg_{cfg}.bin", "wb").write(pbuf)
    print(f"cfg_{cfg}.bin: {len(pbuf)} bytes")

channels = [entry["id"] for entry in d["payload_registrations"]["play"]]
Path(out_dir, "play_channels.txt").write_text("\n".join(channels) + "\n")
for name in ("known_registry_data_maps", "extensible_enum_data", "frozen_registry_sync_start", "recipe_content"):
    if not Path(out_dir, name + ".bin").stat().st_size:
        raise ValueError(f"Missing payload for {name}")
recipes = Path(out_dir, "recipe_content.bin")
shutil.copyfile(recipes, "plugins/jei/recipe_content.bin")
Path("plugins/jei/recipe_data.calx").write_text(
    f'module recipe_data\n\npub const RECIPE_CONTENT: [u8; {recipes.stat().st_size}] = embed("recipe_content.bin")\n'
)
Path(out_dir, "dump.json").unlink()
