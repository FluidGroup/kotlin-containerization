"""Check the exact archive to be uploaded, without extracting it or contacting Central."""

import hashlib
import io
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile


def require(condition, message):
    if not condition:
        raise SystemExit(message)


archive = Path(sys.argv[1])
license_text = (Path(__file__).resolve().parent.parent / "LICENSE").read_bytes()
with ZipFile(archive) as bundle:
    files = [entry.filename for entry in bundle.infolist() if not entry.is_dir()]
    poms = [name for name in files if name.endswith(".pom")]
    require(len(poms) == 1, "Expected exactly one POM")
    pom = ET.fromstring(bundle.read(poms[0]))
    fields = (
        "groupId", "artifactId", "version", "name", "description", "url",
        "licenses/license/name", "licenses/license/url", "developers/developer/name",
        "scm/connection", "scm/developerConnection", "scm/url",
    )
    for field in fields:
        require(pom.findtext(field, "", {"": "http://maven.apache.org/POM/4.0.0"}).strip(),
                f"Missing POM field {field}")
    version = pom.findtext("{*}version")
    group = pom.findtext("{*}groupId")
    require(pom.findtext("{*}packaging") == "aar", "Expected an Android library")
    require(pom.findtext("{*}licenses/{*}license/{*}name") == "MIT License", "Expected the MIT license")
    require(pom.findtext("{*}scm/{*}tag") == version and not version.endswith("-SNAPSHOT"),
            "Expected a release version matching the SCM tag")
    require(archive.name == f"containerization-{version}-central.zip", "Unexpected bundle name")
    base = f"{group.replace('.', '/')}/containerization/{version}/containerization-{version}"
    payloads = [base + ext for ext in (".aar", ".pom", ".module", "-sources.jar", "-javadoc.jar")]
    hashes = ("md5", "sha1", "sha256", "sha512")
    expected = [file + suffix for file in payloads for suffix in ("", ".asc", *("." + h for h in hashes))]
    require(sorted(files) == sorted(expected), "Unexpected or missing bundle files")
    for file in payloads:
        data = bundle.read(file)
        require(bundle.read(file + ".asc").startswith(b"-----BEGIN PGP SIGNATURE-----"),
                f"Missing ASCII-armored signature for {file}")
        for algorithm in hashes:
            checksum = hashlib.new(algorithm, data).hexdigest()
            require(checksum == bundle.read(file + "." + algorithm).decode().strip(),
                    f"Invalid {algorithm} for {file}")
        if file.endswith((".aar", ".jar")):
            with ZipFile(io.BytesIO(data)) as artifact:
                require("META-INF/LICENSE" in artifact.namelist() and
                        artifact.read("META-INF/LICENSE") == license_text, f"Missing MIT notice in {file}")
    component = json.loads(bundle.read(base + ".module"))["component"]
    require([component[key] for key in ("group", "module", "version")] ==
            [group, pom.findtext("{*}artifactId"), version], "Maven and Gradle coordinates differ")
    with ZipFile(io.BytesIO(bundle.read(base + ".aar"))) as aar:
        require("classes.jar" in aar.namelist(), "Missing compiled classes")
    with ZipFile(io.BytesIO(bundle.read(base + "-sources.jar"))) as sources:
        require(any(name.endswith("/ContainerRuntime.kt") for name in sources.namelist()), "Missing sources")
    with ZipFile(io.BytesIO(bundle.read(base + "-javadoc.jar"))) as docs:
        require(any(name.endswith("/-container-runtime/index.html") for name in docs.namelist()),
                "Missing ContainerRuntime API documentation")
    print(f"Checked {group}:containerization:{version}, {len(payloads)} artifacts and {len(hashes)*len(payloads)} checksums")
