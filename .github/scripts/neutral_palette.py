"""Check app-owned screen surface colors in a disposable signed-release emulator."""
from collections import Counter
import struct

# Shared dashboard dark role values; accent icons and media are not sampled as surfaces.
DARK_ROLE_VALUES = (16, 23, 28, 32, 37, 45, 54)
BANDS = {"header": (0.05, 0.13), "main": (0.18, 0.86), "navigation": (0.90, 0.98)}


def nearest_dark_role(rgb):
    # Allow at most two levels of emulator framebuffer rounding.
    return next((value for value in DARK_ROLE_VALUES
                 if all(abs(channel - value) <= 2 for channel in rgb)), None)


def neutral_frame(raw):
    """ADB screencap without -p returns a bounded RGBA/RGBX/RGB framebuffer."""
    if len(raw) < 12:
        raise AssertionError("Invalid raw framebuffer")
    width, height, fmt = struct.unpack_from("<III", raw)
    channels = {1: 4, 2: 4, 3: 3}.get(fmt)
    if channels is None or not (100 <= width <= 4096 and 100 <= height <= 4096):
        raise AssertionError(f"Unsupported screenshot format or size: {width}x{height} fmt={fmt}")
    offset = len(raw) - width * height * channels
    if offset not in (12, 16):
        raise AssertionError("Invalid framebuffer length")
    evidence = {}
    for name, (start, end) in BANDS.items():
        samples = Counter()
        for yi in range(21):
            y = round(height * (start + (end - start) * yi / 20))
            for xi in range(61):
                x = round(width * (0.02 + 0.96 * xi / 60))
                index = offset + (y * width + x) * channels
                role = nearest_dark_role(raw[index:index + 3])
                samples[role] += 1
        total = sum(samples.values())
        # Text/icons/logos may use brighter colors. The large filled surfaces
        # must remain overwhelmingly shared neutral shades.
        fraction = (total - samples[None]) / total
        if fraction < 0.60:
            raise AssertionError(f"{name} does not use neutral charcoal surfaces: {samples}")
        if name == "main":
            if samples[16] / total < 0.04 or sum(samples[v] for v in (28,32,37,45)) / total < 0.08:
                raise AssertionError(f"Expected near-black background plus charcoal panels: {samples}")
        evidence[name] = {"neutral_fraction": round(fraction, 3),
                          "dominant_roles": [f"#{v:02X}{v:02X}{v:02X}" for v, _ in samples.most_common(4) if v is not None]}
    return evidence


def self_test():
    def frame(navy=False, bright=False):
        w, h = 160, 320
        data = bytearray(struct.pack("<IIII", w,h,1,0))
        for y in range(h):
            for x in range(w):
                value = 23 if y < h*.15 or y > h*.87 else (16 if x < 16 or x > 144 else 28)
                rgb = (245,245,245) if bright else ((13,16,24) if navy else (value,)*3)
                data.extend((*rgb,255))
        return bytes(data)
    assert neutral_frame(frame())["main"]["neutral_fraction"] == 1.0
    for raw in (frame(navy=True), frame(bright=True), b"invalid"):
        try:
            neutral_frame(raw)
            raise RuntimeError("Accepted non-neutral or malformed screenshot")
        except AssertionError:
            pass
    print("Neutral framebuffer parser tests passed")


if __name__ == "__main__":
    self_test()
