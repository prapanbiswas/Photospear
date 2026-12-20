#include "spherecam/warp.hpp"

#include <algorithm>
#include <cmath>
#include <vector>

namespace spherecam {
namespace {

// Minimum camera forward ray component c.z before a ray is treated as behind the camera plane.
constexpr double kMinForwardZ = 1e-6;
// Tolerance outside nominal image bounds when testing exact world pole ray containment.
constexpr double kPoleBoundsMarginPx = 1.0;
// Accumulated azimuth loop fraction above which a closed border perimeter encloses a sphere pole.
constexpr double kPoleWindingFraction = 0.5;
// Minimum image edge length (pixels) required to apply the 2-px border inset cleanly.
constexpr int32_t kMinInsetSizePx = 6;

struct PreparedCamera {
    cv::Matx33d R = cv::Matx33d::eye();
    cv::Matx33d Rt = cv::Matx33d::eye();
    double fx = 0.0;
    double fy = 0.0;
    double ppx = 0.0;
    double ppy = 0.0;
};

Result<PreparedCamera> prepareCamera(
    const cv::detail::CameraParams& camera,
    const cv::Size& imageSize,
    int32_t canvasW
) {
    if (canvasW < 8 || (canvasW % 2) != 0) {
        return Result<PreparedCamera>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "canvasW must be an even integer >= 8"
        );
    }
    if (imageSize.width <= 0 || imageSize.height <= 0) {
        return Result<PreparedCamera>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "imageSize dimensions must be > 0"
        );
    }
    if (!std::isfinite(camera.focal) || camera.focal <= 0.0 ||
        !std::isfinite(camera.aspect) || camera.aspect <= 0.0 ||
        camera.R.rows != 3 || camera.R.cols != 3) {
        return Result<PreparedCamera>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid CameraParams for warp"
        );
    }

    cv::Mat r64;
    camera.R.convertTo(r64, CV_64F);
    PreparedCamera out;
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            const double val = r64.at<double>(r, c);
            if (!std::isfinite(val)) {
                return Result<PreparedCamera>::failure(
                    StitchErrorCode::INVALID_REQUEST,
                    "Non-finite entry in CameraParams.R"
                );
            }
            out.R(r, c) = val;
        }
    }
    out.Rt = out.R.t();
    out.fx = camera.focal;
    out.fy = camera.focal * camera.aspect;
    out.ppx = camera.ppx;
    out.ppy = camera.ppy;
    return Result<PreparedCamera>::success(out);
}

bool directionInsideImage(
    const PreparedCamera& cam,
    const cv::Vec3d& dirCv,
    const cv::Size& imageSize
) noexcept {
    const cv::Vec3d c = cam.Rt * dirCv;
    if (c[2] <= kMinForwardZ) {
        return false;
    }
    const double u = cam.fx * (c[0] / c[2]) + cam.ppx;
    const double v = cam.fy * (c[1] / c[2]) + cam.ppy;
    return u >= -kPoleBoundsMarginPx &&
           u <= static_cast<double>(imageSize.width - 1) + kPoleBoundsMarginPx &&
           v >= -kPoleBoundsMarginPx &&
           v <= static_cast<double>(imageSize.height - 1) + kPoleBoundsMarginPx;
}

cv::Point2d projectCameraPixelToCanvas(
    const PreparedCamera& cam,
    double u,
    double v,
    int32_t canvasW
) noexcept {
    const cv::Vec3d rayCam((u - cam.ppx) / cam.fx, (v - cam.ppy) / cam.fy, 1.0);
    const cv::Vec3d rayWorld = cam.R * rayCam;
    return dirToCanvas(rayWorld, canvasW);
}

struct RowBlockSetup {
    double s = 1.0;
    double halfW = 0.0;
    double minU = 0.0;
    double maxU = 0.0;
    double minV = 0.0;
    double maxV = 0.0;
    double srcOffsetX = 0.0;
    double srcOffsetY = 0.0;
    double maxLocalU = 0.0;
    double maxLocalV = 0.0;
    std::vector<double> sinTheta;
    std::vector<double> cosTheta;
};

