#include "storage.h"
#include <commdlg.h>
#include <wincodec.h>
#include <wrl/client.h>
#include <wincrypt.h>
#include <algorithm>

namespace phub::local {
namespace {
using Microsoft::WRL::ComPtr;

void Check(HRESULT hr) {
  if (FAILED(hr)) throw Failure{"invalid_image"};
}

// The source and all metadata stay local. Only avatars use a square crop.
std::vector<uint8_t> Resize(const wchar_t* file, Photo* photo) {
  ComPtr<IWICImagingFactory> factory;
  Check(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&factory)));
  ComPtr<IWICBitmapDecoder> decoder;
  Check(factory->CreateDecoderFromFilename(file, nullptr, GENERIC_READ, WICDecodeMetadataCacheOnDemand, &decoder));
  GUID type{};
  Check(decoder->GetContainerFormat(&type));
  if (type != GUID_ContainerFormatJpeg && type != GUID_ContainerFormatPng) throw Failure{"invalid_image"};
  ComPtr<IWICBitmapFrameDecode> frame;
  Check(decoder->GetFrame(0, &frame));
  UINT w = 0, h = 0;
  Check(frame->GetSize(&w, &h));
  if (!w || !h || w > 16384 || h > 16384 || w * h > 64000000) throw Failure{"invalid_image"};
  const auto side = (std::min)(w, h);
  const auto edge = (std::max)(w, h);
  if (photo && edge > 32 * side) throw Failure{"invalid_image"};
  const WICRect crop = photo ? WICRect{0, 0, static_cast<INT>(w), static_cast<INT>(h)}
                             : WICRect{static_cast<INT>((w - side) / 2), static_cast<INT>((h - side) / 2),
                     static_cast<INT>(side), static_cast<INT>(side)};
  ComPtr<IWICBitmapClipper> clipped;
  Check(factory->CreateBitmapClipper(&clipped));
  Check(clipped->Initialize(frame.Get(), &crop));
  ComPtr<IWICBitmapScaler> scaled;
  Check(factory->CreateBitmapScaler(&scaled));
  const UINT bound = (std::max)(512u, edge);
  Check(scaled->Initialize(clipped.Get(), photo ? w * 512 / bound : 256,
                           photo ? h * 512 / bound : 256, WICBitmapInterpolationModeFant));

  // Apply the source orientation to pixels before discarding EXIF.
  WICBitmapTransformOptions rotation = WICBitmapTransformRotate0;
  ComPtr<IWICMetadataQueryReader> metadata;
  if (SUCCEEDED(frame->GetMetadataQueryReader(&metadata))) {
    PROPVARIANT value{};
    if (SUCCEEDED(metadata->GetMetadataByName(L"/app1/ifd/{ushort=274}", &value)) && value.vt == VT_UI2) {
      switch (value.uiVal) {
        case 2: rotation = WICBitmapTransformFlipHorizontal; break;
        case 3: rotation = WICBitmapTransformRotate180; break;
        case 4: rotation = WICBitmapTransformFlipVertical; break;
        case 5: rotation = static_cast<WICBitmapTransformOptions>(WICBitmapTransformRotate90 | WICBitmapTransformFlipHorizontal); break;
        case 6: rotation = WICBitmapTransformRotate90; break;
        case 7: rotation = static_cast<WICBitmapTransformOptions>(WICBitmapTransformRotate90 | WICBitmapTransformFlipVertical); break;
        case 8: rotation = WICBitmapTransformRotate270; break;
      }
    }
    PropVariantClear(&value);
  }
  ComPtr<IWICBitmapFlipRotator> oriented;
  Check(factory->CreateBitmapFlipRotator(&oriented));
  Check(oriented->Initialize(scaled.Get(), rotation));
  ComPtr<IWICFormatConverter> pixels;
  Check(factory->CreateFormatConverter(&pixels));
  Check(pixels->Initialize(oriented.Get(), GUID_WICPixelFormat24bppBGR, WICBitmapDitherTypeNone, nullptr,
                           0, WICBitmapPaletteTypeCustom));
  ComPtr<IStream> memory;
  Check(CreateStreamOnHGlobal(nullptr, TRUE, &memory));
  ComPtr<IWICBitmapEncoder> jpeg;
  Check(factory->CreateEncoder(GUID_ContainerFormatJpeg, nullptr, &jpeg));
  Check(jpeg->Initialize(memory.Get(), WICBitmapEncoderNoCache));
  ComPtr<IWICBitmapFrameEncode> output;
  Check(jpeg->CreateNewFrame(&output, nullptr));
  Check(output->Initialize(nullptr));
  Check(pixels->GetSize(&w, &h));
  Check(output->SetSize(w, h));
  // Only QR scanning needs raw pixels here. Flutter decodes the chat JPEG.
  if (photo && photo->forScan) {
    photo->width = static_cast<int>(w);
    photo->height = static_cast<int>(h);
    photo->rgb.resize(w * h * 3);
    Check(pixels->CopyPixels(nullptr, w * 3, w * h * 3, photo->rgb.data()));
    for (size_t i = 0; i < photo->rgb.size(); i += 3)
      std::swap(photo->rgb[i], photo->rgb[i + 2]);
  }
  auto format = GUID_WICPixelFormat24bppBGR;
  Check(output->SetPixelFormat(&format));
  Check(output->WriteSource(pixels.Get(), nullptr));
  Check(output->Commit());
  Check(jpeg->Commit());
  STATSTG stat{};
  Check(memory->Stat(&stat, STATFLAG_NONAME));
  if (!stat.cbSize.QuadPart || stat.cbSize.QuadPart > (photo ? 256u : 192u) * 1024) throw Failure{"invalid_image"};
  std::vector<uint8_t> result(stat.cbSize.LowPart);
  Check(memory->Seek(LARGE_INTEGER{}, STREAM_SEEK_SET, nullptr));
  ULONG n = 0;
  Check(memory->Read(result.data(), stat.cbSize.LowPart, &n));
  if (n != result.size()) throw Failure{"invalid_image"};
  return result;
}
}  // namespace

