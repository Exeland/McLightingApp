import argparse
import hashlib
import json
from pathlib import Path
import re
import struct

MAX_SIZE = 0xF0000
OUTPUT = Path(__file__).resolve().parents[1] / "app/src/main/assets/firmware"


def manifest(image, hardware_id, api_version):
    if not 288 <= len(image) <= MAX_SIZE or image[0] != 0xE9 or not 1 <= image[1] <= 16:
        raise ValueError("Invalid ESP8266 OTA image header or slot size")
    # This profile can write either slot in McLightingIDF partitions.csv.
    entry = struct.unpack_from("<I", image, 4)[0]
    if not 0x40210010 < entry < 0x40300010:
        raise ValueError("Image entry address is outside the first OTA slot")
    offset, checksum, descriptor = 8, 0xEF, None
    for segment in range(image[1]):
        _, length = struct.unpack_from("<II", image, offset)
        start = offset + 8
        offset = start + length
        if offset > len(image):
            raise ValueError("Truncated segment")
        if segment < 2 and length >= 256 and image[start:start + 4] == b"\x32\x54\xcd\xab":
            descriptor = image[start:start + 256]
        for value in image[start:offset]:
            checksum ^= value
    end = (offset + 16) & ~15
    if end + 32 != len(image) or image[end - 1] != checksum:
        raise ValueError("Invalid ESP8266 checksum or appended digest length")
    digest = hashlib.sha256(image[:end]).digest()
    if image[end:] != digest:
        raise ValueError("Invalid appended ESP8266 SHA-256")
    if descriptor is None or descriptor[48:80].split(b"\0")[0] != b"McLighting":
        raise ValueError("Expected the McLighting application OTA image")
    version = descriptor[16:48].split(b"\0")[0].decode("ascii")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("Expected the version.txt version in the application descriptor")
    return dict(manifest_version=1, type="McLighting", hardware_id=hardware_id,
                version=version, build_id=digest.hex(), api_version=api_version,
                file="McLighting.bin", size=len(image), sha256=hashlib.sha256(image).hexdigest())


def main():
    parser = argparse.ArgumentParser(description="Import an explicitly approved McLightingIDF OTA image")
    parser.add_argument("image", type=Path)
    parser.add_argument("--hardware-id", required=True, choices=["mclighting-esp8266-ota-f0000"])
    parser.add_argument("--api-version", required=True, type=int, choices=[1])
    options = parser.parse_args()
    try:
        with options.image.open("rb") as source:
            image = source.read(MAX_SIZE + 1)
        metadata = manifest(image, options.hardware_id, options.api_version)
    except (OSError, ValueError, struct.error) as error:
        parser.error(str(error))
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / "McLighting.bin").write_bytes(image)
    (OUTPUT / "manifest.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metadata, indent=2))


if __name__ == "__main__":
    main()