RowBlockSetup buildRowBlockSetup(
    int32_t targetX,
    int32_t targetW,
    const cv::Size& fullImageSize,
    const cv::Size& srcBufSize,
    const cv::Point& srcOffset,
    int32_t canvasW
) {
    RowBlockSetup setup;
    setup.s = canvasScale(canvasW);
    setup.halfW = 0.5 * static_cast<double>(canvasW);

    const double insetU = (fullImageSize.width >= kMinInsetSizePx) ? kWarpBorderInsetPx : 0.0;
    const double insetV = (fullImageSize.height >= kMinInsetSizePx) ? kWarpBorderInsetPx : 0.0;
    setup.minU = insetU;
    setup.maxU = static_cast<double>(fullImageSize.width - 1) - insetU;
    setup.minV = insetV;
    setup.maxV = static_cast<double>(fullImageSize.height - 1) - insetV;
    setup.srcOffsetX = static_cast<double>(srcOffset.x);
    setup.srcOffsetY = static_cast<double>(srcOffset.y);
    setup.maxLocalU = static_cast<double>(std::max(0, srcBufSize.width - 1));
    setup.maxLocalV = static_cast<double>(std::max(0, srcBufSize.height - 1));

    setup.sinTheta.resize(static_cast<std::size_t>(targetW));
    setup.cosTheta.resize(static_cast<std::size_t>(targetW));
    for (int32_t dx = 0; dx < targetW; ++dx) {
        // Modulo-wrapping columns before computing trig guarantees identical pixels under Wc shifts.
        const int32_t colMod = wrapColumn(targetX + dx, canvasW);
        const double theta = (static_cast<double>(colMod) - setup.halfW) / setup.s;
        setup.sinTheta[static_cast<std::size_t>(dx)] = std::sin(theta);
        setup.cosTheta[static_cast<std::size_t>(dx)] = std::cos(theta);
    }
    return setup;
}

void computeInverseMapsForBlock(
    const PreparedCamera& cam,
    const RowBlockSetup& setup,
    int32_t yStartCanvas,
    int32_t blockH,
    int32_t roiW,
    cv::Mat* outMapX,
    cv::Mat* outMapY,
    cv::Mat& outMaskBlock
) {
    const double rt00 = cam.Rt(0, 0), rt01 = cam.Rt(0, 1), rt02 = cam.Rt(0, 2);
    const double rt10 = cam.Rt(1, 0), rt11 = cam.Rt(1, 1), rt12 = cam.Rt(1, 2);
    const double rt20 = cam.Rt(2, 0), rt21 = cam.Rt(2, 1), rt22 = cam.Rt(2, 2);

    for (int32_t r = 0; r < blockH; ++r) {
        const double py = static_cast<double>(yStartCanvas + r);
        const double phi = py / setup.s;
        const double yDir = -std::cos(phi);
        const double rSin = std::sin(phi);

        const double baseX = rt01 * yDir;
        const double baseY = rt11 * yDir;
        const double baseZ = rt21 * yDir;

        float* mxPtr = outMapX ? outMapX->ptr<float>(r) : nullptr;
        float* myPtr = outMapY ? outMapY->ptr<float>(r) : nullptr;
        uint8_t* maskPtr = outMaskBlock.ptr<uint8_t>(r);

        for (int32_t dx = 0; dx < roiW; ++dx) {
            const double wx = rSin * setup.sinTheta[static_cast<std::size_t>(dx)];
            const double wz = rSin * setup.cosTheta[static_cast<std::size_t>(dx)];
            const double cz = rt20 * wx + baseZ + rt22 * wz;
            if (cz <= kMinForwardZ) {
                maskPtr[dx] = 0;
                if (mxPtr) mxPtr[dx] = -1.0f;
                if (myPtr) myPtr[dx] = -1.0f;
                continue;
            }
            const double invZ = 1.0 / cz;
            const double u = cam.fx * (rt00 * wx + baseX + rt02 * wz) * invZ + cam.ppx;
            const double v = cam.fy * (rt10 * wx + baseY + rt12 * wz) * invZ + cam.ppy;
            const double lu = u - setup.srcOffsetX;
            const double lv = v - setup.srcOffsetY;

            const bool inside =
                u >= setup.minU && u <= setup.maxU && v >= setup.minV && v <= setup.maxV &&
                lu >= 0.0 && lu <= setup.maxLocalU && lv >= 0.0 && lv <= setup.maxLocalV;
            if (inside) {
                maskPtr[dx] = 255;
                if (mxPtr) mxPtr[dx] = static_cast<float>(lu);
                if (myPtr) myPtr[dx] = static_cast<float>(lv);
            } else {
                maskPtr[dx] = 0;
                if (mxPtr) mxPtr[dx] = -1.0f;
                if (myPtr) myPtr[dx] = -1.0f;
            }
        }
    }
}

}  // namespace

