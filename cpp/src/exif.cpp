#include "spherecam/exif.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <ctime>
#include <cstring>
#include <limits>
#include <string>
#include <utility>
#include <vector>

namespace spherecam {
namespace {

// TIFF header byte markers (little-endian Intel "II" + TIFF magic 42).
constexpr uint8_t kTiffByteOrderI = 'I';
constexpr uint16_t kTiffMagic = 42;
constexpr uint32_t kTiffIfd0Offset = 8;
constexpr std::size_t kExifHeaderBytes = 6;
constexpr std::size_t kIfdEntryBytes = 12;

// TIFF field types (TIFF 6.0 / EXIF 2.32).
constexpr uint16_t kTypeByte = 1;
constexpr uint16_t kTypeAscii = 2;
constexpr uint16_t kTypeShort = 3;
constexpr uint16_t kTypeLong = 4;
constexpr uint16_t kTypeRational = 5;

// IFD0 tags (must be written in strictly ascending tag order).
constexpr uint16_t kTagMake = 0x010F;
constexpr uint16_t kTagModel = 0x0110;
constexpr uint16_t kTagOrientation = 0x0112;
constexpr uint16_t kTagXResolution = 0x011A;
constexpr uint16_t kTagYResolution = 0x011B;
constexpr uint16_t kTagResolutionUnit = 0x0128;
constexpr uint16_t kTagSoftware = 0x0131;
constexpr uint16_t kTagDateTime = 0x0132;
constexpr uint16_t kTagExifIfdPointer = 0x8769;
constexpr uint16_t kTagGpsIfdPointer = 0x8825;

// Exif sub-IFD tags (ascending order).
constexpr uint16_t kTagDateTimeOriginal = 0x9003;
constexpr uint16_t kTagColorSpace = 0xA001;
constexpr uint16_t kTagPixelXDimension = 0xA002;
constexpr uint16_t kTagPixelYDimension = 0xA003;

// GPS sub-IFD tags (ascending order).
constexpr uint16_t kTagGpsVersionId = 0x0000;
constexpr uint16_t kTagGpsLatitudeRef = 0x0001;
constexpr uint16_t kTagGpsLatitude = 0x0002;
constexpr uint16_t kTagGpsLongitudeRef = 0x0003;
constexpr uint16_t kTagGpsLongitude = 0x0004;
constexpr uint16_t kTagGpsAltitudeRef = 0x0005;
constexpr uint16_t kTagGpsAltitude = 0x0006;

// GPS encoding scale factors (1e-4 arcsecond resolution = 2.7e-8 deg; millimeter altitude).
constexpr double kMinutesPerDeg = 60.0;
constexpr double kSecondsPerMin = 60.0;
constexpr uint32_t kGpsSecDenom = 10000;
constexpr uint32_t kGpsAltDenom = 1000;
constexpr uint32_t kMaxDegMinSec60 = 60;

// Safety string ceiling so combined IFD strings never overflow the 64 KB APP1 limit.
constexpr std::size_t kMaxAsciiFieldLen = 4096;

void writeU16Le(std::vector<uint8_t>& buf, std::size_t pos, uint16_t val) {
    buf[pos + 0] = static_cast<uint8_t>(val & 0xFFU);
    buf[pos + 1] = static_cast<uint8_t>((val >> 8) & 0xFFU);
}

void writeU32Le(std::vector<uint8_t>& buf, std::size_t pos, uint32_t val) {
    buf[pos + 0] = static_cast<uint8_t>(val & 0xFFU);
    buf[pos + 1] = static_cast<uint8_t>((val >> 8) & 0xFFU);
    buf[pos + 2] = static_cast<uint8_t>((val >> 16) & 0xFFU);
    buf[pos + 3] = static_cast<uint8_t>((val >> 24) & 0xFFU);
}

void appendU16Le(std::vector<uint8_t>& buf, uint16_t val) {
    buf.push_back(static_cast<uint8_t>(val & 0xFFU));
    buf.push_back(static_cast<uint8_t>((val >> 8) & 0xFFU));
}

void appendU32Le(std::vector<uint8_t>& buf, uint32_t val) {
    buf.push_back(static_cast<uint8_t>(val & 0xFFU));
    buf.push_back(static_cast<uint8_t>((val >> 8) & 0xFFU));
    buf.push_back(static_cast<uint8_t>((val >> 16) & 0xFFU));
    buf.push_back(static_cast<uint8_t>((val >> 24) & 0xFFU));
}

uint16_t readU16Le(const uint8_t* p) noexcept {
    return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

uint32_t readU32Le(const uint8_t* p) noexcept {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

struct TiffField {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    std::vector<uint8_t> data;
};

TiffField makeAsciiField(uint16_t tag, std::string value) {
    if (value.size() > kMaxAsciiFieldLen) {
        value.resize(kMaxAsciiFieldLen);
    }
    TiffField f;
    f.tag = tag;
    f.type = kTypeAscii;
    f.data.assign(value.begin(), value.end());
    f.data.push_back('\0');
    f.count = static_cast<uint32_t>(f.data.size());
    return f;
}

TiffField makeShortField(uint16_t tag, uint16_t value) {
    TiffField f;
    f.tag = tag;
    f.type = kTypeShort;
    f.count = 1;
    f.data.resize(2);
    writeU16Le(f.data, 0, value);
    return f;
}

TiffField makeLongField(uint16_t tag, uint32_t value) {
    TiffField f;
    f.tag = tag;
    f.type = kTypeLong;
    f.count = 1;
    f.data.resize(4);
    writeU32Le(f.data, 0, value);
    return f;
}

TiffField makeByteArrayField(uint16_t tag, std::vector<uint8_t> bytes) {
    TiffField f;
    f.tag = tag;
    f.type = kTypeByte;
    f.count = static_cast<uint32_t>(bytes.size());
    f.data = std::move(bytes);
    return f;
}

TiffField makeRationalField(uint16_t tag, const std::vector<std::pair<uint32_t, uint32_t>>& rationals) {
    TiffField f;
    f.tag = tag;
    f.type = kTypeRational;
    f.count = static_cast<uint32_t>(rationals.size());
    f.data.reserve(rationals.size() * 8);
    for (const auto& r : rationals) {
        appendU32Le(f.data, r.first);
        appendU32Le(f.data, r.second);
    }
    return f;
}

std::vector<std::pair<uint32_t, uint32_t>> degreesToDmsRationals(double absDeg) {
    double deg = std::floor(absDeg);
    double remMin = (absDeg - deg) * kMinutesPerDeg;
    double min = std::floor(remMin);
    double sec = (remMin - min) * kSecondsPerMin;

    auto secNum = static_cast<uint64_t>(std::llround(sec * static_cast<double>(kGpsSecDenom)));
    const uint64_t secWrap = static_cast<uint64_t>(kMaxDegMinSec60) * kGpsSecDenom;
    if (secNum >= secWrap) {
        secNum -= secWrap;
        min += 1.0;
    }
    if (min >= static_cast<double>(kMaxDegMinSec60)) {
        min -= static_cast<double>(kMaxDegMinSec60);
        deg += 1.0;
    }

    return {
        {static_cast<uint32_t>(deg), 1U},
        {static_cast<uint32_t>(min), 1U},
        {static_cast<uint32_t>(secNum), kGpsSecDenom},
    };
}

// Serializes an IFD at tiffBuf[ifdOffset..] and appends out-of-line payloads cleanly.
void writeIfdBlock(
    std::vector<uint8_t>& tiffBuf,
    std::size_t ifdOffset,
    std::vector<TiffField>& fields,
    uint32_t nextIfdOffset
) {
    std::sort(fields.begin(), fields.end(), [](const TiffField& a, const TiffField& b) {
        return a.tag < b.tag;
    });

    const std::size_t ifdSize = 2 + fields.size() * kIfdEntryBytes + 4;
    if (tiffBuf.size() < ifdOffset + ifdSize) {
        tiffBuf.resize(ifdOffset + ifdSize, 0);
    }

    writeU16Le(tiffBuf, ifdOffset, static_cast<uint16_t>(fields.size()));
    std::size_t cursor = ifdOffset + 2;

    for (const TiffField& f : fields) {
        writeU16Le(tiffBuf, cursor + 0, f.tag);
        writeU16Le(tiffBuf, cursor + 2, f.type);
        writeU32Le(tiffBuf, cursor + 4, f.count);

        if (f.data.size() <= 4) {
            std::array<uint8_t, 4> inlineBytes = {0, 0, 0, 0};
            std::memcpy(inlineBytes.data(), f.data.data(), f.data.size());
            std::memcpy(&tiffBuf[cursor + 8], inlineBytes.data(), 4);
        } else {
            if ((tiffBuf.size() % 2) != 0) {
                tiffBuf.push_back(0);
            }
            const uint32_t dataOffset = static_cast<uint32_t>(tiffBuf.size());
            tiffBuf.insert(tiffBuf.end(), f.data.begin(), f.data.end());
            writeU32Le(tiffBuf, cursor + 8, dataOffset);
        }
        cursor += kIfdEntryBytes;
    }
    writeU32Le(tiffBuf, cursor, nextIfdOffset);
}

std::string sanitizeAsciiDate(const std::string& raw) {
    if (raw.size() >= 19) {
        return raw.substr(0, 19);
    }
    return currentUtcExifDateTime();
}

uint32_t typeUnitBytes(uint16_t type) noexcept {
    switch (type) {
        case kTypeByte:
        case kTypeAscii: return 1;
        case kTypeShort: return 2;
        case kTypeLong: return 4;
        case kTypeRational: return 8;
        default: return 0;
    }
}

struct RawEntryView {
    uint16_t tag = 0;
    uint16_t type = 0;
    uint32_t count = 0;
    const uint8_t* dataPtr = nullptr;
    std::size_t byteLen = 0;
};

Result<std::vector<RawEntryView>> parseIfdEntries(
    const uint8_t* tiff,
    std::size_t tiffLen,
    uint32_t ifdOffset
) {
    if (ifdOffset < kTiffIfd0Offset || static_cast<std::size_t>(ifdOffset) + 2 > tiffLen) {
        return Result<std::vector<RawEntryView>>::failure(
            StitchErrorCode::IO_ERROR,
            "EXIF IFD offset out of bounds"
        );
    }
    const uint16_t count = readU16Le(tiff + ifdOffset);
    const std::size_t tableEnd =
        static_cast<std::size_t>(ifdOffset) + 2 + static_cast<std::size_t>(count) * kIfdEntryBytes + 4;
    if (tableEnd > tiffLen) {
        return Result<std::vector<RawEntryView>>::failure(
            StitchErrorCode::IO_ERROR,
            "EXIF IFD table truncated"
        );
    }

    std::vector<RawEntryView> out;
    out.reserve(count);
    for (uint16_t i = 0; i < count; ++i) {
        const uint8_t* entry = tiff + ifdOffset + 2 + static_cast<std::size_t>(i) * kIfdEntryBytes;
        const uint16_t tag = readU16Le(entry + 0);
        const uint16_t type = readU16Le(entry + 2);
        const uint32_t valCount = readU32Le(entry + 4);
        const uint32_t unit = typeUnitBytes(type);
        if (unit == 0) {
            continue;
        }
        const uint64_t totalBytes64 = static_cast<uint64_t>(valCount) * static_cast<uint64_t>(unit);
        if (totalBytes64 > tiffLen) {
            return Result<std::vector<RawEntryView>>::failure(
                StitchErrorCode::IO_ERROR,
                "EXIF tag payload size exceeds TIFF buffer"
            );
        }
        const std::size_t byteLen = static_cast<std::size_t>(totalBytes64);
        const uint8_t* ptr = nullptr;
        if (byteLen <= 4) {
            ptr = entry + 8;
        } else {
            const uint32_t relOff = readU32Le(entry + 8);
            if (static_cast<uint64_t>(relOff) + byteLen > tiffLen) {
                return Result<std::vector<RawEntryView>>::failure(
                    StitchErrorCode::IO_ERROR,
                    "EXIF tag offset out of bounds"
                );
            }
            ptr = tiff + relOff;
        }
        out.push_back(RawEntryView{tag, type, valCount, ptr, byteLen});
    }
    return Result<std::vector<RawEntryView>>::success(std::move(out));
}

std::string readAsciiEntry(const RawEntryView& e) {
    if (e.dataPtr == nullptr || e.byteLen == 0) {
        return {};
    }
    std::size_t len = 0;
    while (len < e.byteLen && e.dataPtr[len] != '\0') {
        ++len;
    }
    return std::string(reinterpret_cast<const char*>(e.dataPtr), len);
}

double readRationalAt(const RawEntryView& e, std::size_t index) noexcept {
    if (e.type != kTypeRational || index >= e.count || (index + 1) * 8 > e.byteLen) {
        return 0.0;
    }
    const uint32_t num = readU32Le(e.dataPtr + index * 8);
    const uint32_t den = readU32Le(e.dataPtr + index * 8 + 4);
    return (den != 0U) ? (static_cast<double>(num) / static_cast<double>(den)) : 0.0;
}

}  // namespace

std::string currentUtcExifDateTime() {
    const std::time_t now = std::time(nullptr);
    std::tm utcTm{};
    if (gmtime_r(&now, &utcTm) == nullptr) {
        return "2026:01:01 00:00:00";
    }
    char buf[32];
    if (std::strftime(buf, sizeof(buf), "%Y:%m:%d %H:%M:%S", &utcTm) == 0) {
        return "2026:01:01 00:00:00";
    }
    return std::string(buf);
}

ExifMetadata exifMetadataFromRequest(
    const StitchRequest& request,
    const std::optional<std::string>& fallbackMake,
    const std::optional<std::string>& fallbackModel
) {
    ExifMetadata meta;
    if (request.exif.make.has_value() && !request.exif.make->empty()) {
        meta.make = request.exif.make;
    } else if (fallbackMake.has_value() && !fallbackMake->empty()) {
        meta.make = fallbackMake;
    }
    if (request.exif.model.has_value() && !request.exif.model->empty()) {
        meta.model = request.exif.model;
    } else if (fallbackModel.has_value() && !fallbackModel->empty()) {
        meta.model = fallbackModel;
    }
    meta.software = request.software;
    meta.dateTimeOriginal = request.exif.dateTimeOriginal.value_or(std::string{});
    meta.pixelWidth = request.canvasWidth;
    meta.pixelHeight = request.canvasHeight;
    meta.gps = request.exif.gps;
    return meta;
}

Result<std::vector<uint8_t>> buildExifApp1Payload(const ExifMetadata& meta) {
    if (meta.pixelWidth <= 0 || meta.pixelHeight <= 0) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "EXIF pixel dimensions must be > 0"
        );
    }
    if (meta.software.empty()) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "EXIF software string must not be empty"
        );
    }
    if (meta.gps.has_value()) {
        if (!std::isfinite(meta.gps->lat) || meta.gps->lat < -90.0 || meta.gps->lat > 90.0 ||
            !std::isfinite(meta.gps->lon) || meta.gps->lon < -180.0 || meta.gps->lon > 180.0) {
            return Result<std::vector<uint8_t>>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "EXIF GPS latitude/longitude out of range"
            );
        }
        if (meta.gps->altM.has_value() && !std::isfinite(*meta.gps->altM)) {
            return Result<std::vector<uint8_t>>::failure(
                StitchErrorCode::INVALID_REQUEST,
                "EXIF GPS altitude must be finite"
            );
        }
    }

    const std::string dateTime = sanitizeAsciiDate(meta.dateTimeOriginal);

    // Build TIFF payload starting at offset 0 (prefixed by "Exif\0\0" afterward).
    std::vector<uint8_t> tiff;
    tiff.reserve(1024);
    tiff.push_back(kTiffByteOrderI);
    tiff.push_back(kTiffByteOrderI);
    appendU16Le(tiff, kTiffMagic);
    appendU32Le(tiff, kTiffIfd0Offset);

    // Prepare IFD0 entries (with placeholder pointer offsets updated once sub-IFDs are laid out).
    std::vector<TiffField> ifd0;
    if (meta.make.has_value() && !meta.make->empty()) {
        ifd0.push_back(makeAsciiField(kTagMake, *meta.make));
    }
    if (meta.model.has_value() && !meta.model->empty()) {
        ifd0.push_back(makeAsciiField(kTagModel, *meta.model));
    }
    ifd0.push_back(makeShortField(kTagOrientation, kExifOrientationNormal));
    ifd0.push_back(makeRationalField(kTagXResolution, {{kDefaultExifResolutionDpi, 1U}}));
    ifd0.push_back(makeRationalField(kTagYResolution, {{kDefaultExifResolutionDpi, 1U}}));
    ifd0.push_back(makeShortField(kTagResolutionUnit, kExifResolutionUnitInches));
    ifd0.push_back(makeAsciiField(kTagSoftware, meta.software));
    ifd0.push_back(makeAsciiField(kTagDateTime, dateTime));
    ifd0.push_back(makeLongField(kTagExifIfdPointer, 0U));
    if (meta.gps.has_value()) {
        ifd0.push_back(makeLongField(kTagGpsIfdPointer, 0U));
    }

    writeIfdBlock(tiff, kTiffIfd0Offset, ifd0, 0U);

    // Build Exif sub-IFD immediately after IFD0 + its out-of-line data.
    if ((tiff.size() % 2) != 0) {
        tiff.push_back(0);
    }
    const uint32_t exifIfdOffset = static_cast<uint32_t>(tiff.size());
    std::vector<TiffField> exifIfd;
    exifIfd.push_back(makeAsciiField(kTagDateTimeOriginal, dateTime));
    exifIfd.push_back(makeShortField(kTagColorSpace, kExifColorSpaceSrgb));
    exifIfd.push_back(makeLongField(kTagPixelXDimension, static_cast<uint32_t>(meta.pixelWidth)));
    exifIfd.push_back(makeLongField(kTagPixelYDimension, static_cast<uint32_t>(meta.pixelHeight)));
    writeIfdBlock(tiff, exifIfdOffset, exifIfd, 0U);

    // Optional GPS sub-IFD ONLY when meta.gps is present.
    uint32_t gpsIfdOffset = 0U;
    if (meta.gps.has_value()) {
        if ((tiff.size() % 2) != 0) {
            tiff.push_back(0);
        }
        gpsIfdOffset = static_cast<uint32_t>(tiff.size());
        const StitchGps& gps = *meta.gps;
        std::vector<TiffField> gpsIfd;
        gpsIfd.push_back(makeByteArrayField(kTagGpsVersionId, {2, 3, 0, 0}));
        gpsIfd.push_back(makeAsciiField(kTagGpsLatitudeRef, gps.lat >= 0.0 ? "N" : "S"));
        gpsIfd.push_back(makeRationalField(kTagGpsLatitude, degreesToDmsRationals(std::abs(gps.lat))));
        gpsIfd.push_back(makeAsciiField(kTagGpsLongitudeRef, gps.lon >= 0.0 ? "E" : "W"));
        gpsIfd.push_back(makeRationalField(kTagGpsLongitude, degreesToDmsRationals(std::abs(gps.lon))));
        if (gps.altM.has_value()) {
            const uint8_t altRef = (*gps.altM >= 0.0) ? 0U : 1U;
            gpsIfd.push_back(makeByteArrayField(kTagGpsAltitudeRef, {altRef}));
            const auto altNum = static_cast<uint64_t>(
                std::llround(std::abs(*gps.altM) * static_cast<double>(kGpsAltDenom)));
            const uint32_t clampedAlt = static_cast<uint32_t>(
                std::min<uint64_t>(altNum, std::numeric_limits<uint32_t>::max()));
            gpsIfd.push_back(makeRationalField(kTagGpsAltitude, {{clampedAlt, kGpsAltDenom}}));
        }
        writeIfdBlock(tiff, gpsIfdOffset, gpsIfd, 0U);
    }

    // Patch ExifIFDPointer and GPSInfoIFDPointer values inside IFD0.
    const uint16_t ifd0Count = readU16Le(&tiff[kTiffIfd0Offset]);
    for (uint16_t i = 0; i < ifd0Count; ++i) {
        const std::size_t entryPos = kTiffIfd0Offset + 2 + static_cast<std::size_t>(i) * kIfdEntryBytes;
        const uint16_t tag = readU16Le(&tiff[entryPos]);
        if (tag == kTagExifIfdPointer) {
            writeU32Le(tiff, entryPos + 8, exifIfdOffset);
        } else if (tag == kTagGpsIfdPointer) {
            writeU32Le(tiff, entryPos + 8, gpsIfdOffset);
        }
    }

    if (kExifHeaderBytes + tiff.size() > kMaxApp1PayloadBytes) {
        return Result<std::vector<uint8_t>>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "EXIF APP1 payload exceeds 65533-byte limit"
        );
    }

    std::vector<uint8_t> payload;
    payload.reserve(kExifHeaderBytes + tiff.size());
    payload.push_back('E');
    payload.push_back('x');
    payload.push_back('i');
    payload.push_back('f');
    payload.push_back('\0');
    payload.push_back('\0');
    payload.insert(payload.end(), tiff.begin(), tiff.end());
    return Result<std::vector<uint8_t>>::success(std::move(payload));
}

