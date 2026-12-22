# Night tone mapping checks

On 2026-12-22 the host pipeline processed two low-light RAW bursts from December 11 using the provisional main-camera calibration and the complete Night preset. Both produced 4080 × 3056 images.

| Burst | Frames merged | Scene EV100 | Target | Brightness gain | Black floor | Usable white balance blocks |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 21-59-36 | 15 of 15 | −5.24 | 0.10 | 7.09× | 0.02 | 85.6% |
| 21-17-27 | 10 of 10 | −5.71 | 0.10 | 10.13× | 0.02 | 15.3% |

Both scenes reached the darkest brightness target. Neither reached the 64× gain cap. Both reached the black floor limit, so shadow detail merits inspection on more scenes. The blur detector reported scene detail below the noise level and kept every frame. These runs cannot establish how well it rejects motion blur.

The CLI runs omitted linear DNG output. Each reported 454,030,336 tracked peak bytes against an estimate of 709,273,360 bytes. The full preset with linear output estimates 734,439,184 bytes at 4096 × 3072 for 15 frames. These figures describe pipeline buffers, not total Android process memory.

## Reproduction

After building the host preset, run from the repository root with the recorded data and provisional calibration installed.

```bash
source tools/env.sh
for time in 21-59-36 21-17-27; do
  frames=15
  if [ "$time" = 21-17-27 ]; then frames=10; fi
  pipeline/build/host/pipeline-cli "$EDGECAM_DATA/bursts/2026-12-11_$time" \
    --out "pipeline/build/night-check/$time" --calibration "$EDGECAM_DATA/calibration/provisional/0" \
    --max-frames "$frames" --params pipeline/params/night.json --no-dng
done
(cd pipeline && ctest --preset host -R 'RealDataNight|NightTone|StageBNight')
```

The recorded-burst tests use the final calibration store when available and fall back to the provisional store. They skip when the burst or calibration is missing. Synthetic tests check the filter against an independent two-dimensional convolution and verify that both SDR and the HDR gain map apply brightness once.