std::vector<uint8_t> PickAvatar(HWND owner, Photo* photo) {
  std::wstring path(32768, L'\0');
  OPENFILENAMEW picker{};
  picker.lStructSize = sizeof(picker);
  picker.hwndOwner = owner;
  picker.lpstrFile = path.data();
  picker.nMaxFile = static_cast<DWORD>(path.size());
  picker.lpstrFilter = L"JPEG / PNG\0*.jpg;*.jpeg;*.png\0";
  picker.Flags = OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR | OFN_DONTADDTORECENT;
  if (!GetOpenFileNameW(&picker)) throw Failure{CommDlgExtendedError() ? "failed" : "cancelled"};
  WIN32_FILE_ATTRIBUTE_DATA attrs{};
  const Path file(path.c_str());
  if (file.root_name().wstring().size() != 2 || GetDriveTypeW(file.root_path().c_str()) != DRIVE_FIXED ||
      !GetFileAttributesExW(file.c_str(), GetFileExInfoStandard, &attrs) ||
      (attrs.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) ||
      attrs.nFileSizeHigh || !attrs.nFileSizeLow || attrs.nFileSizeLow > 16 * 1024 * 1024)
    throw Failure{"invalid_image"};
  return Resize(path.c_str(), photo);
}

std::string JpegURL(const std::vector<uint8_t>& bytes) {
  if (bytes.empty() || bytes.size() > 192u * 1024) throw Failure{"invalid_image"};
  DWORD length = 0;
  const auto n = static_cast<DWORD>(bytes.size());
  constexpr DWORD flags = CRYPT_STRING_BASE64 | CRYPT_STRING_NOCRLF;
  if (!CryptBinaryToStringA(bytes.data(), n, flags, nullptr, &length)) throw Failure{"invalid_image"};
  std::string encoded(length, '\0');
  if (!CryptBinaryToStringA(bytes.data(), n, flags, encoded.data(), &length)) throw Failure{"invalid_image"};
  encoded.resize(length);
  return "data:image/jpeg;base64," + encoded;
}

std::vector<uint8_t> AvatarPreview(const std::string& url) {
  constexpr char prefix[] = "data:image/jpeg;base64,";
  if (url.rfind(prefix, 0) != 0 || url.size() > 256 * 1024 + sizeof(prefix)) return {};
  DWORD size = 192 * 1024;
  std::vector<uint8_t> bytes(size);
  if (!CryptStringToBinaryA(url.c_str() + sizeof(prefix) - 1, 0, CRYPT_STRING_BASE64,
                            bytes.data(), &size, nullptr, nullptr)) return {};
  bytes.resize(size);
  return bytes;
}
}  // namespace phub::local
