import os
from PIL import Image

logo_path = r"d:\Drishya\AntigravityProjects\app\src\main\res\drawable\drishya_logo.jpg"
original_logo = r"d:\Drishya\AntigravityProjects\WhatsApp Image 2026-06-28 at 02.44.10.jpeg"

print("Logo exists:", os.path.exists(logo_path))
if os.path.exists(logo_path):
    with Image.open(logo_path) as img:
        print("drishya_logo.jpg size:", img.size, "format:", img.format)

print("Original Logo exists:", os.path.exists(original_logo))
if os.path.exists(original_logo):
    with Image.open(original_logo) as img:
        print("Original size:", img.size, "format:", img.format)

launcher_path = r"d:\Drishya\AntigravityProjects\app\src\main\res\mipmap-xxhdpi\ic_launcher.webp"
if os.path.exists(launcher_path):
    with Image.open(launcher_path) as img:
        print("ic_launcher.webp size:", img.size, "format:", img.format)
