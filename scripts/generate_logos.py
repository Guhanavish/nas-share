import os
from PIL import Image, ImageDraw

ROOT_DIR = r"G:\Cloudfare"
SRC_IMG = os.path.join(ROOT_DIR, "Green Abstract Nasend Ribbon Emblem.png")

if not os.path.exists(SRC_IMG):
    raise FileNotFoundError(f"Source emblem not found: {SRC_IMG}")

src = Image.open(SRC_IMG).convert("RGBA")
print(f"Loaded source image {SRC_IMG} with size {src.size}")

def resize_image(im, size):
    return im.resize((size, size), Image.Resampling.LANCZOS)

def create_circular_icon(im, size):
    resized = resize_image(im, size)
    mask = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(mask)
    draw.ellipse((0, 0, size - 1, size - 1), fill=255)
    
    # Background circular plate
    bg = Image.new("RGBA", (size, size), (12, 13, 12, 255))
    output = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    # Paste resized emblem with a bit of margin
    margin = int(size * 0.08)
    inner_size = size - 2 * margin
    inner = resize_image(im, inner_size)
    bg.paste(inner, (margin, margin), inner)
    output.paste(bg, (0, 0), mask)
    return output

def create_adaptive_foreground(im, size=432):
    # Adaptive icons: 108dp canvas, safe zone is inner 72dp (approx 66%)
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    emblem_size = int(size * 0.70)
    resized_emblem = resize_image(im, emblem_size)
    offset = (size - emblem_size) // 2
    canvas.paste(resized_emblem, (offset, offset), resized_emblem)
    return canvas

def create_tv_banner(im, width=320, height=180):
    canvas = Image.new("RGBA", (width, height), (12, 13, 12, 255))
    emblem_size = int(height * 0.75)
    resized = resize_image(im, emblem_size)
    offset_x = (width - emblem_size) // 2
    offset_y = (height - emblem_size) // 2
    canvas.paste(resized, (offset_x, offset_y), resized)
    return canvas

# 1. Site assets
site_public = os.path.join(ROOT_DIR, "apps", "site", "public")
os.makedirs(site_public, exist_ok=True)

resize_image(src, 512).save(os.path.join(site_public, "logo.png"), "PNG")
resize_image(src, 512).save(os.path.join(site_public, "android-chrome-512x512.png"), "PNG")
resize_image(src, 192).save(os.path.join(site_public, "android-chrome-192x192.png"), "PNG")
resize_image(src, 180).save(os.path.join(site_public, "apple-touch-icon.png"), "PNG")
resize_image(src, 32).save(os.path.join(site_public, "favicon.png"), "PNG")
resize_image(src, 32).save(os.path.join(site_public, "favicon-32x32.png"), "PNG")
resize_image(src, 16).save(os.path.join(site_public, "favicon-16x16.png"), "PNG")

# Generate SVG favicon wrapping the base64 or clean data URI
import base64
with open(os.path.join(site_public, "favicon.png"), "rb") as f:
    b64_fav = base64.b64encode(f.read()).decode("utf-8")

svg_content = f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32">
  <image href="data:image/png;base64,{b64_fav}" width="32" height="32" />
</svg>'''
with open(os.path.join(site_public, "favicon.svg"), "w", encoding="utf-8") as f:
    f.write(svg_content)

print("Generated site public assets.")

# 2. Windows Desktop assets
win_public = os.path.join(ROOT_DIR, "apps", "windows", "public")
os.makedirs(win_public, exist_ok=True)
resize_image(src, 512).save(os.path.join(win_public, "logo.png"), "PNG")
resize_image(src, 32).save(os.path.join(win_public, "favicon.png"), "PNG")

win_icons = os.path.join(ROOT_DIR, "apps", "windows", "src-tauri", "icons")
os.makedirs(win_icons, exist_ok=True)
resize_image(src, 512).save(os.path.join(win_icons, "icon.png"), "PNG")
resize_image(src, 128).save(os.path.join(win_icons, "128x128.png"), "PNG")
resize_image(src, 32).save(os.path.join(win_icons, "32x32.png"), "PNG")

# Multi-resolution ICO for Windows
ico_sizes = [(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]
src.save(os.path.join(win_icons, "icon.ico"), format="ICO", sizes=ico_sizes)
print("Generated Windows desktop icons.")

# 3. Android mipmaps and drawables
android_res = os.path.join(ROOT_DIR, "apps", "android", "app", "src", "main", "res")
drawable_dir = os.path.join(android_res, "drawable")
os.makedirs(drawable_dir, exist_ok=True)

resize_image(src, 512).save(os.path.join(drawable_dir, "app_logo.png"), "PNG")
create_adaptive_foreground(src, 432).save(os.path.join(drawable_dir, "ic_launcher_foreground_img.png"), "PNG")
create_tv_banner(src, 320, 180).save(os.path.join(drawable_dir, "tv_banner_img.png"), "PNG")

mipmap_specs = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192
}

for folder, px in mipmap_specs.items():
    target_dir = os.path.join(android_res, folder)
    os.makedirs(target_dir, exist_ok=True)
    resize_image(src, px).save(os.path.join(target_dir, "ic_launcher.png"), "PNG")
    create_circular_icon(src, px).save(os.path.join(target_dir, "ic_launcher_round.png"), "PNG")

print("Generated Android drawables and mipmaps.")
print("ALL ASSETS GENERATED SUCCESSFULLY!")
