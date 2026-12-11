`calibration_v1/0` is the shared calibration store fixture (schema version 1, a 64x48 GBRG camera) that every reader tests against.
It is read by tools/tests/test_calib_store.py, the Kotlin CalibrationStore tests and the C++ calibration loader tests.
Regenerate it with `python tools/make_calibration_fixture.py testdata/calibration_v1` (tests never rewrite it).
