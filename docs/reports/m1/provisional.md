# M1 calibration report

Provisional: fitted from the M0 probe bursts, not from a calibration run.

## Source

- Source: m0-probe-bursts
- Runs: 2026-12-11_21-49-30, 2026-12-11_21-49-33, 2026-12-11_21-49-37, 2026-12-11_21-49-40, 2026-12-11_21-49-43, 2026-12-11_21-49-46, 2026-12-11_21-52-36, 2026-12-11_21-52-45, 2026-12-11_21-52-54, 2026-12-11_21-53-02, 2026-12-11_21-53-10, 2026-12-11_21-53-18, 2026-12-11_21-53-50
- Device: motorola edge 70
- Build fingerprint: motorola/roadstr_g/roadstr:17/A171WRH.35-24/322536-0accc:user/release-keys
- Camera 0, 4096x3072 GBRG, white level 1023, black level 64, 64, 64, 64
- Created 2026-12-11T17:25:19Z by 1

## Noise model

variance = a * signal + b

| ISO | a (per channel) | b (per channel) | fit | halRatio | correlation factor |
|---|---|---|---|---|---|
| 100 | 0.0159, 0.0162, 0.0161, 0.016 | 0.526, 0.517, 0.513, 0.528 | good | 0.074 | 1 |
| 400 | 0.0661, 0.0661, 0.0655, 0.0663 | 0.792, 0.794, 0.789, 0.791 | good | 0.171 | 1 |
| 1600 | 0.262, 0.263, 0.262, 0.262 | 0.797, 0.803, 0.796, 0.79 | good | 0.474 | 1 |
| 6400 | 1.05, 1.06, 1.06, 1.05 | 3.89, 4.12, 4.01, 4.17 | good | 0.885 | 1 |
| 12800 | 2.12, 2.14, 2.14, 2.13 | 11.9, 12.7, 12.5, 13.1 | good | 1.01 | 0.999 |
| 25600 | 4.29, 4.32, 4.35, 4.28 | 39.7, 41.5, 40.7, 42.5 | good | 1.03 | 1 |

halRatio above 1 (ISO 12800, 25600) means the measured variance is at or above the HAL's noise profile at that ISO; on its own it does not show whether the HAL denoises.

![](provisional/noise_iso100.png)

![](provisional/noise_iso400.png)

![](provisional/noise_iso1600.png)

![](provisional/noise_iso6400.png)

![](provisional/noise_iso12800.png)

![](provisional/noise_iso25600.png)

## Correlated noise

| ISO | 8-bin shape |
|---|---|
| 100 | 0.796, 1.05, 0.99, 0.982, 1.02, 1, 1.01, 0.985 |
| 400 | 0.813, 1.02, 0.998, 0.998, 1.01, 1, 1.01, 0.995 |
| 1600 | 0.819, 1.01, 1, 1, 1, 1, 1, 1 |
| 6400 | 0.82, 0.995, 1, 1, 1.01, 1.01, 1.01, 1.01 |
| 12800 | 0.826, 1, 1, 1, 1, 1, 1.01, 1 |
| 25600 | 0.825, 0.999, 1, 1, 1, 1.01, 1, 0.999 |

![](provisional/noise_shape.png)

## Hot pixels

- Count: 7586
- Detection threshold: 8 sigma
- ISOs: 1600; longest exposure 1999888448 ns

![](provisional/hot_rates.png)

## Lens shading

- Decision: raw not shaded (corner/centre 0.18), gain map written
- Raw corner/centre: 0.18, 0.176, 0.158, 0.18
- HAL map corner/centre: 3.13, 3.2, 3.56, 3.13
- Grid 64x48 at ISO 1600

![](provisional/shading_row.png)

## HAL hot pixel correction

- Verdict: inconclusive (no high-quality-mode frames)
- Hot pixels seen with correction off: 0, on: 0

## Skipped

- halHotPixelCorrection: no high-quality-mode frames
- colour: no ColorChecker available
