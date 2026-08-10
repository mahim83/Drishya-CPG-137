from PIL import Image
import numpy as np

logo_path = r"d:\Drishya\AntigravityProjects\app\src\main\res\drawable\drishya_logo.jpg"
with Image.open(logo_path) as img:
    gray = img.convert("L")
    arr = np.array(gray)
    
    # Calculate average brightness along rows and columns
    row_means = np.mean(arr, axis=1)
    col_means = np.mean(arr, axis=0)
    
    # Background is white (brightness ~255). Let's see where it drops significantly.
    # We will find the range where row/col mean is less than, say, 250.
    ymin = np.where(row_means < 250)[0][0]
    ymax = np.where(row_means < 250)[0][-1]
    xmin = np.where(col_means < 250)[0][0]
    xmax = np.where(col_means < 250)[0][-1]
    
    print(f"Emblem bounds (mean < 250): xmin={xmin}, xmax={xmax}, ymin={ymin}, ymax={ymax}")
    print(f"Emblem size: width={xmax - xmin}, height={ymax - ymin}")
    
    # Let's write a cropped image to check if it's correct
    # We want a square crop that contains the emblem. Since height is smaller (ymax - ymin),
    # we can use the height as the square size and center it horizontally around the emblem center.
    center_x = (xmin + xmax) // 2
    center_y = (ymin + ymax) // 2
    size = int((ymax - ymin) * 1.05) # Add a small 5% padding
    
    # Clamp size to not exceed image dimensions
    size = min(size, img.height, img.width)
    
    crop_xmin = max(0, center_x - size // 2)
    crop_xmax = min(img.width, crop_xmin + size)
    crop_ymin = max(0, center_y - size // 2)
    crop_ymax = min(img.height, crop_ymin + size)
    
    print(f"Suggested square crop coordinates: xmin={crop_xmin}, xmax={crop_xmax}, ymin={crop_ymin}, ymax={crop_ymax}")