Result<ParsedExifSummary> parseExifApp1Payload(const uint8_t* data, std::size_t size) {
    if (data == nullptr || size < kExifHeaderBytes + 8) {
        return Result<ParsedExifSummary>::failure(
            StitchErrorCode::IO_ERROR,
            "EXIF APP1 payload too small"
        );
    }
    if (std::memcmp(data, "Exif\0\0", kExifHeaderBytes) != 0) {
        return Result<ParsedExifSummary>::failure(
            StitchErrorCode::IO_ERROR,
            "Missing Exif\\0\\0 APP1 header"
        );
    }
    const uint8_t* tiff = data + kExifHeaderBytes;
    const std::size_t tiffLen = size - kExifHeaderBytes;

    if (tiff[0] != 'I' || tiff[1] != 'I' || readU16Le(tiff + 2) != kTiffMagic) {
        return Result<ParsedExifSummary>::failure(
            StitchErrorCode::IO_ERROR,
            "EXIF TIFF header is not valid little-endian TIFF"
        );
    }
    const uint32_t ifd0Off = readU32Le(tiff + 4);
    const auto ifd0Res = parseIfdEntries(tiff, tiffLen, ifd0Off);
    if (!ifd0Res.ok) {
        return Result<ParsedExifSummary>::failure(ifd0Res.errorCode, ifd0Res.errorMessage);
    }

    ParsedExifSummary sum;
    sum.valid = true;
    sum.littleEndian = true;

    uint32_t exifIfdOff = 0;
    uint32_t gpsIfdOff = 0;
    for (const auto& e : ifd0Res.value) {
        switch (e.tag) {
            case kTagMake: sum.make = readAsciiEntry(e); break;
            case kTagModel: sum.model = readAsciiEntry(e); break;
            case kTagSoftware: sum.software = readAsciiEntry(e); break;
            case kTagDateTime: sum.dateTime = readAsciiEntry(e); break;
            case kTagOrientation:
                if (e.byteLen >= 2) sum.orientation = readU16Le(e.dataPtr);
                break;
            case kTagXResolution: sum.xResolution = readRationalAt(e, 0); break;
            case kTagYResolution: sum.yResolution = readRationalAt(e, 0); break;
            case kTagResolutionUnit:
                if (e.byteLen >= 2) sum.resolutionUnit = readU16Le(e.dataPtr);
                break;
            case kTagExifIfdPointer:
                if (e.byteLen >= 4) exifIfdOff = readU32Le(e.dataPtr);
                break;
            case kTagGpsIfdPointer:
                if (e.byteLen >= 4) gpsIfdOff = readU32Le(e.dataPtr);
                break;
            default: break;
        }
    }

    if (exifIfdOff != 0) {
        const auto exifRes = parseIfdEntries(tiff, tiffLen, exifIfdOff);
        if (!exifRes.ok) {
            return Result<ParsedExifSummary>::failure(exifRes.errorCode, exifRes.errorMessage);
        }
        sum.hasExifIfd = true;
        for (const auto& e : exifRes.value) {
            switch (e.tag) {
                case kTagDateTimeOriginal: sum.dateTimeOriginal = readAsciiEntry(e); break;
                case kTagColorSpace:
                    if (e.byteLen >= 2) sum.colorSpace = readU16Le(e.dataPtr);
                    break;
                case kTagPixelXDimension:
                    if (e.byteLen >= 4) sum.pixelXDimension = readU32Le(e.dataPtr);
                    break;
                case kTagPixelYDimension:
                    if (e.byteLen >= 4) sum.pixelYDimension = readU32Le(e.dataPtr);
                    break;
                default: break;
            }
        }
    }

    if (gpsIfdOff != 0) {
        const auto gpsRes = parseIfdEntries(tiff, tiffLen, gpsIfdOff);
        if (!gpsRes.ok) {
            return Result<ParsedExifSummary>::failure(gpsRes.errorCode, gpsRes.errorMessage);
        }
        sum.hasGpsIfd = true;
        std::string latRef;
        std::string lonRef;
        std::optional<double> latAbs;
        std::optional<double> lonAbs;
        uint8_t altRef = 0;
        std::optional<double> altAbs;

        for (const auto& e : gpsRes.value) {
            switch (e.tag) {
                case kTagGpsLatitudeRef: latRef = readAsciiEntry(e); break;
                case kTagGpsLatitude:
                    if (e.count >= 3) {
                        latAbs = readRationalAt(e, 0) +
                                 readRationalAt(e, 1) / kMinutesPerDeg +
                                 readRationalAt(e, 2) / (kMinutesPerDeg * kSecondsPerMin);
                    }
                    break;
                case kTagGpsLongitudeRef: lonRef = readAsciiEntry(e); break;
                case kTagGpsLongitude:
                    if (e.count >= 3) {
                        lonAbs = readRationalAt(e, 0) +
                                 readRationalAt(e, 1) / kMinutesPerDeg +
                                 readRationalAt(e, 2) / (kMinutesPerDeg * kSecondsPerMin);
                    }
                    break;
                case kTagGpsAltitudeRef:
                    if (e.byteLen >= 1) altRef = e.dataPtr[0];
                    break;
                case kTagGpsAltitude:
                    if (e.count >= 1) altAbs = readRationalAt(e, 0);
                    break;
                default: break;
            }
        }
        if (latAbs.has_value()) {
            sum.gpsLatDeg = (latRef == "S") ? -(*latAbs) : *latAbs;
        }
        if (lonAbs.has_value()) {
            sum.gpsLonDeg = (lonRef == "W") ? -(*lonAbs) : *lonAbs;
        }
        if (altAbs.has_value()) {
            sum.gpsAltM = (altRef != 0) ? -(*altAbs) : *altAbs;
        }
    }

    return Result<ParsedExifSummary>::success(std::move(sum));
}

}  // namespace spherecam
