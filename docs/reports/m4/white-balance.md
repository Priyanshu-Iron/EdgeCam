# Night white balance on recorded bursts

On 2026-12-22 I processed three main-camera bursts on the host without calibration. Only the white balance setting changed. These checks cover selection of the illuminant estimate and fallback behavior. They do not measure color accuracy or phone performance.

| Burst on 2026-12-11 | Scene | Frames | Usable blocks | Angle between estimates | Source |
| --- | --- | ---: | ---: | ---: | --- |
| 21-49-37 | Dark probe | 8 | 0% | unavailable | Camera fallback |
| 21-59-36 | Near-dark handheld | 15 | 87.66% | 4.22° | Blend |
| 21-54-46 | Indoor handheld | 15 | 96.43% | 1.80° | Blend |

The dark probe produced the expected warning about too few usable blocks. Both handheld bursts used the default 50% blend. With the white balance override omitted, the 21-59-36 output PNG matched the saved uncalibrated M2 evaluation byte for byte.

## Reproduction

Run after building the host CLI. Inspect `whiteBalance` and `warnings` in each output directory's `report.json`.

```bash
source tools/env.sh
for time in 21-49-37 21-59-36 21-54-46; do
  pipeline/build/host/pipeline-cli "$EDGECAM_DATA/bursts/2026-12-11_$time" \
    --no-calibration --max-frames 15 --no-dng --out "build/wb-$time" \
    --params '{"finish":{"whiteBalance":{"mode":"night"}}}'
done
pipeline/build/host/pipeline-cli "$EDGECAM_DATA/bursts/2026-12-11_21-59-36" \
  --no-calibration --max-frames 15 --no-dng --out build/wb-default
cmp build/wb-default/final.png "$EDGECAM_DATA/m2-eval-uncal/bursts_2026-12-11_21-59-36/final.png"
```
