"""Export additional LumenGram palette variants for all three clients."""
from pathlib import Path
import importlib.util
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT.parent
spec = importlib.util.spec_from_file_location("lumen_icon", Path(__file__).with_name("make_icon.py"))
icon = importlib.util.module_from_spec(spec)
spec.loader.exec_module(icon)
PALETTES = {
    "amethyst": ((205, 150, 255), (47, 15, 100), (229, 190, 255)),
    "lagoon": ((91, 241, 221), (8, 65, 97), (177, 255, 241)),
    "ember": ((255, 185, 112), (111, 24, 63), (255, 219, 175)),
}

def main():
    sheet = Image.new("RGB", (960, 370), "#11101b")
    for index, (name, colors) in enumerate(PALETTES.items()):
        icon.TOP_COLOR, icon.BOTTOM_COLOR, icon.GLOW_COLOR = colors
        image = icon.render(1024, 0, square=True)
        desktop = ROOT / "Telegram/Resources/art/lumen_icons" / (name + ".png")
        image.resize((256, 256), Image.Resampling.LANCZOS).save(desktop)
        web = BUILD / "lumengram-web/public/lumen-icons"
        web.mkdir(parents=True, exist_ok=True)
        image.save(web / (name + ".png"))
        res = BUILD / "lumengram-android/TMessagesProj/src/main/res"
        for density, side in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
            folder = res / ("mipmap-" + density)
            image.resize((side, side), Image.Resampling.LANCZOS).save(folder / ("lumen_icon_" + name + ".png"))
            image.resize((round(side * 2.25), round(side * 2.25)), Image.Resampling.LANCZOS).save(folder / ("lumen_icon_" + name + "_bg.png"))
        sheet.paste(image.resize((256, 256)), (index * 320 + 32, 32))
        ImageDraw.Draw(sheet).text((index * 320 + 110, 315), name.title(), fill="white")
    sheet.save(ROOT / "tools/lumen/extra-icons-preview.png")

if __name__ == "__main__":
    main()