Result<FrameFootprint> computeFootprint(
    const cv::detail::CameraParams& camera,
    const cv::Size& imageSize,
    int32_t canvasW
) {
    const auto camRes = prepareCamera(camera, imageSize, canvasW);
    if (!camRes.ok) {
        return Result<FrameFootprint>::failure(camRes.errorCode, camRes.errorMessage);
    }
    const PreparedCamera& cam = camRes.value;
    const int32_t canvasH = canvasHeight(canvasW);

    // Analytic pole test: zenith = (0, -1, 0) in CV world, nadir = (0, +1, 0).
    const bool containsZenith = directionInsideImage(cam, cv::Vec3d(0.0, -1.0, 0.0), imageSize);
    const bool containsNadir = directionInsideImage(cam, cv::Vec3d(0.0, 1.0, 0.0), imageSize);

    // Sample closed border perimeter densely (>= 200 samples per edge).
    const int32_t nEdge = kFootprintBorderSamples;
    const double maxU = static_cast<double>(std::max(0, imageSize.width - 1));
    const double maxV = static_cast<double>(std::max(0, imageSize.height - 1));

    std::vector<cv::Point2d> borderCanvas;
    borderCanvas.reserve(static_cast<std::size_t>(nEdge) * 4);
    for (int32_t i = 0; i < nEdge; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(nEdge);
        borderCanvas.push_back(projectCameraPixelToCanvas(cam, t * maxU, 0.0, canvasW));
    }
    for (int32_t i = 0; i < nEdge; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(nEdge);
        borderCanvas.push_back(projectCameraPixelToCanvas(cam, maxU, t * maxV, canvasW));
    }
    for (int32_t i = 0; i < nEdge; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(nEdge);
        borderCanvas.push_back(projectCameraPixelToCanvas(cam, (1.0 - t) * maxU, maxV, canvasW));
    }
    for (int32_t i = 0; i < nEdge; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(nEdge);
        borderCanvas.push_back(projectCameraPixelToCanvas(cam, 0.0, (1.0 - t) * maxV, canvasW));
    }

    const cv::Point2d centerCanvas = projectCameraPixelToCanvas(cam, cam.ppx, cam.ppy, canvasW);

    double unwrappedX = centerCanvas.x + wrapDeltaPx(borderCanvas[0].x, centerCanvas.x, canvasW);
    double minX = unwrappedX;
    double maxX = unwrappedX;
    double minY = borderCanvas[0].y;
    double maxY = borderCanvas[0].y;
    double totalWindingX = 0.0;

    for (std::size_t i = 1; i <= borderCanvas.size(); ++i) {
        const cv::Point2d& cur = borderCanvas[i % borderCanvas.size()];
        const cv::Point2d& prev = borderCanvas[i - 1];
        const double dx = wrapDeltaPx(cur.x, prev.x, canvasW);
        totalWindingX += dx;
        if (i < borderCanvas.size()) {
            unwrappedX += dx;
            minX = std::min(minX, unwrappedX);
            maxX = std::max(maxX, unwrappedX);
            minY = std::min(minY, cur.y);
            maxY = std::max(maxY, cur.y);
        }
    }

    const bool loopEnclosesPole =
        std::abs(totalWindingX) > kPoleWindingFraction * static_cast<double>(canvasW);
    const bool isPole = containsZenith || containsNadir || loopEnclosesPole;

    FrameFootprint fp;
    if (isPole) {
        fp.isPoleFrame = true;
        fp.x0 = 0;
        fp.width = canvasW;
        if (containsZenith && containsNadir) {
            fp.y0 = 0;
            fp.height = canvasH;
        } else if (containsZenith || (!containsNadir && minY < static_cast<double>(canvasH) - maxY)) {
            fp.y0 = 0;
            const int32_t yEnd = std::clamp(
                static_cast<int32_t>(std::ceil(maxY)) + kFootprintPadPx,
                1,
                canvasH
            );
            fp.height = yEnd;
        } else {
            const int32_t yStart = std::clamp(
                static_cast<int32_t>(std::floor(minY)) - kFootprintPadPx,
                0,
                canvasH - 1
            );
            fp.y0 = yStart;
            fp.height = canvasH - yStart;
        }
        return Result<FrameFootprint>::success(fp);
    }

    int32_t xStart = static_cast<int32_t>(std::floor(minX)) - kFootprintPadPx;
    int32_t xEnd = static_cast<int32_t>(std::ceil(maxX)) + kFootprintPadPx + 1;
    int32_t width = xEnd - xStart;

    if (width >= canvasW) {
        fp.isPoleFrame = true;
        fp.x0 = 0;
        fp.width = canvasW;
    } else {
        // Shift bbox by integer multiples of Wc so its midpoint lands consistently inside [0, Wc).
        const double midX = 0.5 * (static_cast<double>(xStart) + static_cast<double>(xEnd - 1));
        const int32_t shiftTurns = static_cast<int32_t>(std::floor(midX / static_cast<double>(canvasW)));
        xStart -= shiftTurns * canvasW;
        xEnd -= shiftTurns * canvasW;
        fp.x0 = xStart;
        fp.width = std::max(1, width);
        fp.wrapsLeft = (fp.x0 < 0);
        fp.wrapsRight = (fp.x0 + fp.width > canvasW);
    }

    const int32_t yStart = std::clamp(
        static_cast<int32_t>(std::floor(minY)) - kFootprintPadPx,
        0,
        canvasH - 1
    );
    const int32_t yEnd = std::clamp(
        static_cast<int32_t>(std::ceil(maxY)) + kFootprintPadPx + 1,
        yStart + 1,
        canvasH
    );
    fp.y0 = yStart;
    fp.height = yEnd - yStart;
    return Result<FrameFootprint>::success(fp);
}

