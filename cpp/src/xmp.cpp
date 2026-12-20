#include "spherecam/xmp.hpp"

#include <cmath>
#include <cstdio>
#include <cstring>
#include <iomanip>
#include <sstream>
#include <string>

namespace spherecam {
namespace {

// Full circle degrees used to wrap PoseHeadingDegrees into [0, 360).
constexpr double kFullCircleDeg = 360.0;

// Standard XMP packet padding (~2 KB = 20 lines of 100 ASCII spaces) per Adobe XMP Part 3 spec.
constexpr int32_t kPaddingLines = 20;
constexpr int32_t kPaddingCols = 100;

// JPEG marker constants used when scanning APP1 segments in the first 64 KB.
constexpr uint8_t kJpegPrefix = 0xFF;
constexpr uint8_t kJpegSoi = 0xD8;
constexpr uint8_t kJpegEoi = 0xD9;
constexpr uint8_t kJpegSos = 0xDA;
constexpr uint8_t kJpegApp1 = 0xE1;
constexpr uint8_t kJpegRst0 = 0xD0;
constexpr uint8_t kJpegRst7 = 0xD7;
constexpr uint8_t kJpegTem = 0x01;

std::string escapeXml(const std::string& raw) {
    std::string out;
    out.reserve(raw.size() + 16);
    for (char ch : raw) {
        switch (ch) {
            case '&': out.append("&amp;"); break;
            case '<': out.append("&lt;"); break;
            case '>': out.append("&gt;"); break;
            case '"': out.append("&quot;"); break;
            case '\'': out.append("&apos;"); break;
            default: out.push_back(ch); break;
        }
    }
    return out;
}

std::string unescapeXml(const std::string& raw) {
    std::string out;
    out.reserve(raw.size());
    for (std::size_t i = 0; i < raw.size(); ++i) {
        if (raw[i] == '&') {
            if (raw.compare(i, 5, "&amp;") == 0) {
                out.push_back('&');
                i += 4;
                continue;
            }
            if (raw.compare(i, 4, "&lt;") == 0) {
                out.push_back('<');
                i += 3;
                continue;
            }
            if (raw.compare(i, 4, "&gt;") == 0) {
                out.push_back('>');
                i += 3;
                continue;
            }
            if (raw.compare(i, 6, "&quot;") == 0) {
                out.push_back('"');
                i += 5;
                continue;
            }
            if (raw.compare(i, 6, "&apos;") == 0) {
                out.push_back('\'');
                i += 5;
                continue;
            }
        }
        out.push_back(raw[i]);
    }
    return out;
}

std::string formatWrappedDegrees2(double deg) {
    double wrapped = std::fmod(deg, kFullCircleDeg);
    if (wrapped < 0.0) {
        wrapped += kFullCircleDeg;
    }
    if (wrapped >= kFullCircleDeg - 0.005) {
        wrapped = 0.0;
    }
    std::ostringstream oss;
    oss << std::fixed << std::setprecision(2) << wrapped;
    return oss.str();
}

std::string buildPaddingBlock() {
    std::string pad;
    pad.reserve(static_cast<std::size_t>(kPaddingLines) * static_cast<std::size_t>(kPaddingCols + 1));
    for (int32_t line = 0; line < kPaddingLines; ++line) {
        pad.append(static_cast<std::size_t>(kPaddingCols), ' ');
        pad.push_back('\n');
    }
    return pad;
}

std::string assemblePacket(
    const GpanoXmpParams& params,
    const std::string& softwareField,
    const std::string& padding
) {
    std::ostringstream oss;
    // UTF-8 BOM U+FEFF inside xpacket begin per Adobe XMP specification.
    oss << "<?xpacket begin=\"\xEF\xBB\xBF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n"
        << "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n"
        << "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
        << "    <rdf:Description rdf:about=\"\"\n"
        << "        xmlns:GPano=\"http://ns.google.com/photos/1.0/panorama/\">\n"
        << "      <GPano:ProjectionType>equirectangular</GPano:ProjectionType>\n"
        << "      <GPano:UsePanoramaViewer>True</GPano:UsePanoramaViewer>\n"
        << "      <GPano:FullPanoWidthPixels>" << params.canvasWidth << "</GPano:FullPanoWidthPixels>\n"
        << "      <GPano:FullPanoHeightPixels>" << params.canvasHeight << "</GPano:FullPanoHeightPixels>\n"
        << "      <GPano:CroppedAreaImageWidthPixels>" << params.canvasWidth
        << "</GPano:CroppedAreaImageWidthPixels>\n"
        << "      <GPano:CroppedAreaImageHeightPixels>" << params.canvasHeight
        << "</GPano:CroppedAreaImageHeightPixels>\n"
        << "      <GPano:CroppedAreaLeftPixels>0</GPano:CroppedAreaLeftPixels>\n"
        << "      <GPano:CroppedAreaTopPixels>0</GPano:CroppedAreaTopPixels>\n"
        << "      <GPano:InitialViewHeadingDegrees>0</GPano:InitialViewHeadingDegrees>\n"
        << "      <GPano:InitialViewPitchDegrees>0</GPano:InitialViewPitchDegrees>\n";
    if (!softwareField.empty()) {
        oss << "      <GPano:StitchingSoftware>" << escapeXml(softwareField)
            << "</GPano:StitchingSoftware>\n";
    }
    if (params.sourcePhotosCount > 0) {
        oss << "      <GPano:SourcePhotosCount>" << params.sourcePhotosCount
            << "</GPano:SourcePhotosCount>\n";
    }
    if (params.poseHeadingDeg.has_value()) {
        oss << "      <GPano:PoseHeadingDegrees>"
            << formatWrappedDegrees2(*params.poseHeadingDeg)
            << "</GPano:PoseHeadingDegrees>\n";
    }
    oss << "    </rdf:Description>\n"
        << "  </rdf:RDF>\n"
        << "</x:xmpmeta>\n"
        << padding
        << "<?xpacket end=\"w\"?>";
    return oss.str();
}

std::optional<std::string> extractTagValue(const std::string& xml, const std::string& tagName) {
    const std::string openTag = "<" + tagName + ">";
    const std::string closeTag = "</" + tagName + ">";
    const std::size_t start = xml.find(openTag);
    if (start == std::string::npos) {
        return std::nullopt;
    }
    const std::size_t valStart = start + openTag.size();
    const std::size_t end = xml.find(closeTag, valStart);
    if (end == std::string::npos) {
        return std::nullopt;
    }
    return unescapeXml(xml.substr(valStart, end - valStart));
}

bool parseIntField(const std::string& s, int32_t& out) noexcept {
    if (s.empty()) return false;
    try {
        std::size_t idx = 0;
        const int v = std::stoi(s, &idx);
        if (idx != s.size()) return false;
        out = v;
        return true;
    } catch (...) {
        return false;
    }
}

bool parseDoubleField(const std::string& s, double& out) noexcept {
    if (s.empty()) return false;
    try {
        std::size_t idx = 0;
        const double v = std::stod(s, &idx);
        if (idx != s.size() || !std::isfinite(v)) return false;
        out = v;
        return true;
    } catch (...) {
        return false;
    }
}

}  // namespace

Result<std::string> buildGpanoXmpPacket(const GpanoXmpParams& params) {
    if (params.canvasWidth <= 0 || params.canvasHeight <= 0 ||
        (params.canvasWidth % 2) != 0 || params.canvasHeight != params.canvasWidth / 2) {
        return Result<std::string>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "GPano XMP requires positive 2:1 canvas dimensions"
        );
    }
    if (params.poseHeadingDeg.has_value() && !std::isfinite(*params.poseHeadingDeg)) {
        return Result<std::string>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "GPano poseHeadingDeg must be finite"
        );
    }

    const std::string pad = buildPaddingBlock();
    std::string packet = assemblePacket(params, params.software, pad);
    if (kXmpApp1HeaderBytes + packet.size() <= kMaxXmpApp1PayloadBytes) {
        return Result<std::string>::success(std::move(packet));
    }

    // Trim padding first if software string pushes packet over the APP1 limit.
    packet = assemblePacket(params, params.software, "");
    if (kXmpApp1HeaderBytes + packet.size() <= kMaxXmpApp1PayloadBytes) {
        return Result<std::string>::success(std::move(packet));
    }

    // Truncate long StitchingSoftware safely so packet never exceeds kMaxXmpApp1PayloadBytes.
    packet = assemblePacket(params, "", "");
    if (kXmpApp1HeaderBytes + packet.size() > kMaxXmpApp1PayloadBytes) {
        return Result<std::string>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "GPano XMP packet exceeds 65502-byte limit"
        );
    }
    return Result<std::string>::success(std::move(packet));
}

