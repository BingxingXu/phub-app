#pragma once
#include <cstring>
#import <Foundation/Foundation.h>
#import <ImageIO/ImageIO.h>
#import <CoreGraphics/CoreGraphics.h>
#include "vision.h"

namespace phub {
// Only the bounded, orientation-normalized JPEG produced by the native picker.
inline bool LoadJPEG(VisionInput& input, llama_model* model, NSString* projector, NSData* jpeg) {
  if (![projector isKindOfClass:NSString.class] || !projector.isAbsolutePath ||
      !jpeg.length || jpeg.length > 256 * 1024) return false;
  CGImageSourceRef source = CGImageSourceCreateWithData((__bridge CFDataRef)jpeg, nullptr);
  if (!source) return false;
  NSDictionary *properties = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0, nullptr));
  NSInteger width = [properties[(__bridge NSString *)kCGImagePropertyPixelWidth] integerValue];
  NSInteger height = [properties[(__bridge NSString *)kCGImagePropertyPixelHeight] integerValue];
  CGImageRef image = width > 0 && height > 0 && width <= 512 && height <= 512
      ? CGImageSourceCreateImageAtIndex(source, 0, nullptr) : nullptr;
  CFRelease(source);
  if (!image) return false;
  const auto w = CGImageGetWidth(image), h = CGImageGetHeight(image);
  if (!w || !h || w > 512 || h > 512) {
    CGImageRelease(image);
    return false;
  }
  std::vector<uint8_t> pixels(w*h*4);
  auto space = CGColorSpaceCreateDeviceRGB();
  auto context = CGBitmapContextCreate(pixels.data(), w, h, 8, w*4, space,
      static_cast<uint32_t>(kCGImageAlphaNoneSkipLast) | kCGBitmapByteOrder32Big);
  CGColorSpaceRelease(space);
  if (!context) { CGImageRelease(image); return false; }
  CGContextDrawImage(context, CGRectMake(0, 0, w, h), image);
  CGContextRelease(context);
  CGImageRelease(image);
  std::vector<uint8_t> rgb(w*h*3);
  for (size_t i = 0; i < w*h; ++i) memcpy(&rgb[i*3], &pixels[i*4], 3);
  return input.Load(model, projector.fileSystemRepresentation, static_cast<int>(w), static_cast<int>(h), rgb);
}
}  // namespace phub
