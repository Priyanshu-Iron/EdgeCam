def pytest_configure(config):
    config.addinivalue_line("markers", "gradle: runs Gradle; skipped when EDGECAM_SKIP_GRADLE=1")