Result<std::vector<uint8_t>> buildGpanoXmpApp1Payload(const GpanoXmpParams& params) {
    const auto xmlRes = buildGpanoXmpPacket(params);
    if (!xmlRes.ok) {
        return Result<std::vector<uint8_t>>::failure(xmlRes.errorCode, xmlRes.errorMessage);
    }
    std::vector<uint8_t> payload;
    payload.reserve(kXmpApp1HeaderBytes + xmlRes.value.size());
    payload.insert(payload.end(), kXmpApp1Header, kXmpApp1Header + kXmpApp1HeaderBytes);
    payload.insert(payload.end(), xmlRes.value.begin(), xmlRes.value.end());
    return Result<std::vector<uint8_t>>::success(std::move(payload));
}

Result<ParsedGpanoXmp> parseGpanoXmpXml(const std::string& xml) {
    if (xml.find("http://ns.google.com/photos/1.0/panorama/") == std::string::npos) {
        return Result<ParsedGpanoXmp>::failure(
            StitchErrorCode::IO_ERROR,
            "XMP missing GPano namespace URI"
        );
    }

    ParsedGpanoXmp out;
    if (const auto v = extractTagValue(xml, "GPano:ProjectionType")) out.projectionType = *v;
    if (const auto v = extractTagValue(xml, "GPano:UsePanoramaViewer")) out.usePanoramaViewer = *v;
    if (const auto v = extractTagValue(xml, "GPano:FullPanoWidthPixels")) {
        parseIntField(*v, out.fullPanoWidth);
    }
    if (const auto v = extractTagValue(xml, "GPano:FullPanoHeightPixels")) {
        parseIntField(*v, out.fullPanoHeight);
    }
    if (const auto v = extractTagValue(xml, "GPano:CroppedAreaImageWidthPixels")) {
        parseIntField(*v, out.croppedAreaWidth);
    }
    if (const auto v = extractTagValue(xml, "GPano:CroppedAreaImageHeightPixels")) {
        parseIntField(*v, out.croppedAreaHeight);
    }
    if (const auto v = extractTagValue(xml, "GPano:CroppedAreaLeftPixels")) {
        parseIntField(*v, out.croppedLeft);
    }
    if (const auto v = extractTagValue(xml, "GPano:CroppedAreaTopPixels")) {
        parseIntField(*v, out.croppedTop);
    }
    if (const auto v = extractTagValue(xml, "GPano:InitialViewHeadingDegrees")) {
        parseDoubleField(*v, out.initialViewHeadingDeg);
    }
    if (const auto v = extractTagValue(xml, "GPano:InitialViewPitchDegrees")) {
        parseDoubleField(*v, out.initialViewPitchDeg);
    }
    if (const auto v = extractTagValue(xml, "GPano:StitchingSoftware")) {
        out.stitchingSoftware = *v;
    }
    if (const auto v = extractTagValue(xml, "GPano:SourcePhotosCount")) {
        parseIntField(*v, out.sourcePhotosCount);
    }
    if (const auto v = extractTagValue(xml, "GPano:PoseHeadingDegrees")) {
        double h = 0.0;
        if (parseDoubleField(*v, h)) {
            out.poseHeadingDeg = h;
        }
    }

    if (out.projectionType != "equirectangular" ||
        out.fullPanoWidth <= 0 || out.fullPanoHeight <= 0) {
        return Result<ParsedGpanoXmp>::failure(
            StitchErrorCode::IO_ERROR,
            "Invalid or incomplete GPano XMP metadata"
        );
    }
    return Result<ParsedGpanoXmp>::success(std::move(out));
}

