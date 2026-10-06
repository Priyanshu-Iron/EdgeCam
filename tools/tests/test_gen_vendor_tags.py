import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

import gen_vendor_tags  # noqa: E402

FIXTURE = """\
== Something else: ==
    0x80000009 (ignored) with type 0 (byte) defined in section org.ignored.outside
== Vendor tags: ==

  Dumping configured vendor tag descriptors: 7 entries
    0x80020000 (inSensorSHDRMode) with type 0 (byte) defined in section org.codeaurora.qcamera3.inSensorSHDRMode
    0x80040000 (statsA) with type 1 (int32) defined in section org.quic.camera2.statsconfigs
    0x80040001 (statsB) with type 2 (float) defined in section org.quic.camera2.statsconfigs
    0x80040002 (statsC) with type 3 (int64) defined in section org.quic.camera2.statsconfigs
    0x80040003 (statsD) with type 4 (double) defined in section org.quic.camera2.statsconfigs
    0x80040004 (statsE) with type 5 (rational) defined in section org.quic.camera2.statsconfigs
    0x80020000 (inSensorSHDRMode) with type 0 (byte) defined in section org.codeaurora.qcamera3.inSensorSHDRMode
    this line does not match
== Next section ==
    0x80000010 (ignored2) with type 0 (byte) defined in section org.ignored.after
"""


def test_parses_all_six_types_sorted_and_deduplicated():
    assert gen_vendor_tags.parse(FIXTURE) == [
        {"name": "org.codeaurora.qcamera3.inSensorSHDRMode.inSensorSHDRMode", "type": "byte"},
        {"name": "org.quic.camera2.statsconfigs.statsA", "type": "int32"},
        {"name": "org.quic.camera2.statsconfigs.statsB", "type": "float"},
        {"name": "org.quic.camera2.statsconfigs.statsC", "type": "int64"},
        {"name": "org.quic.camera2.statsconfigs.statsD", "type": "double"},
        {"name": "org.quic.camera2.statsconfigs.statsE", "type": "rational"},
    ]


def test_ignores_lines_outside_the_vendor_section():
    names = [t["name"] for t in gen_vendor_tags.parse(FIXTURE)]
    assert not any("ignored" in n for n in names)
