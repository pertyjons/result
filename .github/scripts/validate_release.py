"""Reject mismatched tags, branch dispatches and snapshot versions before publishing."""
import os
from pathlib import Path
import re
import sys


def validate(properties: str, tag: str, ref_type: str) -> str:
    # Use a conservative subset of Java properties. Escaped keys and line
    # continuations can otherwise hide a second assignment from a line parser.
    versions = []
    for line in re.split(r"\r\n?|\n", properties):
        line = line.lstrip(" \t\f")
        if not line or line.startswith(("#", "!")):
            continue
        if "\\" in line:
            raise ValueError("Escapes and continuations are unsupported in release properties")
        if re.match(r"version(?:[ \t\f:=]|$)", line):
            match = re.fullmatch(r"version[ \t]*=[ \t]*(\S+)", line)
            if not match:
                raise ValueError("Expected version=value with no trailing whitespace")
            versions.append(match[1])
    if len(versions) != 1:
        raise ValueError("gradle.properties must contain exactly one non-empty version")
    version = versions[0]
    if "SNAPSHOT" in version.upper():
        raise ValueError("A release version must not contain SNAPSHOT")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?", version):
        raise ValueError("A release version must have the form major.minor.patch[-prerelease][+build]")
    if ref_type != "tag":
        raise ValueError("Publishing requires a tag; select a tag when dispatching manually")
    if tag != f"v{version}":
        raise ValueError(f"Release tag must be v{version}, got {tag!r}")
    return version


def main() -> int:
    try:
        version = validate(
            Path("gradle.properties").read_text(encoding="utf-8"),
            os.environ.get("RELEASE_TAG", ""),
            os.environ.get("RELEASE_REF_TYPE", ""),
        )
        if output := os.environ.get("GITHUB_OUTPUT"):
            with Path(output).open("a", encoding="utf-8") as stream:
                print(f"version={version}", file=stream)
    except (ValueError, OSError) as error:
        print(f"Release validation failed: {error}", file=sys.stderr)
        return 1
    print(f"Validated release v{version}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
