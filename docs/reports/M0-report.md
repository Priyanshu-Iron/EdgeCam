# M0 report

M0 is incomplete: 3 tests have no verdict.

## Device

- Model: motorola edge 70
- Build: motorola/roadstr_g/roadstr:17/A171WRH.35-24/322536-0accc:user/release-keys
- API level: 37
- App version: 0.1
- Profile generated: 2026-12-11T16:13:26.298305Z

## Camera 0 (main)

| Capability | Advertised | Measured | Verdict | Consequence |
|---|---|---|---|---|
| Sensor and gyro clock | n/a | - | works | None. |
| Temperature access | n/a | - | works | None. |
| RAW burst rate | n/a | 30.0 fps | works | None. |
| Long exposure | 32.00 s | 2.00 s | works | None. |
| In-sensor HDR | n/a | no setting changed the RAW output; some could not be judged | inconclusive | Not determined. |
| RAW is unprocessed | ISO 100 to 25600 | denoised | does_not_work | The noise model is fitted to what is measured, and the merge is tuned for correlated noise. |
| HAL hot pixel correction | n/a | IllegalStateException: frame metadata missing | inconclusive | Not determined. |
| Full-resolution RAW | 4112x3088 pixel array | 8192x6144 (no working attempt) | does_not_work | Super-res relies on the multi-frame merge alone. |
| OIS | n/a | image shift does not track the gyro | inconclusive (PC) | Not determined. |

Full-resolution RAW is not available to this app; the detail check was not run.

## Camera 1 (front)

| Capability | Advertised | Measured | Verdict | Consequence |
|---|---|---|---|---|

Full-resolution RAW is not available to this app; the detail check was not run.

## Camera 2 (ultrawide)

| Capability | Advertised | Measured | Verdict | Consequence |
|---|---|---|---|---|
| Sensor and gyro clock | n/a | - | works | None. |
| RAW burst rate | n/a | 30.0 fps | works | None. |
| Long exposure | 32.00 s | 4.00 s | works | None. |

Full-resolution RAW is not available to this app; the detail check was not run.

## Stock camera baseline

ISO 36096 to 64000; exposure 0.079999931 s to 0.195699718 s.
Within the review range (ISO 10,000 to 18,000, 1/25 to 1/17 s): no.

| File | ISO | Exposure |
|---|---|---|
| IMG_20261211_220515758.jpg | 41216 | 1/13 s |
| IMG_20261211_220527249.jpg | 64000 | 1/5 s |
| IMG_20261211_220534819.jpg | 36096 | 1/13 s |
| IMG_20261211_220541960.jpg | 60672 | 1/10 s |
| IMG_20261211_220601590.jpg | 60672 | 1/10 s |

## Cross-check

- Camera 0: PC recomputation agrees with the phone.

## What this phone cannot do

- Camera 0, RAW is unprocessed (`rawIsClean`): The noise model is fitted to what is measured, and the merge is tuned for correlated noise.
- Camera 0, Full-resolution RAW (`fullResRaw`): Super-res relies on the multi-frame merge alone.

## Not determined

- Camera 0, In-sensor HDR (`inSensorHdr`): no setting changed the RAW output; some could not be judged
- Camera 0, HAL hot pixel correction (`halHotPixelCorrection`): IllegalStateException: frame metadata missing
- Camera 0, OIS (`ois`): image shift does not track the gyro
