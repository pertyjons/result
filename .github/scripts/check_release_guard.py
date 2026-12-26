"""Exercise the actual release task in a disposable offline build, without publishing."""
import os
from pathlib import Path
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
        lines = properties.read_text().splitlines()
        properties.write_text("\n".join("version=" + VERSION if line.startswith("version=")
                                        else line for line in lines) + "\n")

        verify(tmp)
        cached = verify(tmp)
        if "Configuration cache entry reused" not in cached:
            raise AssertionError(cached)
        verify(tmp, expected=None, failure="Missing or invalid RESULT_RELEASE_VERSION")
        verify(tmp, expected="1.2.4", failure="Expected :result version 1.2.4")
        verify(tmp, expected="1.2.3-SNAPSHOT", failure="Missing or invalid RESULT_RELEASE_VERSION")
        verify(tmp, "-Pversion=2.0.0", failure="Expected :result version 1.2.3, found 2.0.0")

        # Change only a publication, leaving the project and validated versions intact.
        script = fixture / "result-http/build.gradle.kts"
        original = script.read_text()
        script.write_text(original + '\npublishing.publications.withType<MavenPublication>()'
                          '.configureEach { version = "2.0.0" }\n')
        verify(tmp, "--no-configuration-cache", failure="Expected :result-http:maven version")
        script.write_text(original)

        # Realize dependencies with placeholder values. Only the guard task executes.
        init = fixture / "inspect.gradle"
        init.write_text("""
gradle.projectsEvaluated {
    def guard = rootProject.tasks.getByName("verifyReleaseVersions")
    assert rootProject.subprojects.size() == 4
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
