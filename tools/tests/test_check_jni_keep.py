import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_jni_keep as jk

ROOT = Path(__file__).resolve().parents[2]
CPP = '''env->FindClass("com/edgecam/pipeline/Result"); env->FindClass("java/lang/String");
JNIEXPORT void JNICALL Java_com_edgecam_my_1pkg_NativePipeline_run(JNIEnv*) {}'''


def test_finds_app_classes_and_unmangles():
    assert jk.jni_classes(CPP) == {"com.edgecam.pipeline.Result", "com.edgecam.my_pkg.NativePipeline"}


def test_missing_and_wildcard_rules():
    assert jk.missing(CPP, "# -keep class com.edgecam.** { *; }") == sorted(jk.jni_classes(CPP))
    assert jk.missing(CPP, "-keep class com.edgecam.** { *; }") == []


def test_real_files():
    script = str(ROOT / "tools/check_jni_keep.py")
    r = subprocess.run([sys.executable, script], capture_output=True, text=True)
    assert r.returncode == 0, r.stdout
    p = subprocess.run([sys.executable, script, "--print"], capture_output=True, text=True)
    assert "-keep class com.edgecam.pipelinejni.NativePipeline { *; }" in p.stdout