Result<ParsedGpanoXmp> findGpanoXmpInJpegBytes(const uint8_t* jpegBytes, std::size_t size) {
    if (jpegBytes == nullptr || size < 4 || jpegBytes[0] != kJpegPrefix || jpegBytes[1] != kJpegSoi) {
        return Result<ParsedGpanoXmp>::failure(
            StitchErrorCode::IO_ERROR,
            "Invalid JPEG SOI header when scanning for XMP"
        );
    }

    std::size_t pos = 2;
    while (pos < size) {
        if (jpegBytes[pos] != kJpegPrefix) {
            ++pos;
            continue;
        }
        while (pos < size && jpegBytes[pos] == kJpegPrefix) {
            ++pos;
        }
        if (pos >= size) {
            break;
        }
        const uint8_t marker = jpegBytes[pos++];
        if (marker == kJpegSos || marker == kJpegEoi) {
            break;
        }
        if (marker == 0x00 || marker == kJpegTem || (marker >= kJpegRst0 && marker <= kJpegRst7)) {
            continue;
        }
        if (pos + 2 > size) {
            break;
        }
        const std::size_t segLen =
            (static_cast<std::size_t>(jpegBytes[pos]) << 8) | static_cast<std::size_t>(jpegBytes[pos + 1]);
        pos += 2;
        if (segLen < 2) {
            break;
        }
        const std::size_t payloadLen = segLen - 2;
        if (pos + payloadLen > size) {
            break;
        }
        if (marker == kJpegApp1 && payloadLen > kXmpApp1HeaderBytes &&
            std::memcmp(jpegBytes + pos, kXmpApp1Header, kXmpApp1HeaderBytes) == 0) {
            const std::string xml(
                reinterpret_cast<const char*>(jpegBytes + pos + kXmpApp1HeaderBytes),
                payloadLen - kXmpApp1HeaderBytes
            );
            const auto parsed = parseGpanoXmpXml(xml);
            if (parsed.ok) {
                return parsed;
            }
        }
        pos += payloadLen;
    }
    return Result<ParsedGpanoXmp>::failure(
        StitchErrorCode::IO_ERROR,
        "No valid GPano XMP APP1 segment found in JPEG header"
    );
}

}  // namespace spherecam