Result<WarpedFrame> warpToRect(
    const cv::Mat& srcBgr8,
    const cv::detail::CameraParams& camera,
    int32_t canvasW,
    const cv::Rect& targetRect,
    const cv::Size& scaledFullSize,
    const cv::Point& srcOffset,
    int32_t interp
) {
    if (srcBgr8.empty() || srcBgr8.type() != CV_8UC3) {
        return Result<WarpedFrame>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "warpToRect requires non-empty CV_8UC3 BGR image"
        );
    }
    const cv::Size fullSize = scaledFullSize.empty() ? srcBgr8.size() : scaledFullSize;
    if (fullSize.width <= 0 || fullSize.height <= 0 ||
        srcOffset.x < 0 || srcOffset.y < 0 ||
        srcOffset.x + srcBgr8.cols > fullSize.width ||
        srcOffset.y + srcBgr8.rows > fullSize.height) {
        return Result<WarpedFrame>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid srcOffset or scaledFullSize bounds in warpToRect"
        );
    }
    const auto camRes = prepareCamera(camera, fullSize, canvasW);
    if (!camRes.ok) {
        return Result<WarpedFrame>::failure(camRes.errorCode, camRes.errorMessage);
    }
    if (targetRect.width <= 0 || targetRect.height <= 0 || targetRect.y < 0 ||
        targetRect.y + targetRect.height > canvasHeight(canvasW)) {
        return Result<WarpedFrame>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid targetRect bounds for canvas"
        );
    }

    const RowBlockSetup setup = buildRowBlockSetup(
        targetRect.x, targetRect.width, fullSize, srcBgr8.size(), srcOffset, canvasW
    );
    WarpedFrame out;
    out.roi.x0 = targetRect.x;
    out.roi.y0 = targetRect.y;
    out.roi.width = targetRect.width;
    out.roi.height = targetRect.height;
    out.roi.wrapsLeft = (targetRect.x < 0);
    out.roi.wrapsRight = (targetRect.x + targetRect.width > canvasW);
    out.roi.isPoleFrame = (targetRect.width >= canvasW);
    out.bgr8.create(targetRect.height, targetRect.width, CV_8UC3);
    out.mask8.create(targetRect.height, targetRect.width, CV_8UC1);

    const int32_t maxBlockH = std::min(kWarpRowBlockHeight, targetRect.height);
    cv::Mat mapX(maxBlockH, targetRect.width, CV_32FC1);
    cv::Mat mapY(maxBlockH, targetRect.width, CV_32FC1);

    for (int32_t dy = 0; dy < targetRect.height; dy += kWarpRowBlockHeight) {
        const int32_t blockH = std::min(kWarpRowBlockHeight, targetRect.height - dy);
        cv::Mat mapXView = mapX.rowRange(0, blockH);
        cv::Mat mapYView = mapY.rowRange(0, blockH);
        cv::Mat maskView = out.mask8.rowRange(dy, dy + blockH);
        cv::Mat bgrView = out.bgr8.rowRange(dy, dy + blockH);

        computeInverseMapsForBlock(
            camRes.value,
            setup,
            targetRect.y + dy,
            blockH,
            targetRect.width,
            &mapXView,
            &mapYView,
            maskView
        );

        cv::remap(srcBgr8, bgrView, mapXView, mapYView, interp, cv::BORDER_CONSTANT, cv::Scalar(0, 0, 0));
        bgrView.setTo(cv::Scalar(0, 0, 0), maskView == 0);
    }

    return Result<WarpedFrame>::success(std::move(out));
}

