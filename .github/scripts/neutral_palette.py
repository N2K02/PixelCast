"""Check app-owned screen surface colors in a disposable signed-release emulator."""
from collections import Counter
import struct
import re
import xml.etree.ElementTree as ET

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


def updater_hero_frame(raw, xml, package, primary, hero_label="New update available", cta_label="Download update"):
    """Target actual status-card heading and primary Download control, not whole-screen averages."""
    if len(raw)<12:
        raise AssertionError("Invalid raw framebuffer")
    w,h,fmt=struct.unpack_from("<III",raw)
    channels={1:4,2:4,3:3}.get(fmt)
    if channels is None or not (100<=w<=4096 and 100<=h<=4096):
        raise AssertionError("Unsupported framebuffer")
    offset=len(raw)-w*h*channels
    if offset not in (12,16):raise AssertionError("Invalid framebuffer length")
    root=ET.fromstring(xml[xml.index("<"):])
    def rects(label):
        bounds=set()
        for node in root.iter("node"):
            if node.get("package")!=package or label not in (node.get("text"),node.get("content-desc")):continue
            m=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",node.get("bounds",""))
            if m:
                a,b,c,d=map(int,m.groups())
                if 0<=a<c<=w and 0<=b<d<=h:bounds.add((a,b,c,d))
        return sorted(bounds,key=lambda item:(item[1],item[0]))
    if hero_label == cta_label:
        # Idle uses the same exact label for status heading and the primary
        # Check button. Their actual distinct, ordered bounds disambiguate.
        both=rects(hero_label)
        if len(both)!=2 or both[0][3]>=both[1][1]:
            raise AssertionError(f"Expected two separate Idle status/CTA anchors: {both}")
        hero_rect,cta_rect=both
    else:
        hero_matches,cta_matches=rects(hero_label),rects(cta_label)
        if len(hero_matches)!=1 or len(cta_matches)!=1 or hero_matches[0][3]>=cta_matches[0][1]:
            raise AssertionError(f"Expected separate actual status/CTA anchors: {hero_matches}, {cta_matches}")
        hero_rect,cta_rect=hero_matches[0],cta_matches[0]
    def samples(x0,y0,x1,y1):
        for y in range(max(0,y0),min(h,y1),2):
            for x in range(max(0,x0),min(w,x1),2):
                i=offset+(y*w+x)*channels
                yield raw[i:i+3]
    a,b,c,d=hero_rect
    height=d-b
    hero=Counter(nearest_dark_role(px) for px in samples(int(w*.16),b-height//5,int(w*.84),d+height//3))
    total=sum(hero.values())
    if total==0 or hero[37]/total<0.58:
        raise AssertionError(f"Actual update hero must use neutral surfaceContainerHigh #252525: {hero}")
    a,b,c,d=cta_rect
    height=d-b
    cta=Counter(samples(a,b-height//6,c,d+height//6))
    matches=sum(count for px,count in cta.items() if all(abs(x-y)<=2 for x,y in zip(px,primary)))
    if matches<12:raise AssertionError("Actual primary update action did not use system primary")
    return {"hero_neutral_high_fraction":round(hero[37]/total,3),"cta_primary_samples":matches}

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
    w,h=160,320
    raw=bytearray(struct.pack("<IIII",w,h,1,0))
    accent=(166,205,185)
    for y in range(h):
        for x in range(w):
            rgb=(37,37,37) if 60<=y<140 else (accent if 85<=x<150 and 155<=y<205 else (16,16,16))
            raw.extend((*rgb,255))
    xml='<hierarchy><node package="com.example" text="New update available" bounds="[35,80][120,106]"/><node package="com.example" text="Download update" bounds="[90,170][145,190]"/></hierarchy>'
    evidence=updater_hero_frame(bytes(raw),xml,"com.example",accent)
    assert evidence["hero_neutral_high_fraction"] == 1 and evidence["cta_primary_samples"]>12
    idle_xml=xml.replace("New update available","Check for updates").replace("Download update","Check for updates")
    assert updater_hero_frame(bytes(raw),idle_xml,"com.example",accent,"Check for updates","Check for updates")==evidence
    for bad, color in ((bytes(raw).replace(bytes((37,37,37,255)),bytes((30,45,80,255))),accent),(bytes(raw),(180,80,80))):
        try:updater_hero_frame(bad,xml,"com.example",color)
        except AssertionError:continue
        raise RuntimeError("Accepted tinted hero or incorrect primary CTA")
    print("Neutral framebuffer and updater-hero checks passed")


if __name__ == "__main__":
    self_test()
