#pragma once

// Noise model from the calibration (M2 spec section 7, M1 spec section 6.4).

#include <array>
#include <cstdint>
#include <string>
#include <vector>

#include "edgecam/calibration.h"
#include "edgecam/pipeline.h"

namespace edgecam {

struct PlaneNoise {
    std::array<double, 4> a{}, b{}, dark{};       // DN^2; variance = a*s + b + dark
    std::array<double, 8> shape{};                // noiseShape
    double correlationFactor = 1;
    int isoUsed = 0; bool clamped = false;
    std::string source;                           // "calibration" or "hal-noise-profile (uncalibrated)"
};

/** cameraId, model, width, height, CFA and white level must match (kCalibrationMismatch, message names the key);
 *  a different build fingerprint is only a warning (appended to warnings when non-null). */
Status checkCalibrationIdentity(const Calibration& cal, const BurstInput& burst, std::vector<std::string>* warnings);

/** Noise model at the reference frame's ISO and exposure. Null calibration: conversion of the HAL noise profile.
 *  kInvalidInput when the calibration has no noise entries, or any entry's noiseShape value or spatialCorrelationFactor
 *  is not finite and > 0. */
Status noiseFor(const Calibration* cal, const FrameMetadata& ref, PlaneNoise* out);

double pixelVariance(const PlaneNoise& n, int p, double signalDn);

/** Calibration hot pixels that are hot at this ISO and exposure; n is the noise at that ISO and exposure. */
std::vector<HotPixel> activeHotPixels(const Calibration& cal, const PlaneNoise& n, int iso, int64_t exposureNs);

}  // namespace edgecam