Result<WarpedFrame> warpToRoi(
    const cv::Mat& bgr8,
    const cv::detail::CameraParams& camera,
    int32_t canvasW,
    const FrameFootprint& roi,
    int32_t interp
) {
    auto res = warpToRect(
        bgr8,
        camera,
        canvasW,
        cv::Rect(roi.x0, roi.y0, roi.width, roi.height),
        bgr8.size(),
        cv::Point(0, 0),
        interp
    );
    if (res.ok) {
        res.value.roi = roi;
    }
    return res;
}

Result<cv::Mat> warpMaskOnly(
    const cv::Size& imageSize,
    const cv::detail::CameraParams& camera,
    int32_t canvasW,
    const FrameFootprint& roi
) {
    if (roi.width <= 0 || roi.height <= 0 || roi.y0 < 0 ||
        roi.y0 + roi.height > canvasHeight(canvasW)) {
        return Result<cv::Mat>::failure(
            StitchErrorCode::INVALID_REQUEST,
            "Invalid FrameFootprint ROI bounds for canvas"
        );
    }
    const auto camRes = prepareCamera(camera, imageSize, canvasW);
    if (!camRes.ok) {
        return Result<cv::Mat>::failure(camRes.errorCode, camRes.errorMessage);
    }

    const RowBlockSetup setup = buildRowBlockSetup(
        roi.x0, roi.width, imageSize, imageSize, cv::Point(0, 0), canvasW
    );
    cv::Mat mask8(roi.height, roi.width, CV_8UC1);
    for (int32_t dy = 0; dy < roi.height; dy += kWarpRowBlockHeight) {
        const int32_t blockH = std::min(kWarpRowBlockHeight, roi.height - dy);
        cv::Mat maskView = mask8.rowRange(dy, dy + blockH);
        computeInverseMapsForBlock(
            camRes.value,
            setup,
            roi.y0 + dy,
            blockH,
            roi.width,
            nullptr,
            nullptr,
            maskView
        );
    }
    return Result<cv::Mat>::success(std::move(mask8));
}

}  // namespace spherecam
