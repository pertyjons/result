"""Exercise the actual release task in a disposable offline build, without publishing."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
VERSION = "1.2.3"


def verify(directory, *args, expected=VERSION, failure=None):
    env = os.environ.copy()
    if expected is None:
        env.pop("RESULT_RELEASE_VERSION", None)
    else:
        env["RESULT_RELEASE_VERSION"] = expected
    run = subprocess.run(
        [str(ROOT / "gradlew"), "--offline", "--console=plain", "verifyReleaseVersions", *args],
        cwd=directory, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    if failure is None:
        if run.returncode or ":verifyReleaseVersions" not in run.stdout:
            raise AssertionError(run.stdout)
    elif not run.returncode or failure not in run.stdout:
        raise AssertionError(run.stdout)
    return run.stdout


def main():
    with tempfile.TemporaryDirectory() as tmp:
        fixture = Path(tmp)
        for file in ("build.gradle.kts", "settings.gradle.kts", "gradle/libs.versions.toml",
                     "LICENSE", "gradle.properties"):
            (fixture / file).parent.mkdir(exist_ok=True)
            shutil.copy(ROOT / file, fixture / file)
        for script in ROOT.glob("result*/build.gradle.kts"):
            (fixture / script.parent.name).mkdir()
            shutil.copy(script, fixture / script.relative_to(ROOT))
        properties = fixture / "gradle.properties"
        contents, count = re.subn(r"^[ \t\f]*version[ \t]*=.*$", "version=" + VERSION,
                                  properties.read_text(), flags=re.MULTILINE)
        if count != 1:
            raise AssertionError(f"Expected one fixture version assignment, found {count}")
        properties.write_text(contents)

        verify(tmp)
        cached = verify(tmp)
        if "Configuration cache entry reused" not in cached:
            raise AssertionError(cached)
        verify(tmp, expected=None, failure="Missing or invalid RESULT_RELEASE_VERSION")
        changed = verify(tmp, expected="1.2.4", failure="Expected :result version 1.2.4")
        if "Configuration cache entry reused" not in changed:
            raise AssertionError(changed)
        verify(tmp, expected="1.2.3-SNAPSHOT", failure="Missing or invalid RESULT_RELEASE_VERSION")
        verify(tmp, "-Pversion=2.0.0", failure="Expected :result version 1.2.3, found 2.0.0")

        # Change only a publication, leaving the project and validated versions intact.
        alter = fixture / "alter.gradle"
        alter.write_text("""
// Register before the root project's projectsEvaluated listener, after all
// module afterEvaluate hooks have created their Maven publications.
gradle.projectsEvaluated {
    def module = rootProject.project(":result-http")
    def publications = module.publishing.publications
    if (module.hasProperty("removePublication")) {
        publications.clear()
    } else {
        publications.getByName("maven").version = "2.0.0"
    }
}
""")
        verify(tmp, "--no-configuration-cache", "-I", str(alter),
               failure="Expected :result-http:maven version 1.2.3, found 2.0.0")
        verify(tmp, "--no-configuration-cache", "-I", str(alter), "-PremovePublication=true",
               failure="Expected :result-http publications version 1.2.3, found missing")

        # Realize dependencies with placeholder values. Only the guard task executes.
        init = fixture / "inspect.gradle"
        init.write_text("""
gradle.projectsEvaluated {
    def guard = rootProject.tasks.getByName("verifyReleaseVersions")
    assert rootProject.subprojects*.name.sort() == [
        "result", "result-assertj", "result-codec", "result-codec-jackson", "result-http",
        "result-mqtt", "result-mqtt-hivemq", "result-mqtt-paho-v3", "result-mqtt-paho-v5"
    ]
    rootProject.subprojects.each { module ->
        ["prepareMavenCentralPublishing", "enableAutomaticMavenCentralPublishing",
         "publishMavenPublicationToMavenCentralRepository"].each { name ->
            def task = module.tasks.getByName(name)
            assert task.taskDependencies.getDependencies(task).contains(guard)
        }
        def local = module.tasks.getByName("publishMavenPublicationToMavenLocal")
        assert !local.taskDependencies.getDependencies(local).contains(guard)
    }
}
""")
        verify(tmp, "--no-configuration-cache", "-I", str(init),
               "-PmavenCentralUsername=fixture", "-PmavenCentralPassword=fixture")
        print("Release guard checks passed")


if __name__ == "__main__":
    main()
