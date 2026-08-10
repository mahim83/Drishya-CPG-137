import os
from PIL import Image, ImageDraw

logo_path = r"d:\Drishya\AntigravityProjects\app\src\main\res\drawable\drishya_logo.jpg"
original_img = Image.open(logo_path)

# Bounding box of the emblem in the original image (1600x872)
# We crop the emblem and place it on a square canvas with a matching background color
emblem_left = 220
emblem_top = 100
emblem_right = 1380
emblem_bottom = 780

# Crop the emblem
emblem = original_img.crop((emblem_left, emblem_top, emblem_right, emblem_bottom))
emblem_w, emblem_h = emblem.size

# Determine background color by sampling a pixel near the edge
bg_color = original_img.getpixel((emblem_left, emblem_top))

# Create a square canvas
canvas_size = 1160
canvas = Image.new("RGBA", (canvas_size, canvas_size), bg_color + (255,))

# Scale the emblem so it fits nicely inside the safe area (about 70% of the canvas width)
target_w = int(canvas_size * 0.70)
target_h = int(emblem_h * (target_w / emblem_w))

emblem_resized = emblem.resize((target_w, target_h), Image.Resampling.LANCZOS)

# Paste the emblem in the center of the canvas
paste_x = (canvas_size - target_w) // 2
paste_y = (canvas_size - target_h) // 2
canvas.paste(emblem_resized.convert("RGBA"), (paste_x, paste_y))

# The base image for icon generation
cropped = canvas

# Helper to create circular masked image
def make_round(img):
    # Convert to RGBA
    img = img.convert("RGBA")
    mask = Image.new("L", img.size, 0)
    draw = ImageDraw.Draw(mask)
    draw.ellipse((0, 0) + img.size, fill=255)
    
    output = Image.new("RGBA", img.size, (0, 0, 0, 0))
    output.paste(img, (0, 0), mask=mask)
    return output

# Android mipmap directories and sizes
sizes = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192
}

res_path = r"d:\Drishya\AntigravityProjects\app\src\main\res"

for folder, size in sizes.items():
    folder_path = os.path.join(res_path, folder)
    os.makedirs(folder_path, exist_ok=True)
    
    # Generate square launcher icon
    square_resized = cropped.resize((size, size), Image.Resampling.LANCZOS)
    square_path = os.path.join(folder_path, "ic_launcher.webp")
    square_resized.save(square_path, "WEBP", quality=90)
    print(f"Saved {square_path} ({size}x{size})")
    
    # Generate round launcher icon
    round_img = make_round(cropped)
    round_resized = round_img.resize((size, size), Image.Resampling.LANCZOS)
    round_path = os.path.join(folder_path, "ic_launcher_round.webp")
    round_resized.save(round_path, "WEBP", quality=90)
    print(f"Saved {round_path} ({size}x{size})")

print("All launcher icons generated successfully!")
